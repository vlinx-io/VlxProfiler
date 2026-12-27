import type { FlameData, FlameFrame } from '../api/types'

// Flame Graph rendering index: bucketed by depth and sorted by start within each depth.
//
// Each paint only binary-searches visible depth rows to find the first intersecting frame
// and scans right until the viewport boundary, skipping all off-screen rectangles. Render
// time stays nearly constant across zoom levels even with 100k+ frames.
//
// Frames are stored in flat typed arrays rather than FlameFrame objects so Web Workers can
// zero-copy transfer buffers back to the main thread without expensive structured cloning.
// depthStart[d]..depthStart[d+1] gives the slice of frames at depth d.

export interface FlameIndex {
  /** Total number of frames. */
  count: number
  /** Start/end index range for depth d across the parallel typed arrays below. */
  depthStart: Int32Array
  start: Float64Array
  width: Float64Array
  depth: Int32Array
  nameId: Int32Array
  names: string[]
  /** Corresponding Call Tree node ID for each frame (used for cross-view navigation). */
  nodeId: Int32Array
  /** Deepest 0-based depth index; loop upper bound during rendering. */
  maxDepth: number
  /** Total number of depth levels (maxDepth + 1 as reported by the API and shown in the UI). */
  levels: number
  totalWeight: number
}

/** ArrayBuffers eligible for zero-copy transfer from a Web Worker to the main thread. */
export function flameTransferables(idx: FlameIndex): Transferable[] {
  return [
    idx.depthStart.buffer,
    idx.start.buffer,
    idx.width.buffer,
    idx.depth.buffer,
    idx.nameId.buffer,
    idx.nodeId.buffer,
  ]
}

/** Materialize a single FlameFrame object on demand (used for hover tooltips and breadcrumbs). */
export function frameOf(idx: FlameIndex, i: number): FlameFrame {
  return {
    depth: idx.depth[i],
    start: idx.start[i],
    width: idx.width[i],
    name: idx.names[idx.nameId[i]],
    nodeId: idx.nodeId[i],
  }
}

export function buildFlameIndex(data: FlameData): FlameIndex {
  const frames = data.frames
  const n = frames.length
  let maxDepth = 0
  for (let i = 0; i < n; i++) if (frames[i].depth > maxDepth) maxDepth = frames[i].depth

  // Counting-sort frames into depth buckets in two passes without allocating per-depth arrays.
  const depthStart = new Int32Array(maxDepth + 2)
  for (let i = 0; i < n; i++) depthStart[frames[i].depth + 1]++
  for (let d = 0; d <= maxDepth; d++) depthStart[d + 1] += depthStart[d]

  const cursor = depthStart.slice(0, maxDepth + 1)
  const start = new Float64Array(n)
  const width = new Float64Array(n)
  const depth = new Int32Array(n)
  const nameId = new Int32Array(n)
  const nodeId = new Int32Array(n)
  const names: string[] = []
  const seen = new Map<string, number>()

  for (let i = 0; i < n; i++) {
    const f = frames[i]
    const slot = cursor[f.depth]++
    start[slot] = f.start
    width[slot] = f.width
    depth[slot] = f.depth
    nodeId[slot] = f.nodeId
    const key = f.name ?? ''
    let id = seen.get(key)
    if (id === undefined) {
      id = names.length
      names.push(key)
      seen.set(key, id)
    }
    nameId[slot] = id
  }

  // The backend usually emits frames already sorted by depth and start; verify and sort only if needed.
  for (let d = 0; d <= maxDepth; d++) {
    const s = depthStart[d]
    const e = depthStart[d + 1]
    let sorted = true
    for (let i = s + 1; i < e; i++) {
      if (start[i - 1] > start[i]) {
        sorted = false
        break
      }
    }
    if (sorted) continue
    const order = Array.from({ length: e - s }, (_, k) => s + k)
    order.sort((a, b) => start[a] - start[b])
    const ts = order.map((k) => start[k])
    const tw = order.map((k) => width[k])
    const tn = order.map((k) => nameId[k])
    const to = order.map((k) => nodeId[k])
    for (let k = 0; k < order.length; k++) {
      start[s + k] = ts[k]
      width[s + k] = tw[k]
      nameId[s + k] = tn[k]
      nodeId[s + k] = to[k]
    }
  }

  return {
    count: n,
    depthStart,
    start,
    width,
    depth,
    nameId,
    names,
    nodeId,
    maxDepth,
    levels: data.maxDepth || maxDepth + 1,
    totalWeight: data.totalWeight || (n > 0 ? width[0] : 1),
  }
}

/**
 * Find the first frame at depth d whose right edge exceeds x, returning its flat array index.
 * Frames within a depth do not overlap and are ordered by start, so right edges are monotonic.
 * Returns depthStart[d + 1] if no frame at depth d extends past x.
 */
export function firstFrameAfter(idx: FlameIndex, d: number, x: number): number {
  let lo = idx.depthStart[d]
  let hi = idx.depthStart[d + 1]
  while (lo < hi) {
    const mid = (lo + hi) >> 1
    if (idx.start[mid] + idx.width[mid] > x) hi = mid
    else lo = mid + 1
  }
  return lo
}

/** Hit test: return the flat frame index at (depth, x), or -1 if none. */
export function frameAt(index: FlameIndex, depth: number, x: number): number {
  if (depth < 0 || depth > index.maxDepth) return -1
  const end = index.depthStart[depth + 1]
  const i = firstFrameAfter(index, depth, x)
  if (i >= end) return -1
  return x >= index.start[i] && x < index.start[i] + index.width[i] ? i : -1
}

/** Count frames whose names match the lowercased search query (used for the search match badge). */
export function countMatches(index: FlameIndex, lower: string): number {
  if (!lower) return 0
  // Match once against the deduplicated string table rather than lowercasing every frame instance.
  const hit = new Uint8Array(index.names.length)
  for (let i = 0; i < index.names.length; i++) {
    if (index.names[i].toLowerCase().includes(lower)) hit[i] = 1
  }
  let n = 0
  for (let i = 0; i < index.count; i++) if (hit[index.nameId[i]]) n++
  return n
}
