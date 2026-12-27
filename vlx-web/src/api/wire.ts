// Binary wire format decoder for Call Trees and Flame Graphs.
//
// Format specification is in docs/wire-format.md, and server-side constants live in
// vlx-protocol/src/main/java/io/vlinx/profiler/protocol/WireFormat.java.
// Both sides must keep section and encoding IDs in sync.
//
// Why a custom decoder is worth it: in Call Tree JSON, every node repeats the full method name,
// signature, and class name verbatim; in a tree with hundreds of thousands of nodes, the same
// method name can appear hundreds of times. The binary path deduplicates strings into a table,
// stores indices on nodes, and uses varint encoding for integers. The JSON path remains intact
// as a fallback.

import type { CallTree, FlameData, FlameFrame, TreeNode } from './types'

/** Content-Type value, also used in the Accept header when requesting binary responses. */
export const WIRE_CONTENT_TYPE = 'application/vnd.vlinx.vlxwire'

/** Major version recognized by this decoder. Any mismatch fails fast rather than decoding garbage. */
const VERSION_MAJOR = 1

const PAYLOAD_CALL_TREE = 1
const PAYLOAD_FLAME = 2

const ENC_U64 = 1
const ENC_BOOL = 2
const ENC_STRINGS = 3
const ENC_UVARINT = 4
const ENC_ZVARINT = 5

const SEC_TOTAL_WEIGHT = 1
const SEC_FILTERED = 2
const SEC_VIEW_FILTERED = 3
const SEC_MAX_DEPTH = 4
const SEC_STRINGS = 10
const SEC_NODE_NAME = 11
const SEC_NODE_SIG = 12
const SEC_NODE_CLS = 13
const SEC_NODE_PARENT = 14
const SEC_NODE_TOTAL = 15
const SEC_NODE_SELF = 16
const SEC_NODE_COUNT = 17
const SEC_FRAME_DEPTH = 20
const SEC_FRAME_START = 21
const SEC_FRAME_WIDTH = 22
const SEC_FRAME_NAME = 23
const SEC_FRAME_NODE = 24

const HEADER_SIZE = 16
const SECTION_ENTRY_SIZE = 12

/** Thrown on decode failure so callers can fall back to JSON transport. */
export class WireError extends Error {}

interface Section {
  encoding: number
  offset: number
  length: number
}

/**
 * Decoded binary wire payload.
 *
 * Sections are looked up by ID, so unrecognized future sections are ignored cleanly while
 * still decoding the full set of known fields.
 */
class Wire {
  readonly bytes: Uint8Array
  readonly payloadType: number
  private readonly sections = new Map<number, Section>()

  constructor(buffer: ArrayBuffer) {
    this.bytes = new Uint8Array(buffer)
    const b = this.bytes
    if (b.length < HEADER_SIZE) {
      throw new WireError(`Payload is only ${b.length} bytes, shorter than the VLXW header`)
    }
    if (b[0] !== 0x56 || b[1] !== 0x4c || b[2] !== 0x58 || b[3] !== 0x57) {
      throw new WireError('Invalid magic bytes: not a VLXW payload')
    }
    const major = b[4]
    const minor = b[5]
    if (major !== VERSION_MAJOR) {
      // Stop on major version mismatch to avoid silently rendering corrupted data.
      throw new WireError(`Unsupported wire version ${major}.${minor}; expected major version ${VERSION_MAJOR}`)
    }
    this.payloadType = b[6] | (b[7] << 8)
    const count = le32(b, 8)
    const tableEnd = HEADER_SIZE + SECTION_ENTRY_SIZE * count
    if (count < 0 || tableEnd > b.length) {
      throw new WireError('Section directory exceeds buffer bounds; payload is corrupted')
    }
    let body = tableEnd
    for (let i = 0; i < count; i++) {
      const p = HEADER_SIZE + SECTION_ENTRY_SIZE * i
      const id = le32(b, p)
      const encoding = le32(b, p + 4)
      const length = le32(b, p + 8)
      if (length < 0 || body + length > b.length) {
        throw new WireError(`Section ${i} exceeds buffer bounds: declared ${length} bytes`)
      }
      this.sections.set(id, { encoding, offset: body, length })
      body += length
    }
  }

