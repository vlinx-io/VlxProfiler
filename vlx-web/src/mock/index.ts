// Mock layer: replaces window.fetch and returns synthetic data matching docs/http-api.md routes.
//
// Routing through real fetch + JSON serialization instead of importing fake data directly
// ensures JSON parsing overhead for tens of thousands of nodes is included in frontend
// performance measurements, matching real backend behavior.

import type { CallTree, FlameData, SessionDetail } from '../api/types'
import {
  makeBacktrace,
  makeBookmarks,
  makeCallTree,
  makeClassHistogram,
  makeDominators,
  makeFlame,
  makeGcRoot,
  makeHeapObject,
  makeHotspots,
  makeLeaks,
  makeLockGraph,
  makeMonitorEvents,
  makeMonitorStats,
  makeProbeBacktrace,
  makeProbeEventDetail,
  makeProbeEvents,
  makeProbeHotspots,
  makeProbeList,
  makeProbeSplits,
  makeProbeControls,
  makeProbeTelemetry,
  makeRefs,
  makeSampling,
  makeSessionDetail,
  makeTelemetry,
  makeThreadDumps,
  makeThreads,
  makeTimeline,
} from './generators'

/** Synthetic dataset scale. Adjust these numbers to stress-test larger workloads. */
export const MOCK_SCALE = {
  treeNodes: 50_000,
  flameFrames: 100_000,
  classes: 2_000,
  threads: 40,
  monitorEvents: 800,
  probeEvents: 3500,
  telemetryPoints: 3_000,
}

const DURATION = 6_000_000_000

/** Sampling quality cycles by session ID across all four states; see /sampling below. */
const SAMPLING_VARIANTS = ['healthy', 'low', 'jvmti', 'none'] as const

const sessions = new Map<string, SessionDetail>()
sessions.set('s1', makeSessionDetail('s1', '/tmp/demo-full.vlxsnap', true))
sessions.set('s2', makeSessionDetail('s2', '/tmp/demo-cpu-only.vlxsnap', false))

// Cache generated datasets so a 50k-node tree is not rebuilt on every request.
const cache = new Map<string, unknown>()
function cached<T>(key: string, make: () => T): T {
  let v = cache.get(key) as T | undefined
  if (v === undefined) {
    v = make()
    cache.set(key, v)
  }
  return v
}

const cpuTree = (sid: string) => cached(`${sid}/cpu/tree`, () => makeCallTree(hash(sid) + 1, MOCK_SCALE.treeNodes, 500_000))
const allocTree = (sid: string) => cached(`${sid}/alloc/tree`, () => makeCallTree(hash(sid) + 2, MOCK_SCALE.treeNodes, 200_000))

function hash(s: string): number {
  let h = 2166136261
  for (let i = 0; i < s.length; i++) h = Math.imul(h ^ s.charCodeAt(i), 16777619)
  return h >>> 0
}

/**
 * Diff two synthetic thread dumps using the same semantics as the backend: match by thread ID
 * and mark a thread as changed when its stack or state differs.
 *
 * This logic is intentionally duplicated in the mock so the mock produces the expected response
 * shape without coupling directly to backend code.
 */
