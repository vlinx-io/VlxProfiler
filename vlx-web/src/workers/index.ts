import { setWireTransport } from '../api/client'
import type { RawPayload } from '../api/client'
import type { CallTree, FlameData } from '../api/types'
import { decodeCallTree, decodeFlame } from '../api/wire'
import type { FlameIndex } from '../utils/flame'
import { buildFlameIndex } from '../utils/flame'
import type { TreeIndex } from '../utils/tree'
import { buildTreeIndex } from '../utils/tree'
import type { WorkerRequest, WorkerResponse } from './analysis.worker'

// Main-thread facade for worker-backed indexing. Pages pass a data loader and receive the built index.
//
// A loader function is passed instead of pre-fetched bytes so binary decode failures can be retried:
// once an ArrayBuffer is transferred to the worker it becomes detached on the main thread, so falling
// back to JSON requires issuing a fresh request.
//
// If a Worker cannot be created (unsupported environment or page restrictions), this degrades
// gracefully to running the exact same code on the main thread. The UI may pause briefly during
// indexing, which is preferable to failing to open, and calling the same buildTreeIndex guarantees
// identical results.

export interface BuildResult<T> {
  index: T
  /** Time spent fetching the payload */
  fetchMs: number
  /** Total time spent decoding, parsing, and building the index */
  ms: number
  /** Portion of time spent decoding and parsing */
  parseMs: number
  /** Whether indexing ran in a Worker; false indicates main-thread fallback */
  offMainThread: boolean
  /** Whether this payload used binary wire transport or JSON */
  wire: boolean
}

type Pending = {
  resolve: (r: { index: unknown; ms: number; parseMs: number }) => void
  reject: (e: Error & { wireFailed?: boolean }) => void
}

let worker: Worker | null | undefined
const pending = new Map<number, Pending>()
let nextId = 1

/** Total number of indices successfully built in the Worker on this page (used by verification checks). */
let workerRuns = 0

function getWorker(): Worker | null {
  if (worker !== undefined) return worker
  try {
    worker = new Worker(new URL('./analysis.worker.ts', import.meta.url), { type: 'module' })
    worker.onmessage = (e: MessageEvent<WorkerResponse>) => {
      const p = pending.get(e.data.id)
      if (!p) return
      pending.delete(e.data.id)
      if (e.data.ok) {
        workerRuns++
        recordRuns()
        p.resolve({ index: e.data.index, ms: e.data.ms ?? 0, parseMs: e.data.parseMs ?? 0 })
      } else {
        const err: Error & { wireFailed?: boolean } = new Error(
          e.data.message || 'Worker failed to build index',
        )
        err.wireFailed = e.data.wireFailed
        p.reject(err)
      }
    }
    worker.onerror = () => {
      // If the worker crashes, discard it so subsequent requests fall back to the main thread instead of hanging
      for (const [, p] of pending) p.reject(new Error('Analysis worker crashed'))
      pending.clear()
      worker = null
    }
  } catch {
    worker = null
  }
  return worker
}

/** Exposes the run count on globalThis for browser verification scripts */
function recordRuns() {
  ;(globalThis as unknown as { __vlxWorkerRuns?: number }).__vlxWorkerRuns = workerRuns
}

function inWorker(
  kind: 'tree' | 'flame',
  payload: RawPayload,
): Promise<{ index: unknown; ms: number; parseMs: number }> | null {
  const w = getWorker()
  if (!w) return null
  const id = nextId++
  const req: WorkerRequest = { id, kind, buffer: payload.buffer, wire: payload.wire }
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject })
    try {
      w.postMessage(req, [payload.buffer])
    } catch (e) {
      pending.delete(id)
      reject(e instanceof Error ? e : new Error(String(e)))
    }
  })
}

const decoder = new TextDecoder()

function decode(kind: 'tree' | 'flame', payload: RawPayload): CallTree | FlameData {
  if (payload.wire) {
    return kind === 'tree' ? decodeCallTree(payload.buffer) : decodeFlame(payload.buffer)
  }
  return JSON.parse(decoder.decode(new Uint8Array(payload.buffer)))
}

function onMainThread(
  kind: 'tree' | 'flame',
  payload: RawPayload,
): { index: unknown; ms: number; parseMs: number } {
  const t0 = performance.now()
  const data = decode(kind, payload)
  const parseMs = performance.now() - t0
  const index =
    kind === 'tree' ? buildTreeIndex(data as CallTree) : buildFlameIndex(data as FlameData)
  return { index, ms: performance.now() - t0, parseMs }
}

async function build<T>(
  kind: 'tree' | 'flame',
  load: () => Promise<RawPayload>,
): Promise<BuildResult<T>> {
  const t0 = performance.now()
  let payload = await load()
  let fetchMs = performance.now() - t0

  const run = async (p: RawPayload) => {
    const inW = inWorker(kind, p)
    if (inW) return { r: await inW, offMainThread: true }
    return { r: onMainThread(kind, p), offMainThread: false }
  }

  try {
    const { r, offMainThread } = await run(payload)
    return { index: r.index as T, fetchMs, ms: r.ms, parseMs: r.parseMs, offMainThread, wire: payload.wire }
  } catch (e) {
    // Only retry when binary decoding itself failed: disable wire transport and re-fetch as JSON.
    // Because the original ArrayBuffer was transferred to the worker and detached, we must re-fetch.
    const wireFailed = (e as { wireFailed?: boolean }).wireFailed
    if (!wireFailed) throw e
    console.warn('[wire] Binary decode failed; falling back to JSON for this and subsequent requests:', e)
    setWireTransport(false)
    const t1 = performance.now()
    payload = await load()
    fetchMs += performance.now() - t1
    const { r, offMainThread } = await run(payload)
    return { index: r.index as T, fetchMs, ms: r.ms, parseMs: r.parseMs, offMainThread, wire: false }
  }
}

export function buildTreeIndexAsync(
  load: () => Promise<RawPayload>,
): Promise<BuildResult<TreeIndex>> {
  return build<TreeIndex>('tree', load)
}

export function buildFlameIndexAsync(
  load: () => Promise<RawPayload>,
): Promise<BuildResult<FlameIndex>> {
  return build<FlameIndex>('flame', load)
}