  has(id: number): boolean {
    return this.sections.has(id)
  }

  private require(id: number, encoding: number): Section {
    const s = this.sections.get(id)
    if (!s) throw new WireError(`Missing required section ${id}`)
    if (s.encoding !== encoding) {
      throw new WireError(`Section ${id} has encoding ${s.encoding}, expected ${encoding}`)
    }
    return s
  }

  /**
   * Read a 64-bit unsigned scalar section.
   *
   * Integers above 2^53 lose precision in JavaScript (the same limit applies to JSON.parse).
   * Weights are in nanoseconds or bytes; an hour of recording is 3.6e12 ns, still three orders
   * of magnitude below 2^53.
   */
  u64(id: number): number {
    const s = this.require(id, ENC_U64)
    const b = this.bytes
    const lo = le32(b, s.offset) >>> 0
    const hi = le32(b, s.offset + 4) >>> 0
    return hi * 4294967296 + lo
  }

  bool(id: number): boolean {
    return this.bytes[this.require(id, ENC_BOOL).offset] !== 0
  }

  strings(id: number): string[] {
    if (!this.has(id)) return []
    const s = this.require(id, ENC_STRINGS)
    const b = this.bytes
    let p = s.offset
    let n = 0
    let shift = 1
    for (;;) {
      const byte = b[p++]
      n += (byte & 0x7f) * shift
      if ((byte & 0x80) === 0) break
      shift *= 128
    }
    const out = new Array<string>(n)
    for (let i = 0; i < n; i++) {
      let len = 0
      let sh = 1
      for (;;) {
        const byte = b[p++]
        len += (byte & 0x7f) * sh
        if ((byte & 0x80) === 0) break
        sh *= 128
      }
      out[i] = decodeUtf8(b, p, len)
      p += len
    }
    return out
  }

  /** Read an integer column. Signed zigzag columns are decoded in place into final values. */
  column(id: number): Float64Array {
    const s = this.sections.get(id)
    if (!s) throw new WireError(`Missing required section ${id}`)
    if (s.encoding !== ENC_UVARINT && s.encoding !== ENC_ZVARINT) {
      throw new WireError(`Section ${id} is not an integer column (encoding ${s.encoding})`)
    }
    const zigzag = s.encoding === ENC_ZVARINT
    const b = this.bytes
    const end = s.offset + s.length
    let p = s.offset
    let n = 0
    let shift = 1
    for (;;) {
      const byte = b[p++]
      n += (byte & 0x7f) * shift
      if ((byte & 0x80) === 0) break
      shift *= 128
    }
    // Use Float64Array instead of a plain JS array: length is known upfront for a single
    // allocation, and IEEE-754 doubles accurately represent integers up to 2^53.
    const out = new Float64Array(n)
    for (let i = 0; i < n; i++) {
      let v = 0
      let sh = 1
      for (;;) {
        const byte = b[p++]
        v += (byte & 0x7f) * sh
        if ((byte & 0x80) === 0) break
        sh *= 128
      }
      // Zigzag decode: even values are non-negative, odd values are negative.
      // Avoid bitwise operators because JS bitwise ops truncate to 32 bits.
      out[i] = zigzag ? (v % 2 === 0 ? v / 2 : -(v + 1) / 2) : v
    }
    if (p !== end) {
      throw new WireError(`Section ${id} has ${end - p} trailing unread bytes`)
    }
    return out
  }
}

function le32(b: Uint8Array, p: number): number {
  return b[p] | (b[p + 1] << 8) | (b[p + 2] << 16) | (b[p + 3] << 24)
}

let textDecoder: TextDecoder | null = null

/**
 * Decode a slice of UTF-8 bytes into a string.
 *
 * Method names, signatures, and class names are predominantly pure ASCII, where building
 * directly via String.fromCharCode is faster than invoking TextDecoder. Scan for high bytes
 * first and fall back to TextDecoder only when non-ASCII bytes are present.
 */