function makeDumpDiff(a: ReturnType<typeof makeThreadDumps>[number], b: ReturnType<typeof makeThreadDumps>[number]) {
  const flat = (d: typeof a) =>
    new Map(d.groups.flatMap((g) => g.threads.map((t) => [t.threadId, { ...t, stackId: g.stackId, stackTop: g.stackTop }])))
  const before = flat(a)
  const after = flat(b)
  const added = [...after.values()].filter((t) => !before.has(t.threadId))
  const removed = [...before.values()].filter((t) => !after.has(t.threadId))
  const changed = [...before.values()]
    .filter((t) => {
      const other = after.get(t.threadId)
      return other !== undefined && (other.stackId !== t.stackId || other.state !== t.state)
    })
    .map((t) => {
      const other = after.get(t.threadId)!
      return {
        threadId: t.threadId,
        name: t.name,
        fromState: t.state,
        toState: other.state,
        fromStackTop: t.stackTop,
        toStackTop: other.stackTop,
        fromStackId: t.stackId,
        toStackId: other.stackId,
      }
    })
  const side = (d: typeof a) => ({
    index: d.index,
    timeNanos: d.timeNanos,
    label: d.label,
    threadCount: d.threadCount,
  })
  return {
    a: side(a),
    b: side(b),
    counts: {
      added: added.length,
      removed: removed.length,
      changed: changed.length,
      same: before.size - removed.length - changed.length,
    },
    added,
    removed,
    changed,
    virtualThreads: { liveAtA: a.liveVirtualThreads, liveAtB: b.liveVirtualThreads },
  }
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

const notFound = (msg: string) => json({ error: msg }, 404)

async function handle(url: URL, init: RequestInit | undefined): Promise<Response> {
  const method = (init?.method ?? 'GET').toUpperCase()
  const p = url.pathname
  const q = url.searchParams

  if (p === '/api/sessions' && method === 'GET') {
    return json({ sessions: [...sessions.values()] })
  }

  if (p === '/api/sessions/open' && method === 'POST') {
    const body = JSON.parse(String(init?.body ?? '{}')) as { path?: string }
    const path = body.path?.trim()
    if (!path) return json({ error: 'Snapshot path is required' }, 400)
    if (!path.endsWith('.vlxsnap')) return json({ error: `Not a snapshot file: ${path}` }, 400)
    const id = 's' + (sessions.size + 1)
    const s = makeSessionDetail(id, path, true)
    sessions.set(id, s)
    return json(s)
  }

  const m = /^\/api\/sessions\/([^/]+)(\/.*)?$/.exec(p)
  if (!m) return notFound('Unknown endpoint: ' + p)
  const sid = decodeURIComponent(m[1])
  const rest = m[2] ?? ''
  const session = sessions.get(sid)
  if (!session) return notFound('Session not found: ' + sid)

  if (rest === '') {
    if (method === 'DELETE') {
      sessions.delete(sid)
      return new Response(null, { status: 204 })
    }
    return json(session)
  }

  // ---- Sampling quality
  // Cycles across all four states: s1 healthy, s2 low, s3 JVMTI fallback, s4 legacy snapshot without metrics.
  if (rest === '/sampling') {
    const n = Number(sid.replace(/^s/, '')) - 1
    return json(makeSampling(SAMPLING_VARIANTS[(Number.isFinite(n) ? Math.max(0, n) : 0) % SAMPLING_VARIANTS.length]))
  }

  // ---- CPU / Allocation
  if (rest === '/cpu/tree') return json(sliceTree(cpuTree(sid), q))
  if (rest === '/alloc/tree') return json(sliceTree(allocTree(sid), q))

  // Instrumentation mode. Reuses the CPU tree shape with invocation-like counts to exercise the UI layout.
  if (rest === '/instrument/tree') return json(sliceTree(cpuTree(sid), q))
  if (rest === '/instrument/flame') {
    return json(makeFlame(hash(sid) + 3, MOCK_SCALE.flameFrames, cpuTree(sid).totalWeight))
  }
  if (rest === '/instrument/hotspots') {
    const list = cached(`${sid}/instrument/hotspots`, () => makeHotspots(cpuTree(sid)))
    return json({
      totalWeight: list.totalWeight,
      hotspots: list.hotspots.map((h, i) => ({ ...h, count: (i + 1) * 1237 })),
    })
  }
  // Request tracing. Provides a two-span sample trace to exercise the page layout.
  if (rest === '/traces') {
    return json({
      enabled: true,
      continued: 1,
      injected: 1,
      injectFailed: 0,
      malformed: 0,
      overflow: 0,
      batchShared: 0,
      untrackedCalls: 0,
      splitCalls: 0,
      spanCount: 2,
      traceCount: 1,
      waitingSpanCount: 1,
      traces: [
        {
          traceId: '4bf92f3577b34da6a3ce929d0e0e4736',
          rootName: 'GET http://inventory/api/stock/{}',
          rootKind: 'client',
          spanCount: 2,
          serverSpans: 1,
          clientSpans: 1,
          startNanos: 1_000_000,
          localSpanNanos: 12_400_000,
          longestSpanNanos: 12_400_000,
          busyNanos: 3_600_000,
          waitNanos: 9_600_000,
        },
      ],
    })
  }
  // Must precede the /traces/{id} prefix match below so nested /calls routes are not shadowed.
  const spanCallsMatch = /^\/traces\/([^/]+)\/spans\/([^/]+)\/calls$/.exec(rest)
  if (spanCallsMatch) {
    const calls = [
      { id: 11, timeNanos: 1_200_000, durationNanos: 2_100_000, probeName: 'JDBC',
        payload: 'select * from stock where sku = ?', threw: false },
      { id: 12, timeNanos: 4_400_000, durationNanos: 900_000, probeName: 'Redis',
        payload: 'GET stock:{}', threw: false },
    ]
    return json({
      traceId: decodeURIComponent(spanCallsMatch[1]),
      spanId: spanCallsMatch[2],
      spanName: 'GET http://inventory/api/stock/{}',
      threadId: 3,
      threadName: 'http-nio-8080-exec-1',
      fromNanos: 1_000_000,
      toNanos: 13_400_000,
      // Provide a non-zero overlap count so the nested-span notice is exercised in mock mode
      overlappingSpanCount: 1,
      inferred: true,
      callCount: calls.length,
      totalNanos: calls.reduce((n, c) => n + c.durationNanos, 0),
      calls,
    })
  }
  if (rest.startsWith('/traces/')) {
    return json({
      traceId: decodeURIComponent(rest.slice('/traces/'.length)),
      spanCount: 2,
      startNanos: 1_000_000,
      localSpanNanos: 12_400_000,
      busyNanos: 3_600_000,
      waitNanos: 9_600_000,
      spans: [
        {
          spanId: '00f067aa0ba902b7',
          parentSpanId: '0000000000000000',
          parentIsRemote: false,
          name: 'GET http://inventory/api/stock/{}',
          kind: 'client',
          startNanos: 1_000_000,
          durationNanos: 12_400_000,
          // Most of this span is spent waiting on downstream I/O so busy vs. wait columns are distinct
          waitNanos: 9_600_000,
          busyNanos: 2_800_000,
          threadId: 3,
          threadName: 'http-nio-8080-exec-1',
        },
        {
          spanId: '1a2b3c4d5e6f7a8b',
          parentSpanId: '9f8e7d6c5b4a3928',
          parentIsRemote: true,
          name: 'GET /audit/{}',
          kind: 'server',
          startNanos: 4_000_000,
          durationNanos: 800_000,
          waitNanos: 0,
          busyNanos: 800_000,
          threadId: 4,
          threadName: 'http-nio-8080-exec-2',
        },
      ],
    })
  }
  if (rest === '/instrument/tuning') {
    const list = cached(`${sid}/instrument/hotspots`, () => makeHotspots(cpuTree(sid)))
    const top = list.hotspots[0]
    const invocations = 2_000_000
    const nanosPerCall = 18.4
    const overhead = Math.round(invocations * nanosPerCall)
    return json({
      usable: true,
      nanosPerCall,
      totalInvocations: invocations + 3801,
      totalSelfNanos: list.totalWeight,
      totalOverheadNanos: overhead,
      overheadShare: overhead / (overhead + list.totalWeight),
      suggestedFilter: `ignored:${top ? top.cls : 'com.demo.Trivial'}`,
      advice: top
        ? [
            {
              className: top.cls,
              hottestMethod: top.name.slice(top.name.lastIndexOf('.') + 1),
              methodCount: 1,
              invocations,
              selfNanos: Math.round(overhead / 2),
              overheadNanos: overhead,
              overheadShare: 2 / 3,
              suggestedRule: `ignored:${top.cls}`,
            },
          ]
        : [],
    })
  }

  if (rest === '/cpu/hotspots' || rest === '/alloc/hotspots') {
    const tree = rest.startsWith('/cpu') ? cpuTree(sid) : allocTree(sid)
    const methodParam = q.get('method')
    if (methodParam !== null) {
      const hs = cached(`${sid}${rest}/list`, () => makeHotspots(tree))
      const hot = hs.hotspots[Number(methodParam)]
      if (!hot) return notFound('Method not found')
      return json(makeBacktrace(tree, hot.name))
    }
    return json(cached(`${sid}${rest}/list`, () => makeHotspots(tree)))
  }

  if (rest === '/cpu/flame') {
    const f = cached(`${sid}/cpu/flame`, () =>
      makeFlame(hash(sid) + 3, MOCK_SCALE.flameFrames, cpuTree(sid).totalWeight),
    )
    return json(scaleFlame(f, q))
  }

  // ---- Heap
  if (rest === '/heap/classes') {
    return json(cached(`${sid}/heap/classes`, () => makeClassHistogram(hash(sid) + 4, MOCK_SCALE.classes)))
  }
  if (rest === '/heap/dominators') {
    const parent = Number(q.get('parent') ?? -1)
    const limit = Number(q.get('limit') ?? 100)
    return json({ parent, children: makeDominators(hash(sid), parent, limit) })
  }
  if (rest === '/heap/leaks') {
    return json(cached(`${sid}/heap/leaks`, () => makeLeaks(hash(sid))))
  }
  const objMatch = /^\/heap\/objects\/(\d+)(\/.*)?$/.exec(rest)
  if (objMatch) {
    const oid = Number(objMatch[1])
    const sub = objMatch[2] ?? ''
    if (sub === '') return json(makeHeapObject(hash(sid), oid))
    if (sub === '/refs/out') return json(makeRefs(hash(sid), oid, 'out'))
    if (sub === '/refs/in') return json(makeRefs(hash(sid), oid, 'in'))
    if (sub === '/gcroot') return json(makeGcRoot(hash(sid), oid))
  }

  // ---- Threads & Monitors
  const threads = cached(`${sid}/threads`, () => makeThreads(hash(sid) + 6, MOCK_SCALE.threads))
  if (rest === '/threads') return json(threads)
  if (rest === '/threads/timeline') {
    return json(cached(`${sid}/threads/timeline`, () => makeTimeline(hash(sid), threads, DURATION)))
  }
  const events = () =>
    cached(`${sid}/monitors/events`, () => makeMonitorEvents(hash(sid), MOCK_SCALE.monitorEvents, DURATION, threads))
  if (rest === '/monitors/events') return json(events())
  if (rest === '/monitors/stats') return json(cached(`${sid}/monitors/stats`, () => makeMonitorStats(events())))
  if (rest === '/monitors/graph') {
    // Half-open interval [from, to); default to the end of the timeline when omitted
    const from = Number(q.get('from') ?? 0)
    const to = Number(q.get('to') ?? DURATION + 1)
    return json(cached(`${sid}/monitors/graph/${from}/${to}`, () => makeLockGraph(events(), from, to)))
  }

  // ---- Thread Dumps
  const dumps = () => cached(`${sid}/threads/dumps`, () => makeThreadDumps(hash(sid), threads, DURATION))
  if (rest === '/threads/dumps') {
    const all = dumps()
    return json({
      count: all.length,
      dumps: all.map(({ groups: _groups, ...summary }) => summary),
    })
  }
  if (rest === '/threads/dumps/diff') {
    const all = dumps()
    const a = all[Number(q.get('a') ?? 0)] ?? all[0]
    const b = all[Number(q.get('b') ?? 1)] ?? all[all.length - 1]
    return json(makeDumpDiff(a, b))
  }
  const dumpMatch = /^\/threads\/dumps\/(\d+)$/.exec(rest)
  if (dumpMatch) {
    const one = dumps()[Number(dumpMatch[1])]
    if (!one) return json({ error: 'Thread dump not found' }, 404)
    return json(one)
  }

  // ---- Probes
  const probeEvents = () =>
    cached(`${sid}/probes/events`, () => makeProbeEvents(hash(sid), MOCK_SCALE.probeEvents, DURATION, threads))
  if (rest === '/probes') return json(cached(`${sid}/probes`, () => makeProbeList(probeEvents())))
  if (rest === '/probes/events') return json(probeEvents())
  if (rest === '/probes/splits') {
    const sort = q.get('sort') ?? 'total'
    const children = q.get('children') === 'true'
    return json(
      cached(`${sid}/probes/splits/${sort}/${children}`, () =>
        makeProbeSplits(probeEvents(), sort, children),
      ),
    )
  }
  if (rest === '/probes/backtrace') {
    const payload = q.get('payload') ?? ''
    return json(
      cached(`${sid}/probes/backtrace/${payload}`, () =>
        makeProbeBacktrace(probeEvents(), payload),
      ),
    )
  }
  if (rest === '/probes/controls') {
    return json(cached(`${sid}/probes/controls`, () => makeProbeControls(hash(sid), DURATION)))
  }
  if (rest === '/probes/telemetry') {
    const buckets = Number(q.get('buckets') ?? 120)
    return json(cached(`${sid}/probes/telemetry/${buckets}`, () => makeProbeTelemetry(hash(sid), buckets, DURATION)))
  }
  if (rest === '/probes/hotspots') {
    const sort = q.get('sort') ?? 'total'
    return json(cached(`${sid}/probes/hotspots/${sort}`, () => makeProbeHotspots(probeEvents(), sort)))
  }
  const probeEventMatch = /^\/probes\/events\/(\d+)$/.exec(rest)
  if (probeEventMatch) {
    const detail = makeProbeEventDetail(probeEvents(), Number(probeEventMatch[1]))
    return detail ? json(detail) : notFound('Probe event not found')
  }

  // ---- Telemetries
  if (rest === '/telemetry') {
    const ids = (q.get('channels') ?? '0,4,5,6').split(',').map(Number).filter((n) => !Number.isNaN(n))
    return json(
      cached(`${sid}/telemetry/${ids.join('_')}`, () =>
        makeTelemetry(hash(sid), ids, DURATION, MOCK_SCALE.telemetryPoints),
      ),
    )
  }

  if (rest === '/bookmarks') {
    return json(cached(`${sid}/bookmarks`, () => makeBookmarks(DURATION)))
  }

  return notFound('Unknown endpoint: ' + p)
}

/** Scale tree weights by thread state so filter changes are visible without altering tree shape. */
function sliceTree(tree: CallTree, q: URLSearchParams): CallTree {
  const state = q.get('threadState') ?? 'runnable'
  const factor = { runnable: 1, waiting: 0.42, blocked: 0.17, netio: 0.28, fileio: 0.09, all: 1.9 }[state] ?? 1
  if (factor === 1) return tree
  return {
    totalWeight: Math.round(tree.totalWeight * factor),
    nodes: tree.nodes.map((n) => ({
      ...n,
      total: Math.round(n.total * factor),
      self: Math.round(n.self * factor),
    })),
  }
}

function scaleFlame(f: FlameData, q: URLSearchParams): FlameData {
  const state = q.get('threadState') ?? 'runnable'
  if (state === 'runnable') return f
  return f
}

let installed = false

export function installMock() {
  if (installed) return
  installed = true
  const original = globalThis.fetch.bind(globalThis)
  globalThis.fetch = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const raw = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url
    const url = new URL(raw, location.origin)
    if (!url.pathname.startsWith('/api/')) return original(input as RequestInfo, init)
    const started = performance.now()
    const res = await handle(url, init ?? (input instanceof Request ? { method: input.method } : undefined))
    // Add a brief delay so loading states remain observable in the UI
    await new Promise((r) => setTimeout(r, 20))
    console.debug(
      `[mock] ${url.pathname}${url.search} -> ${res.status}, generated in ${(performance.now() - started).toFixed(1)}ms`,
    )
    return res
  }
  console.info('[mock] Offline mock data enabled, scale:', MOCK_SCALE)
}

export const MOCK_ENABLED = import.meta.env.VITE_USE_MOCK === '1'
