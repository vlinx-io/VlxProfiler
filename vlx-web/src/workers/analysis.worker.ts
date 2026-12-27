/// <reference lib="webworker" />

// Call Tree and Flame Graph index construction runs on this worker thread.
//
// The main thread obtains the raw response bytes (Response.arrayBuffer(), which already avoids
// blocking the main thread) and transfers them here. Decoding, parsing, and index construction
// all happen in the worker, leaving the main thread responsive for rendering, clicks, and scrolling.
//
// Bytes arrive in two formats: VLXW binary or JSON text, distinguished by the `wire` flag. Both
// paths are decoded here because decoding itself takes tens of milliseconds.
//
// Index construction calls the exact functions from utils/tree.ts and utils/flame.ts rather than
// duplicating them, ensuring the worker and main-thread fallback paths always produce identical
// indices. Decoding likewise reuses api/wire.ts directly.

import { decodeCallTree, decodeFlame } from '../api/wire'
import { buildFlameIndex, flameTransferables } from '../utils/flame'
import { buildTreeIndex, treeTransferables } from '../utils/tree'

export interface WorkerRequest {
  id: number
  kind: 'tree' | 'flame'
  buffer: ArrayBuffer
  /** true if buffer is VLXW binary, false if JSON text */
  wire: boolean
}

export interface WorkerResponse {
  id: number
  ok: boolean
  /** Total time spent decoding, parsing, and building the index (displayed in the UI) */
  ms?: number
  /** Portion of time spent decoding and parsing, reported separately to isolate bottlenecks */
  parseMs?: number
  index?: unknown
  message?: string
  /**
   * True when failure occurred during binary decoding. The main thread disables binary
   * transport and retries once via JSON; other failures are not retried.
   */
  wireFailed?: boolean
}

const decoder = new TextDecoder()

self.onmessage = (e: MessageEvent<WorkerRequest>) => {
  const { id, kind, buffer, wire } = e.data
  const t0 = performance.now()
  let decoded = false
  try {
    const data = wire
      ? kind === 'tree'
        ? decodeCallTree(buffer)
        : decodeFlame(buffer)
      : JSON.parse(decoder.decode(new Uint8Array(buffer)))
    decoded = true
    const parseMs = performance.now() - t0
    if (kind === 'tree') {
      const index = buildTreeIndex(data)
      const reply: WorkerResponse = { id, ok: true, ms: performance.now() - t0, parseMs, index }
      ;(self as unknown as Worker).postMessage(reply, treeTransferables(index))
    } else {
      const index = buildFlameIndex(data)
      const reply: WorkerResponse = { id, ok: true, ms: performance.now() - t0, parseMs, index }
      ;(self as unknown as Worker).postMessage(reply, flameTransferables(index))
    }
  } catch (err) {
    const reply: WorkerResponse = {
      id,
      ok: false,
      message: err instanceof Error ? err.message : String(err),
      wireFailed: wire && !decoded,
    }
    ;(self as unknown as Worker).postMessage(reply)
  }
}