function decodeUtf8(b: Uint8Array, offset: number, len: number): string {
  if (len === 0) return ''
  let ascii = true
  for (let i = 0; i < len; i++) {
    if (b[offset + i] >= 0x80) {
      ascii = false
      break
    }
  }
  if (ascii) {
    // Chunk apply() calls to avoid exceeding the JS call stack argument limit.
    if (len <= 1024) {
      return String.fromCharCode.apply(null, b.subarray(offset, offset + len) as unknown as number[])
    }
    let s = ''
    for (let i = 0; i < len; i += 1024) {
      const end = Math.min(len, i + 1024)
      s += String.fromCharCode.apply(null, b.subarray(offset + i, offset + end) as unknown as number[])
    }
    return s
  }
  if (!textDecoder) textDecoder = new TextDecoder('utf-8')
  return textDecoder.decode(b.subarray(offset, offset + len))
}

/**
 * Decode a binary Call Tree into the exact shape returned by the JSON endpoint.
 *
 * The JSON `id` field has no dedicated wire column because it equals the node array index,
 * so it is reconstructed from the loop index here.
 */
export function decodeCallTree(buffer: ArrayBuffer): CallTree {
  const w = new Wire(buffer)
  if (w.payloadType !== PAYLOAD_CALL_TREE) {
    throw new WireError(`Expected Call Tree payload, got payload type ${w.payloadType}`)
  }
  const pool = w.strings(SEC_STRINGS)
  const name = w.column(SEC_NODE_NAME)
  const sig = w.column(SEC_NODE_SIG)
  const cls = w.column(SEC_NODE_CLS)
  const parent = w.column(SEC_NODE_PARENT)
  const total = w.column(SEC_NODE_TOTAL)
  const self = w.column(SEC_NODE_SELF)
  const count = w.column(SEC_NODE_COUNT)
  const n = name.length
  if (sig.length !== n || cls.length !== n || parent.length !== n
      || total.length !== n || self.length !== n || count.length !== n) {
    // Mismatched column lengths would misalign every subsequent node while still looking
    // superficially valid; fail immediately instead of rendering corrupted data.
    throw new WireError('Mismatched column lengths; payload is corrupted')
  }
  const nodes = new Array<TreeNode>(n)
  for (let i = 0; i < n; i++) {
    nodes[i] = {
      id: i,
      parent: parent[i],
      name: pool[name[i]],
      sig: pool[sig[i]],
      cls: pool[cls[i]],
      total: total[i],
      self: self[i],
      count: count[i],
    }
  }
  return {
    totalWeight: w.u64(SEC_TOTAL_WEIGHT),
    nodes,
    filtered: w.bool(SEC_FILTERED),
    viewFiltered: w.bool(SEC_VIEW_FILTERED),
  }
}

/** Decode a binary Flame Graph into the exact shape returned by the JSON endpoint. */
export function decodeFlame(buffer: ArrayBuffer): FlameData {
  const w = new Wire(buffer)
  if (w.payloadType !== PAYLOAD_FLAME) {
    throw new WireError(`Expected Flame Graph payload, got payload type ${w.payloadType}`)
  }
  const pool = w.strings(SEC_STRINGS)
  const depth = w.column(SEC_FRAME_DEPTH)
  const start = w.column(SEC_FRAME_START)
  const width = w.column(SEC_FRAME_WIDTH)
  const name = w.column(SEC_FRAME_NAME)
  const node = w.column(SEC_FRAME_NODE)
  const n = depth.length
  if (start.length !== n || width.length !== n || name.length !== n || node.length !== n) {
    throw new WireError('Mismatched column lengths; payload is corrupted')
  }
  const frames = new Array<FlameFrame>(n)
  for (let i = 0; i < n; i++) {
    frames[i] = {
      depth: depth[i],
      start: start[i],
      width: width[i],
      name: pool[name[i]],
      nodeId: node[i],
    }
  }
  return {
    totalWeight: w.u64(SEC_TOTAL_WEIGHT),
    maxDepth: w.u64(SEC_MAX_DEPTH),
    frames,
  }
}
