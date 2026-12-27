// Synthetic mock data generators.
//
// Sized to realistic production scale (50k call tree nodes, 100k flame graph frames,
// 2,000 class histogram rows) so virtual scrolling and Canvas rendering are validated
// at full scale.
//
// Uses deterministic mulberry32 PRNG seeds so reloads produce identical datasets for
// reproducible performance benchmarks and debugging.

import type {
  Backtrace,
  Bookmark,
  BookmarkList,
  CallTree,
  ClassHistogram,
  DominatorChild,
  FlameData,
  FlameFrame,
  GcRootPath,
  HeapObject,
  HotspotList,
  LeakReport,
  LockGraph,
  MonitorEventList,
  MonitorStats,
  ProbeEvent,
  ProbeEventDetail,
  ProbeEventList,
  ProbeGroup,
  ProbeHotspots,
  ProbeList,
  ProbeBacktrace,
  ProbeSplit,
  ProbeSplitChild,
  ProbeSplits,
  ProbeControlObject,
  ProbeControlObjects,
  ProbeTelemetry,
  RefList,
  SamplingQuality,
  SessionDetail,
  Telemetry,
  ThreadList,
  ThreadTimeline,
  TreeNode,
} from '../api/types'
import { TELEMETRY_CHANNELS } from '../api/types'

function mulberry32(seed: number) {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6d2b79f5) >>> 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const PACKAGES = [
  'java.lang',
  'java.util',
  'java.util.concurrent',
  'java.io',
  'java.net',
  'sun.nio.ch',
  'jdk.internal.misc',
  'org.springframework.web.servlet',
  'org.springframework.beans.factory',
  'org.springframework.jdbc.core',
  'org.apache.catalina.core',
  'org.apache.coyote.http11',
  'io.netty.channel.nio',
  'io.netty.buffer',
  'com.fasterxml.jackson.databind',
  'org.hibernate.engine.query',
  'com.zaxxer.hikari.pool',
  'ch.qos.logback.classic',
  'com.demo.web',
  'com.demo.service',
  'com.demo.repository',
  'com.demo.support',
]

const CLASS_WORDS = [
  'Order', 'User', 'Payment', 'Invoice', 'Cache', 'Buffer', 'Channel', 'Handler',
  'Resolver', 'Adapter', 'Registry', 'Session', 'Context', 'Filter', 'Codec',
  'Pool', 'Worker', 'Dispatcher', 'Mapper', 'Validator', 'Serializer', 'Index',
]
const CLASS_SUFFIX = ['Service', 'Impl', 'Manager', 'Holder', 'Factory', 'Support', 'Task', '']
const METHOD_WORDS = [
  'process', 'handle', 'resolve', 'compute', 'read', 'write', 'flush', 'encode',
  'decode', 'lookup', 'apply', 'invoke', 'doFilter', 'run', 'accept', 'poll',
  'merge', 'load', 'store', 'validate', 'render', 'commit',
]
const SIGS = ['()V', '(Ljava/lang/Object;)V', '(I)Ljava/lang/String;', '([BII)I', '()Ljava/util/List;']

/** Build a reusable method pool so identical methods aggregate consistently across the tree. */
function buildMethodPool(rnd: () => number, size: number) {
  const pool: { name: string; cls: string; sig: string }[] = []
  for (let i = 0; i < size; i++) {
    const pkg = PACKAGES[(rnd() * PACKAGES.length) | 0]
    const cls =
      pkg +
      '.' +
      CLASS_WORDS[(rnd() * CLASS_WORDS.length) | 0] +
      CLASS_SUFFIX[(rnd() * CLASS_SUFFIX.length) | 0]
    const m = METHOD_WORDS[(rnd() * METHOD_WORDS.length) | 0] + (rnd() < 0.35 ? (i % 7) : '')
    pool.push({ name: cls + '.' + m, cls, sig: SIGS[(rnd() * SIGS.length) | 0] })
  }
  return pool
}

// ---------------------------------------------------------------- Call Tree

const MAX_DEPTH = 40

export function makeCallTree(seed: number, nodeCount: number, unitScale: number): CallTree {
  const rnd = mulberry32(seed)
  const pool = buildMethodPool(rnd, 3000)

  const parent = new Int32Array(nodeCount)
  const depth = new Int32Array(nodeCount)
  const self = new Float64Array(nodeCount)
  const total = new Float64Array(nodeCount)
  const count = new Int32Array(nodeCount)
  const method = new Int32Array(nodeCount)

  parent[0] = -1
  method[0] = 0
  self[0] = 0
  count[0] = 1

  for (let i = 1; i < nodeCount; i++) {
    const prev = i - 1
    let p: number
    const r = rnd()
    if (r < 0.45 && depth[prev] < MAX_DEPTH) {
      // Descend deeper to simulate a nested method call
      p = prev
    } else {
      // Pop a few frames before calling another method so sibling branches form
      let up = 1 + ((rnd() * 4) | 0)
      p = prev
      while (up-- > 0 && parent[p] >= 0) p = parent[p]
    }
    parent[i] = p
    depth[i] = depth[p] + 1
    method[i] = (rnd() * pool.length) | 0
    // Heavy-tailed self weight distribution matching real-world profiling samples
    const base = rnd() ** 4
    self[i] = Math.round(base * unitScale)
    count[i] = 1 + ((rnd() * 60) | 0)
  }

  // Parent indices are strictly smaller than child indices; accumulate totals bottom-up
  for (let i = 0; i < nodeCount; i++) total[i] = self[i]
  for (let i = nodeCount - 1; i > 0; i--) total[parent[i]] += total[i]

  const nodes: TreeNode[] = new Array(nodeCount)
  for (let i = 0; i < nodeCount; i++) {
    const m = pool[method[i]]
    nodes[i] = {
      id: i,
      parent: parent[i],
      name: i === 0 ? 'All Threads' : m.name,
      cls: i === 0 ? '' : m.cls,
      sig: i === 0 ? '' : m.sig,
      total: total[i],
      self: self[i],
      count: count[i],
    }
  }
  return { totalWeight: total[0], nodes }
}

// ---------------------------------------------------------------- Flame Graph

export function makeFlame(seed: number, frameCount: number, totalWeight: number): FlameData {
  const rnd = mulberry32(seed)
  const pool = buildMethodPool(rnd, 2000)

  const frames: FlameFrame[] = []
  // Breadth-first subdivision emits frames per level in ascending start order,
  // avoiding a sort pass during frontend indexing
  const queue: { depth: number; start: number; width: number }[] = [
    { depth: 0, start: 0, width: totalWeight },
  ]
  let head = 0
  const minWidth = totalWeight / 4_000_000
  const maxDepth = 30

  while (head < queue.length && frames.length < frameCount) {
    const it = queue[head++]
    frames.push({
      depth: it.depth,
      start: it.start,
      width: it.width,
      name: it.depth === 0 ? 'all' : pool[(rnd() * pool.length) | 0].name,
      nodeId: frames.length,
    })
    if (it.depth >= maxDepth || it.width < minWidth) continue

    const kids = 1 + ((rnd() * 4) | 0)
    // Reserve part of the width as self time visible on top of the frame
    const childTotal = it.width * (0.55 + rnd() * 0.4)
    const weights: number[] = []
    let sum = 0
    for (let k = 0; k < kids; k++) {
      const w = 0.15 + rnd() ** 2
      weights.push(w)
      sum += w
    }
    let cursor = it.start + (it.width - childTotal) * rnd() * 0.3
    for (let k = 0; k < kids; k++) {
      const w = (weights[k] / sum) * childTotal
      if (w >= minWidth) queue.push({ depth: it.depth + 1, start: cursor, width: w })
      cursor += w
    }
  }

  let maxD = 0
  for (const f of frames) if (f.depth > maxD) maxD = f.depth
  return { totalWeight, maxDepth: maxD, frames }
}

// ---------------------------------------------------------------- Hot Spots

export function makeHotspots(tree: CallTree, limit = 300): HotspotList {
  const bySelf = new Map<string, { self: number; total: number; count: number; cls: string; sig: string }>()
  for (const n of tree.nodes) {
    if (n.parent < 0) continue
    let e = bySelf.get(n.name)
    if (!e) {
      e = { self: 0, total: 0, count: 0, cls: n.cls, sig: n.sig }
      bySelf.set(n.name, e)
    }
    e.self += n.self
    e.total += n.total
    e.count += n.count
  }
  const rows = [...bySelf.entries()]
    .map(([name, v], i) => ({ methodId: i, name, cls: v.cls, sig: v.sig, self: v.self, total: v.total, count: v.count }))
    .sort((a, b) => b.self - a.self)
    .slice(0, limit)
    .map((r, i) => ({ ...r, methodId: i }))
  return { totalWeight: tree.totalWeight, hotspots: rows }
}

/** Backtrace tree: rooted at the hot method with callers merged by name downward. */
export function makeBacktrace(tree: CallTree, methodName: string): Backtrace {
  const nodes: TreeNode[] = [
    { id: 0, parent: -1, name: methodName, cls: '', sig: '', total: 0, self: 0, count: 0 },
  ]
  const keyToId = new Map<string, number>()
  const MAX_UP = 14

  for (const n of tree.nodes) {
    if (n.name !== methodName) continue
    nodes[0].total += n.total
    nodes[0].self += n.self
    nodes[0].count += n.count

    let cur = n.parent
    let parentId = 0
    let path = ''
    let up = 0
    while (cur >= 0 && up++ < MAX_UP) {
      const caller = tree.nodes[cur]
      path += '\0' + caller.name
      let id = keyToId.get(path)
      if (id === undefined) {
        id = nodes.length
        keyToId.set(path, id)
        nodes.push({
          id,
          parent: parentId,
          name: caller.name,
          cls: caller.cls,
          sig: caller.sig,
          total: 0,
          self: 0,
          count: 0,
        })
      }
      nodes[id].total += n.total
      nodes[id].count += n.count
      parentId = id
      cur = caller.parent
    }
  }
  return { totalWeight: nodes[0].total, nodes }
}

// ---------------------------------------------------------------- Heap

export function makeClassHistogram(seed: number, classCount: number): ClassHistogram {
  const rnd = mulberry32(seed)
  const pool = buildMethodPool(rnd, classCount)
  const builtin = ['byte[]', 'char[]', 'int[]', 'java.lang.String', 'java.lang.Object[]', 'java.util.HashMap$Node']
  const classes = []
  let totalObjects = 0
  let totalShallow = 0
  for (let i = 0; i < classCount; i++) {
    const name = i < builtin.length ? builtin[i] : pool[i % pool.length].cls + (rnd() < 0.1 ? '[]' : '')
    const count = Math.max(1, Math.round((rnd() ** 3) * 900_000))
    const shallow = count * (16 + Math.round(rnd() * 200))
    const retained = Math.round(shallow * (1 + rnd() * 6))
    totalObjects += count
    totalShallow += shallow
    classes.push({ classId: i, name, count, shallow, retained })
  }
  classes.sort((a, b) => b.shallow - a.shallow)
  return { totalObjects, totalShallow, classes }
}

/** Lazy Dominator Tree generator: derives children deterministically from parent OID. */
export function makeDominators(seed: number, parent: number, limit: number): DominatorChild[] {
  const rnd = mulberry32(seed + parent * 7919 + 13)
  const pool = buildMethodPool(rnd, 60)
  const parentRetained = parent < 0 ? 3_800_000_000 : Math.max(64, 900_000_000 / (1 + Math.abs(parent) % 5000))
  const n = parent < 0 ? limit : Math.min(limit, (rnd() * 24) | 0)
  const out: DominatorChild[] = []
  let remain = parentRetained * 0.9
  for (let i = 0; i < n; i++) {
    const retained = Math.max(32, Math.round(remain * (0.05 + rnd() * 0.35)))
    remain = Math.max(0, remain - retained)
    const oid = ((parent < 0 ? 1000 : parent * 31) + i * 977 + ((rnd() * 900) | 0)) % 4_000_000
    out.push({
      oid,
      className: rnd() < 0.25 ? 'byte[]' : pool[(rnd() * pool.length) | 0].cls,
      shallow: 16 + ((rnd() * 400) | 0),
      retained,
      childCount: retained > 4096 ? 1 + ((rnd() * 20) | 0) : 0,
      label: i === 0 && parent < 0 ? 'LEAKED' : undefined,
    })
  }
  out.sort((a, b) => b.retained - a.retained)
  return out
}

export function makeHeapObject(seed: number, oid: number): HeapObject {
  const rnd = mulberry32(seed + oid)
  const pool = buildMethodPool(rnd, 40)
  const className = pool[0].cls
  const fieldCount = 2 + ((rnd() * 8) | 0)
  const fields = []
  for (let i = 0; i < fieldCount; i++) {
    const isRef = rnd() < 0.6
    fields.push({
      name: METHOD_WORDS[(rnd() * METHOD_WORDS.length) | 0] + i,
      type: isRef ? pool[(rnd() * pool.length) | 0].cls : ['int', 'long', 'boolean', 'double'][(rnd() * 4) | 0],
      value: isRef ? '→' : String(Math.round(rnd() * 100000)),
      refOid: isRef ? (oid * 13 + i * 71) % 4_000_000 : undefined,
    })
  }
  // Value summaries: only array, string, and collection are stored in snapshots;
  // leave a fraction empty so the "not recorded" UI state is exercised.
  const kinds = ['array', 'string', 'collection', ''] as const
  const valueKind = kinds[(rnd() * kinds.length) | 0]
  const recorded = rnd() < 0.7
  return {
    oid,
    className,
    shallow: 16 + fieldCount * 8,
    retained: Math.round(1000 + rnd() * 5_000_000),
    gcRoot: rnd() < 0.05,
    fields,
    valueKind,
    value: recorded ? (rnd() * 4096) | 0 : -1,
    hasText: valueKind === 'string' && rnd() < 0.5,
    text: 'SELECT * FROM orders WHERE id = ?',
  }
}

/** Leak Suspects: two suspects, one with a distinct accumulation point and one self-accumulating. */
export function makeLeaks(seed: number): LeakReport {
  const rnd = mulberry32(seed + 991)
  const pool = buildMethodPool(rnd, 40)
  const totalReachable = 3_800_000_000
  const suspects = [0, 1].map((i) => {
    const retained = Math.round(totalReachable * (0.32 - i * 0.14))
    const cls = pool[(rnd() * pool.length) | 0].cls
    const oid = 1000 + i * 977
    const accumulationOid = i === 0 ? oid + 13 : oid
    return {
      oid,
      className: cls,
      description: cls,
      retained,
      share: retained / totalReachable,
      accumulationOid,
      accumulationDescription: i === 0 ? 'java.lang.Object[]' : cls,
      accumulationRetained: Math.round(retained * 0.96),
      summary: `${cls} retains ${Math.round(retained / 1024 / 1024)} MB (${(
        (retained / totalReachable) * 100
      ).toFixed(1)}% of reachable heap).`,
      topClasses: [0, 1, 2].map((k) => ({
        className: k === 0 ? 'byte[]' : pool[(rnd() * pool.length) | 0].cls,
        retained: Math.round(retained * (0.5 - k * 0.15)),
        count: 1000 * (k + 1),
      })),
    }
  })
  return { totalReachable, reachableObjects: 27_000_000, threshold: 0.1, suspects }
}

export function makeRefs(seed: number, oid: number, dir: 'out' | 'in'): RefList {
  const rnd = mulberry32(seed + oid + (dir === 'out' ? 1 : 2))
  const pool = buildMethodPool(rnd, 40)
  const n = dir === 'out' ? 3 + ((rnd() * 20) | 0) : 1 + ((rnd() * 12) | 0)
  const refs = []
  for (let i = 0; i < n; i++) {
    refs.push({
      oid: (oid * 17 + i * 101 + 7) % 4_000_000,
      className: pool[(rnd() * pool.length) | 0].cls,
      field: METHOD_WORDS[(rnd() * METHOD_WORDS.length) | 0] + (dir === 'in' ? 'Ref' : ''),
      shallow: 16 + ((rnd() * 200) | 0),
      retained: Math.round(rnd() * 3_000_000),
    })
  }
  return { refs }
}

export function makeGcRoot(seed: number, oid: number): GcRootPath {
  const rnd = mulberry32(seed + oid * 3)
  const pool = buildMethodPool(rnd, 20)
  const depth = 3 + ((rnd() * 7) | 0)
  const path = []
  for (let i = 0; i < depth; i++) {
    path.push({
      oid: i === depth - 1 ? oid : (oid * 7 + i * 331) % 4_000_000,
      className: pool[(rnd() * pool.length) | 0].cls,
      field: i === 0 ? '' : METHOD_WORDS[(rnd() * METHOD_WORDS.length) | 0],
      rootKind: i === 0 ? 'Thread Stack Local' : undefined,
    })
  }
  return { path }
}

// ---------------------------------------------------------------- Threads & Monitors

const THREAD_NAMES = [
  'main', 'http-nio-8080-exec', 'nioEventLoopGroup-2', 'HikariPool-1 connection adder',
  'scheduling-1', 'GC Thread', 'C2 CompilerThread', 'Reference Handler', 'Finalizer',
  'kafka-producer-network-thread', 'logback-appender', 'batch-worker',
]

/** Overflow virtual thread count displayed in the UI summary for aggregated virtual threads. */
const MOCK_VIRTUAL_OVERFLOW = 1_520_000

export function makeThreads(seed: number, n: number): ThreadList {
  const rnd = mulberry32(seed)
  const threads = []
  for (let i = 0; i < n; i++) {
    threads.push({
      threadId: i,
      name: THREAD_NAMES[i % THREAD_NAMES.length] + (i >= THREAD_NAMES.length ? '-' + i : ''),
      group: i % 5 === 0 ? 'system' : 'main',
      daemon: rnd() < 0.6,
      virtual: rnd() < 0.2,
      virtualBucket: false,
      preExisting: i < 3,
      osThreadId: 4000 + i,
      startTimeNanos: Math.round(rnd() * 1_000_000_000),
      state: (rnd() * 6) | 0,
      cpuTimeNanos: Math.round(rnd() ** 2 * 5_000_000_000),
      cpuSamples: Math.round(rnd() * 500),
      allocBytes: Math.round(rnd() ** 2 * 200_000_000),
      blockedCount: Math.round(rnd() * 40),
      blockedNanos: Math.round(rnd() ** 2 * 900_000_000),
      waitedCount: Math.round(rnd() * 10),
      lastSeenNanos: Math.round(rnd() * 6_000_000_000),
    })
  }
  // Final entry is the overflow bucket aggregating virtual threads past the registration limit
  threads.push({
    threadId: n,
    name: 'Virtual threads over limit (aggregated)',
    group: '',
    daemon: false,
    virtual: true,
    virtualBucket: true,
    preExisting: false,
    osThreadId: -1,
    startTimeNanos: 3_000_000_000,
    state: -1,
    cpuTimeNanos: 1_800_000_000,
    cpuSamples: 180,
    allocBytes: 0,
    blockedCount: 0,
    blockedNanos: 0,
    waitedCount: 0,
    lastSeenNanos: 5_900_000_000,
  })
  return {
    total: threads.length,
    threadCount: threads.length,
    durationNanos: 6_000_000_000,
    virtualOverflowCount: MOCK_VIRTUAL_OVERFLOW,
    virtualBucketThreadId: n,
    maxVirtualThreads: 100_000,
    threads,
  }
}

export function makeTimeline(seed: number, threads: ThreadList, durationNanos: number): ThreadTimeline {
  const rnd = mulberry32(seed + 99)
  // Exclude the overflow bucket from the timeline since it is not an individual thread
  const rows = threads.threads.filter((t) => !t.virtualBucket)
  return {
    durationNanos,
    source: 'stateChanges',
    total: rows.length,
    truncated: false,
    virtualOverflowCount: threads.virtualOverflowCount,
    virtualBucketThreadId: threads.virtualBucketThreadId,
    maxVirtualThreads: threads.maxVirtualThreads,
    threads: rows.map((t) => {
      const segments: [number, number][] = []
      let time = t.startTimeNanos
      let state = 0
      while (time < durationNanos) {
        segments.push([time, state])
        // State dwell times follow a heavy-tailed distribution: mostly brief with occasional long spans
        time += Math.max(2_000_000, Math.round((rnd() ** 3) * durationNanos * 0.12))
        state = (rnd() * 6) | 0
      }
      return { threadId: t.threadId, name: t.name, daemon: t.daemon, virtual: t.virtual, segments }
    }),
  }
}

export function makeMonitorEvents(seed: number, n: number, durationNanos: number, threads: ThreadList): MonitorEventList {
  const rnd = mulberry32(seed + 7)
  const pool = buildMethodPool(rnd, 30)
  const events = []
  const ts = threads.threads
  for (let i = 0; i < n; i++) {
    const a = ts[(rnd() * ts.length) | 0]
    const b = ts[(rnd() * ts.length) | 0]
    events.push({
      id: i,
      timeNanos: Math.round(rnd() * durationNanos),
      durationNanos: Math.round((rnd() ** 3) * 400_000_000) + 10_000,
      threadId: a.threadId,
      threadName: a.name,
      monitorClass: pool[(rnd() * pool.length) | 0].cls,
      monitorIdentity: (rnd() * 40) | 0,
      kind: rnd() < 0.65 ? ('blocked' as const) : ('waited' as const),
      ownerThreadId: b.threadId,
      ownerThreadName: b.name,
      stackTop: pool[(rnd() * pool.length) | 0].name,
    })
  }
  // Inject a deterministic three-thread deadlock cycle with overlapping wait intervals
  const ring = ts.slice(0, 3)
  if (ring.length === 3) {
    const since = Math.round(durationNanos * 0.6)
    ring.forEach((t, i) => {
      const owner = ring[(i + 1) % ring.length]
      events.push({
        id: n + i,
        timeNanos: since + i * 1_000_000,
        durationNanos: Math.round(durationNanos * 0.4),
        threadId: t.threadId,
        threadName: t.name,
        monitorClass: 'java.lang.Object',
        monitorIdentity: 900 + i,
        kind: 'blocked' as const,
        ownerThreadId: owner.threadId,
        ownerThreadName: owner.name,
        stackTop: 'io.vlinx.demo.OrderService.transfer',
      })
    })
  }
  events.sort((x, y) => x.timeNanos - y.timeNanos)
  return {
    events,
    total: events.length,
    recorded: { owner: true, monitorIdentity: true, duration: true },
  }
}

export function makeMonitorStats(list: MonitorEventList): MonitorStats {
  const agg = (keyOf: (e: MonitorEventList['events'][number]) => string) => {
    const m = new Map<
      string,
      { count: number; blockedCount: number; waitedCount: number; totalDurationNanos: number; maxDurationNanos: number }
    >()
    for (const e of list.events) {
      const k = keyOf(e)
      let v = m.get(k)
      if (!v) {
        v = { count: 0, blockedCount: 0, waitedCount: 0, totalDurationNanos: 0, maxDurationNanos: 0 }
        m.set(k, v)
      }
      v.count++
      if (e.kind === 'blocked') v.blockedCount++
      else v.waitedCount++
      v.totalDurationNanos += e.durationNanos
      v.maxDurationNanos = Math.max(v.maxDurationNanos, e.durationNanos)
    }
    return [...m.entries()]
      .map(([key, v]) => ({ key, ...v }))
      .sort((a, b) => b.totalDurationNanos - a.totalDurationNanos)
  }
  // The three mutually waiting events form a deadlock cycle here
  const ringEvents = list.events.filter((e) => e.stackTop === 'io.vlinx.demo.OrderService.transfer')
  const deadlocks = ringEvents.length === 3
    ? [
        {
          id: 0,
          detectedAtNanos: Math.min(...ringEvents.map((e) => e.timeNanos)),
          links: ringEvents.map((e) => ({
            threadId: e.threadId,
            threadName: e.threadName,
            waitsForThreadId: e.ownerThreadId,
            waitsForThreadName: e.ownerThreadName,
            monitor: `${e.monitorClass}#${e.monitorIdentity}`,
            monitorClass: e.monitorClass,
            monitorIdentity: e.monitorIdentity,
            sinceNanos: e.timeNanos,
            durationNanos: e.durationNanos,
            stackTop: e.stackTop,
          })),
        },
      ]
    : []
  return {
    totalEvents: list.events.length,
    blockedEvents: list.events.filter((e) => e.kind === 'blocked').length,
    waitedEvents: list.events.filter((e) => e.kind === 'waited').length,
    totalDurationNanos: list.events.reduce((n, e) => n + e.durationNanos, 0),
    recorded: list.recorded,
    deadlockDetectable: true,
    deadlocks,
    byMonitor: agg((e) => `${e.monitorClass}#${e.monitorIdentity}`),
    byClass: agg((e) => e.monitorClass),
    byThread: agg((e) => e.threadName),
  }
}

// ---------------------------------------------------------------- Lock Graph & Thread Dumps

/** Derive a lock history graph from synthetic monitor events matching backend semantics. */
export function makeLockGraph(list: MonitorEventList, from: number, to: number): LockGraph {
  type Agg = { count: number; total: number; max: number }
  const edges = new Map<string, Agg & { kind: 'blocked' | 'waited' | 'held'; threadId: number; threadName: string; monitor: string; monitorLabel: string }>()
  const threads = new Map<number, { threadId: number; name: string; blockedCount: number; blockedNanos: number; waitedCount: number; waitedNanos: number; heldCount: number; causedNanos: number }>()
  const monitors = new Map<string, { key: string; label: string; monitorClass: string; monitorIdentity: number; count: number; totalDurationNanos: number }>()

  const thread = (id: number, name: string) => {
    let t = threads.get(id)
    if (!t) {
      t = { threadId: id, name, blockedCount: 0, blockedNanos: 0, waitedCount: 0, waitedNanos: 0, heldCount: 0, causedNanos: 0 }
      threads.set(id, t)
    }
    return t
  }
  const addEdge = (kind: 'blocked' | 'waited' | 'held', threadId: number, threadName: string, monitor: string, dur: number) => {
    const key = `${kind}|${threadId}|${monitor}`
    let e = edges.get(key)
    if (!e) {
      e = { kind, threadId, threadName, monitor, monitorLabel: monitor, count: 0, total: 0, max: 0 }
      edges.set(key, e)
    }
    e.count++
    e.total += dur
    e.max = Math.max(e.max, dur)
  }

  let eventCount = 0
  for (const ev of list.events) {
    if (ev.timeNanos < from || ev.timeNanos >= to) continue
    eventCount++
    const key = `${ev.monitorClass}#${ev.monitorIdentity}`
    let m = monitors.get(key)
    if (!m) {
      m = { key, label: key, monitorClass: ev.monitorClass, monitorIdentity: ev.monitorIdentity, count: 0, totalDurationNanos: 0 }
      monitors.set(key, m)
    }
    m.count++
    m.totalDurationNanos += ev.durationNanos

    const t = thread(ev.threadId, ev.threadName)
    if (ev.kind === 'blocked') {
      t.blockedCount++
      t.blockedNanos += ev.durationNanos
    } else {
      t.waitedCount++
      t.waitedNanos += ev.durationNanos
    }
    addEdge(ev.kind, ev.threadId, ev.threadName, key, ev.durationNanos)

    if (ev.kind === 'blocked' && ev.ownerThreadId >= 0) {
      const owner = thread(ev.ownerThreadId, ev.ownerThreadName)
      owner.heldCount++
      owner.causedNanos += ev.durationNanos
      addEdge('held', ev.ownerThreadId, ev.ownerThreadName, key, ev.durationNanos)
    }
  }

  const all = [...edges.values()].sort((a, b) => b.total - a.total)
  const limit = 300
  const kept = all.slice(0, limit)
  const keptThreads = new Set(kept.map((e) => e.threadId))
  const keptMonitors = new Set(kept.map((e) => e.monitor))
  return {
    fromNanos: from,
    toNanos: to,
    wholeRange: from === 0 && to >= 6_000_000_000,
    eventCount,
    firstEventNanos: from,
    lastEventEndNanos: to,
    recorded: list.recorded,
    edgeCounts: {
      blocked: all.filter((e) => e.kind === 'blocked').length,
      waited: all.filter((e) => e.kind === 'waited').length,
      held: all.filter((e) => e.kind === 'held').length,
    },
    totalEdges: all.length,
    truncated: all.length > limit,
    threads: [...threads.values()].filter((t) => keptThreads.has(t.threadId)),
    monitors: [...monitors.values()].filter((m) => keptMonitors.has(m.key)),
    edges: kept.map((e) => ({
      kind: e.kind,
      threadId: e.threadId,
      threadName: e.threadName,
      monitor: e.monitor,
      monitorLabel: e.monitorLabel,
      count: e.count,
      totalDurationNanos: e.total,
      maxDurationNanos: e.max,
    })),
  }
}

/**
 * Two synthetic Thread Dumps.
 *
 * Modeled after real JVMs: most threads park at a shared pool wait stack while a few run
 * distinct stacks; the second dump drops some threads, adds new ones, and moves others.
 * Virtual threads are excluded, matching real JVMTI dump behavior.
 */
export function makeThreadDumps(seed: number, threads: ThreadList, durationNanos: number) {
  const rnd = mulberry32(seed + 31)
  const pool = buildMethodPool(rnd, 12)
  const real = threads.threads.filter((t) => !t.virtualBucket)
  const stacks = [0, 1, 2, 3, 4].map((i) => ({
    stackId: i,
    stackTop: pool[i % pool.length].name,
    frames: [pool[i % pool.length].name, pool[(i + 3) % pool.length].name, 'java.lang.Thread.run'],
  }))

  // First dump: 60% of threads share stack 0, with the rest distributed across other stacks
  const assign = (offset: number) =>
    real.map((t, i) => ({
      thread: t,
      stackId: i < real.length * 0.6 ? 0 : stacks[(i + offset) % stacks.length].stackId,
    }))

  const build = (index: number, timeNanos: number, label: string, offset: number, drop: number, add: number) => {
    const rows = assign(offset).slice(drop)
    for (let i = 0; i < add; i++) {
      rows.push({ thread: { ...real[0], threadId: 900 + i, name: `late-worker-${i}` }, stackId: 2 })
    }
    const byStack = new Map<number, typeof rows>()
    for (const r of rows) {
      const list = byStack.get(r.stackId) ?? []
      list.push(r)
      byStack.set(r.stackId, list)
    }
    const groups = [...byStack.entries()]
      .map(([stackId, members]) => {
        const stack = stacks.find((s) => s.stackId === stackId)!
        return {
          stackId,
          count: members.length,
          stackTop: stack.stackTop,
          frames: stack.frames,
          threadsTruncated: false,
          threads: members.map((m) => ({
            threadId: m.thread.threadId,
            name: m.thread.name,
            state: m.thread.state < 0 ? 1 : m.thread.state,
            daemon: m.thread.daemon,
            virtual: false,
            ...(stackId === 1
              ? {
                  waitMonitor: 'java.lang.Object#901',
                  waitMonitorIdentity: 901,
                  waitOwnerThreadId: real[0].threadId,
                  waitOwnerThreadName: real[0].name,
                }
              : {}),
            ...(m.thread.threadId === real[0].threadId
              ? { held: [{ monitor: 'java.lang.Object#901', monitorIdentity: 901 }] }
              : {}),
          })),
        }
      })
      .sort((a, b) => b.count - a.count)
    return {
      index,
      timeNanos,
      label,
      threadCount: rows.length,
      groupCount: groups.length,
      hasLocks: true,
      liveVirtualThreads: 1200 + index * 80,
      groups,
    }
  }

  return [
    build(0, Math.round(durationNanos * 0.3), 'Heap usage threshold exceeded', 0, 0, 0),
    build(1, Math.round(durationNanos * 0.8), 'Heap usage threshold exceeded', 1, 3, 4),
  ]
}

// ---------------------------------------------------------------- Telemetries

export function makeTelemetry(seed: number, ids: number[], durationNanos: number, pointCount: number): Telemetry {
  const rnd = mulberry32(seed + 5)
  const channels = ids.map((id) => {
    const def = TELEMETRY_CHANNELS.find((c) => c.id === id) ?? { id, name: 'Channel ' + id, unit: 'count' as const }
    let v =
      def.unit === 'bytes' ? 200_000_000 : def.unit === 'percent' ? 30 : def.unit === 'nanos' ? 2_000_000 : 120
    const points: [number, number][] = []
    for (let i = 0; i < pointCount; i++) {
      const t = Math.round((i / (pointCount - 1)) * durationNanos)
      // Sawtooth heap curve: steady allocation growth punctuated by GC drops
      if (def.unit === 'bytes') {
        v += rnd() * 12_000_000
        if (rnd() < 0.03) v *= 0.45
      } else if (def.unit === 'percent') {
        v = Math.min(100, Math.max(0, v + (rnd() - 0.5) * 18))
      } else {
        v = Math.max(0, v + (rnd() - 0.48) * (def.unit === 'nanos' ? 800_000 : 6))
      }
      points.push([t, Math.round(v)])
    }
    return { id: def.id, name: def.name, unit: def.unit, points }
  })
  return { channels }
}

// ---------------------------------------------------------------- Sessions

export function makeSessionDetail(id: string, path: string, full: boolean): SessionDetail {
  return {
    id,
    kind: 'snapshot',
    path,
    createdAt: Date.now() - 3600_000,
    durationNanos: 6_000_000_000,
    meta: {
      'jvm.version': '21.0.10+7-LTS',
      'jvm.vendor': 'Eclipse Adoptium',
      'jvm.args': '-Xmx4g -XX:+UseZGC -Dspring.profiles.active=prod',
      'process.pid': '48213',
      'process.name': 'com.demo.Application',
      'agent.version': '1.0.0',
      'os.name': 'Mac OS X',
      'os.arch': 'aarch64',
      'cpu.count': '10',
      'sampling.intervalNanos': '10000000',
      'alloc.samplingBytes': '524288',
    },
    available: {
      cpu: true,
      alloc: full,
      heap: full,
      threads: true,
      monitors: full,
      telemetry: true,
      probes: full,
      exceptions: full,
      gc: full,
      threadDumps: full,
      instrument: full,
      trace: full,
      bookmarks: full,
    },
    counts: full
      ? {
          cpuSamples: 284_310,
          allocSamples: 176_042,
          heapObjects: 2_734_110,
          threads: 40,
          monitorEvents: 800,
          probeEvents: 3_502,
          bookmarks: 4,
        }
      : { cpuSamples: 41_220, threads: 12 },
  }
}

/**
 * Four sampling quality states exercised by the UI:
 *
 * - low: stub-heavy workload with low coverage that triggers actionable advice
 * - healthy: normal signal-based sampling with no warning
 * - jvmti: JVMTI fallback sampler with potential safepoint bias
 * - none: legacy snapshot without sampling quality counters
 */
export type SamplingVariant = 'low' | 'healthy' | 'jvmti' | 'none'

export function makeSampling(variant: SamplingVariant): SamplingQuality {
  const base = { recorded: true, lowThreshold: 0.8 }
  switch (variant) {
    case 'low':
      // 41,230 signals received; after filtering unidentified/unattached threads, 6,218 of 19,798 succeeded
      return {
        ...base,
        sampler: 'signal',
        safepointBias: 'none',
        coverage: 0.3141,
        coverageRaw: 0.1508,
        counters: {
          signalsReceived: 41230,
          samplesRecorded: 6218,
          samplesDroppedBuffer: 0,
          noThreadIdentity: 1204,
          traceFailed: 34068,
          backtraceGuarded: 3,
        },
        traceFailedByCode: [
          { code: -3, count: 20228, text: 'Thread not in Java code; unknown state' },
          { code: -5, count: 12980, text: 'Thread in Java code; unknown state' },
          { code: -6, count: 830, text: 'Thread in Java code; stack not walkable' },
          { code: -2, count: 24, text: 'Thread in GC' },
          { code: -1, count: 6, text: 'No agent subscribed to ClassLoad events' },
        ],
        backtraceGuardedByReason: [
          { reason: 'Stack bounds exceeded', count: 2 },
          { reason: 'Unaligned frame pointer', count: 1 },
        ],
      }
    case 'healthy':
      return {
        ...base,
        sampler: 'signal',
        safepointBias: 'none',
        coverage: 0.9841,
        coverageRaw: 0.4734,
        counters: {
          signalsReceived: 40120,
          samplesRecorded: 18994,
          samplesDroppedBuffer: 0,
          noThreadIdentity: 1180,
          traceFailed: 19924,
          backtraceGuarded: 0,
        },
        traceFailedByCode: [
          { code: -3, count: 19640, text: 'Thread not in Java code; unknown state' },
          { code: -5, count: 280, text: 'Thread in Java code; unknown state' },
          { code: -1, count: 4, text: 'No agent subscribed to ClassLoad events' },
        ],
        backtraceGuardedByReason: [],
      }
    case 'jvmti':
      return {
        ...base,
        sampler: 'jvmti',
        safepointBias: 'possible',
        coverage: 0.988,
        coverageRaw: 0.988,
        counters: { signalsReceived: 6000, samplesRecorded: 5928, traceFailed: 72 },
        traceFailedByCode: [],
        backtraceGuardedByReason: [],
      }
    default:
      // Legacy snapshot: none of these counters were recorded; return only recorded=false and threshold.
      return {
        recorded: false,
        lowThreshold: 0.8,
        counters: {},
        traceFailedByCode: [],
        backtraceGuardedByReason: [],
      }
  }
}

// ---------------- Probes ----------------

// Left: normalized template; right: concrete example captured at runtime.
/** Endpoint split associated with each SQL query (query #3 is shared across endpoints). */
const MOCK_SPLITS = ['GET /reports/top', 'GET /orders/{}', 'POST /orders/{}', 'GET /orders/{}', '']

const MOCK_SQL: [string, string][] = [
  [
    'select u.city, count(*), sum(o.amount) from users u join orders o on o.user_id = u.id group by u.city',
    'select u.city, count(*), sum(o.amount) from users u join orders o on o.user_id = u.id group by u.city',
  ],
  ['select name from users where id = ?', "select name from users where id = 4271"],
  ['update orders set amount = amount + ? where id = ?', 'update orders set amount = amount + 1 where id = 883'],
  [
    'insert into audit_log(actor, action, at) values(?, ?, ?)',
    "insert into audit_log(actor, action, at) values('u_1042', 'checkout', '2026-08-26 10:11:12')",
  ],
  ['select * from missing_table', 'select * from missing_table'],
]

export function makeProbeEvents(seed: number, count: number, durationNanos: number, threads: ThreadList): ProbeEventList {
  const rnd = mulberry32(seed + 91)
  const names = threads.threads.map((t) => t.name)
  const events: ProbeEvent[] = []
  for (let i = 0; i < count; i++) {
    const which = Math.floor(rnd() * MOCK_SQL.length)
    const threw = which === MOCK_SQL.length - 1
    const threadId = Math.floor(rnd() * Math.max(1, names.length))
    // First query performs a full scan + aggregation and is intentionally an order of magnitude slower
    const base = which === 0 ? 900_000 : 40_000
    events.push({
      id: i,
      timeNanos: Math.floor(rnd() * durationNanos),
      durationNanos: Math.floor(base * (0.4 + rnd() * 2.4)),
      probeId: 0,
      probeName: 'JDBC',
      eventType: which === 2 || which === 3 ? 1 : 0,
      eventTypeName: which === 2 || which === 3 ? 'Update' : 'Query',
      threadId,
      threadName: names[threadId] ?? `#${threadId}`,
      payload: MOCK_SQL[which][0],
      sampleText: MOCK_SQL[which][1],
      threw,
      hasStack: true,
      stackTop: 'org.h2.jdbc.JdbcStatement.execute',
      split: MOCK_SPLITS[which],
    })
  }
  events.sort((a, b) => a.timeNanos - b.timeNanos)
  events.forEach((e, i) => (e.id = i))
  return { total: events.length, events }
}

export function makeProbeList(events: ProbeEventList): ProbeList {
  const total = events.events.reduce((sum, e) => sum + e.durationNanos, 0)
  return {
    total: events.total,
    stackDepth: 32,
    probes: [
      {
        id: 0,
        name: 'jdbc',
        displayName: 'JDBC',
        eventCount: events.total,
        totalNanos: total,
        threwCount: events.events.filter((e) => e.threw).length,
        throttledCount: 0,
        custom: false,
        resolveNanos: 0,
        resolveCalls: 0,
        resolveFailures: 0,
      },
    ],
  }
}

export function makeProbeHotspots(events: ProbeEventList, sort: string): ProbeHotspots {
  const map = new Map<string, ProbeGroup>()
  for (const e of events.events) {
    let g = map.get(e.payload)
    if (!g) {
      g = {
        payload: e.payload,
        probeId: e.probeId,
        probeName: e.probeName,
        count: 0,
        totalNanos: 0,
        avgNanos: 0,
        minNanos: e.durationNanos,
        maxNanos: 0,
        threwCount: 0,
        sampleEventId: e.id,
        sampleText: e.sampleText ?? '',
      }
      map.set(e.payload, g)
    }
    g.count++
    g.totalNanos += e.durationNanos
    g.minNanos = Math.min(g.minNanos, e.durationNanos)
    if (e.durationNanos > g.maxNanos) {
      g.maxNanos = e.durationNanos
      g.sampleEventId = e.id
    }
    if (e.threw) g.threwCount++
  }
  const groups = [...map.values()]
  groups.forEach((g) => (g.avgNanos = Math.round(g.totalNanos / g.count)))
  const key =
    sort === 'count' ? (g: ProbeGroup) => g.count
    : sort === 'avg' ? (g: ProbeGroup) => g.avgNanos
    : sort === 'max' ? (g: ProbeGroup) => g.maxNanos
    : (g: ProbeGroup) => g.totalNanos
  groups.sort((a, b) => key(b) - key(a))
  return {
    groupCount: groups.length,
    totalNanos: groups.reduce((sum, g) => sum + g.totalNanos, 0),
    split: '',
    hasSplits: true,
    groups,
  }
}

export function makeProbeEventDetail(events: ProbeEventList, eventId: number): ProbeEventDetail | null {
  const e = events.events[eventId]
  if (!e) return null
  const { stackTop: _stackTop, ...rest } = e
  return {
    ...rest,
    stack: [
      { className: 'org.h2.jdbc.JdbcStatement', methodName: 'execute', signature: '(Ljava/lang/String;)Z', sourceFile: 'JdbcStatement.java' },
      { className: 'com.demo.OrderRepository', methodName: 'findByCity', signature: '(Ljava/lang/String;)Ljava/util/List;', sourceFile: 'OrderRepository.java' },
      { className: 'com.demo.OrderService', methodName: 'summary', signature: '()V', sourceFile: 'OrderService.java' },
    ],
  }
}

export function makeProbeSplits(
  events: ProbeEventList,
  sort: string,
  withChildren = false,
): ProbeSplits {
  const map = new Map<string, ProbeSplit>()
  // Group nested calls by payload under each endpoint split (second tree level)
  const childMap = new Map<string, Map<string, ProbeSplitChild>>()
  const outsideChildren = new Map<string, ProbeSplitChild>()
  let outsideCount = 0
  let outsideNanos = 0

  const bump = (into: Map<string, ProbeSplitChild>, e: ProbeEvent) => {
    let child = into.get(e.payload)
    if (!child) {
      child = {
        name: e.payload,
        probeId: e.probeId,
        probeName: e.probeName,
        count: 0,
        totalNanos: 0,
        avgNanos: 0,
        maxNanos: 0,
        threwCount: 0,
      }
      into.set(e.payload, child)
    }
    child.count++
    child.totalNanos += e.durationNanos
    child.maxNanos = Math.max(child.maxNanos, e.durationNanos)
    if (e.threw) child.threwCount++
  }

  for (const e of events.events) {
    const name = e.split ?? ''
    if (!name) {
      outsideCount++
      outsideNanos += e.durationNanos
      bump(outsideChildren, e)
      continue
    }
    let x = map.get(name)
    if (!x) {
      x = {
        name,
        probeId: 1,
        probeName: 'HTTP Server',
        count: 0,
        totalNanos: 0,
        avgNanos: 0,
        maxNanos: 0,
        threwCount: 0,
        nestedCount: 0,
        nestedNanos: 0,
      }
      map.set(name, x)
      childMap.set(name, new Map())
    }
    // Add ~30% overhead above nested SQL time to represent serialization, rendering, and locking
    const requestNanos = Math.round(e.durationNanos * 1.3)
    x.count++
    x.totalNanos += requestNanos
    x.maxNanos = Math.max(x.maxNanos, requestNanos)
    x.nestedCount++
    x.nestedNanos += e.durationNanos
    bump(childMap.get(name)!, e)
  }
  const splits = [...map.values()]
  splits.forEach((x) => (x.avgNanos = Math.round(x.totalNanos / x.count)))

  const freeze = (into: Map<string, ProbeSplitChild>): ProbeSplitChild[] => {
    const list = [...into.values()]
    list.forEach((c) => (c.avgNanos = Math.round(c.totalNanos / c.count)))
    list.sort((a, b) => b.totalNanos - a.totalNanos)
    return list
  }
  if (withChildren) {
    for (const x of splits) {
      x.children = freeze(childMap.get(x.name)!)
      x.childrenTruncated = false
    }
  }
  const key =
    sort === 'count' ? (x: ProbeSplit) => x.count
    : sort === 'avg' ? (x: ProbeSplit) => x.avgNanos
    : sort === 'max' ? (x: ProbeSplit) => x.maxNanos
    : (x: ProbeSplit) => x.totalNanos
  splits.sort((a, b) => key(b) - key(a))
  return {
    splitCount: splits.length,
    hasSplits: true,
    outside: {
      count: outsideCount,
      totalNanos: outsideNanos,
      ...(withChildren
        ? {
            name: '(Outside endpoints)',
            children: freeze(outsideChildren),
            childrenTruncated: false,
          }
        : {}),
    },
    splits,
  }
}

/**
 * Backtrace tree for a single probe payload.
 *
 * Splits the payload across two callers so aggregation by call path is visibly distinct
 * from inspecting a single event stack.
 */
export function makeProbeBacktrace(events: ProbeEventList, payload: string): ProbeBacktrace {
  const matched = events.events.filter((e) => e.payload === payload)
  const totalNanos = matched.reduce((n, e) => n + e.durationNanos, 0)
  const callers = [
    { cls: 'com.demo.OrderController', method: 'list', share: 0.62 },
    { cls: 'com.demo.ExportJob', method: 'run', share: 0.38 },
  ]
  const nodes: TreeNode[] = [
    {
      id: 0,
      parent: -1,
      name: 'org.postgresql.jdbc.PgStatement.execute',
      cls: 'org.postgresql.jdbc.PgStatement',
      sig: '()Z',
      total: totalNanos,
      self: 0,
      count: matched.length,
    },
    {
      id: 1,
      parent: 0,
      name: 'com.demo.OrderRepository.findById',
      cls: 'com.demo.OrderRepository',
      sig: '(J)V',
      total: totalNanos,
      self: 0,
      count: matched.length,
    },
  ]
  callers.forEach((c, i) => {
    nodes.push({
      id: 2 + i,
      parent: 1,
      name: `${c.cls}.${c.method}`,
      cls: c.cls,
      sig: '()V',
      total: Math.round(totalNanos * c.share),
      self: Math.round(totalNanos * c.share),
      count: Math.max(1, Math.round(matched.length * c.share)),
    })
  })
  return {
    payload,
    eventCount: matched.length,
    noStackCount: 0,
    totalNanos,
    stackDepth: 32,
    totalWeight: totalNanos,
    nodes: matched.length > 0 ? nodes : [],
  }
}

/** Synthetic Control Objects: most closed cleanly, leaving three unclosed as leaks. */
export function makeProbeControls(seed: number, durationNanos: number): ProbeControlObjects {
  const rnd = mulberry32(seed + 77)
  const objects: ProbeControlObject[] = []
  const stack = [
    { className: 'com.zaxxer.hikari.HikariDataSource', methodName: 'getConnection', signature: '()Ljava/sql/Connection;', sourceFile: 'HikariDataSource.java' },
    { className: 'com.demo.OrderRepository', methodName: 'load', signature: '(J)Lcom/demo/Order;', sourceFile: 'OrderRepository.java' },
    { className: 'com.demo.OrderService', methodName: 'summary', signature: '()V', sourceFile: 'OrderService.java' },
  ]
  for (let i = 0; i < 24; i++) {
    const leaked = i >= 21
    const openNanos = Math.floor(rnd() * durationNanos * 0.6)
    const closeNanos = leaked ? -1 : openNanos + Math.floor(rnd() * durationNanos * 0.2)
    objects.push({
      id: i + 1,
      probeId: 0,
      probeName: 'JDBC',
      name: 'jdbc:postgresql://db.internal:5432/shop',
      openNanos,
      closeNanos,
      aliveNanos: (leaked ? durationNanos : closeNanos) - openNanos,
      leaked,
      threadId: 1,
      threadName: 'http-nio-8080-exec-3',
      openStackTop: 'com.zaxxer.hikari.HikariDataSource.getConnection',
      openStack: stack,
    })
  }
  objects.sort((a, b) => b.aliveNanos - a.aliveNanos)
  return {
    total: objects.length,
    leakedCount: objects.filter((o) => o.leaked).length,
    matched: objects.length,
    objects,
  }
}

export function makeProbeTelemetry(seed: number, buckets: number, durationNanos: number): ProbeTelemetry {
  const rnd = mulberry32(seed + 88)
  const eventsPerSecond: number[] = []
  const avgNanos: number[] = []
  for (let i = 0; i < buckets; i++) {
    // Inject a mid-window spike to demonstrate time-series visibility over aggregated averages
    const spike = i > buckets * 0.55 && i < buckets * 0.65 ? 6 : 1
    eventsPerSecond.push(Math.round((900 + rnd() * 300) * spike))
    avgNanos.push(Math.round((40_000 + rnd() * 20_000) * spike))
  }
  return { bucketNanos: Math.floor(durationNanos / buckets), buckets, eventsPerSecond, avgNanos }
}


/**
 * Sample bookmarks spaced across the recording window so vertical markers and labels
 * are clearly visible on telemetry charts.
 */
export function makeBookmarks(durationNanos: number): BookmarkList {
  const marks: Bookmark[] = [
    { name: 'Warmup complete', color: '#4caf6d', dashed: false, timeNanos: durationNanos * 0.18 },
    { name: 'Batch import started', color: '#e0a33f', dashed: false, timeNanos: durationNanos * 0.36 },
    { name: 'Trigger: heap usage above threshold', color: '#e05c5c', dashed: true, timeNanos: durationNanos * 0.62 },
    { name: 'Batch import finished', color: '#59a5e0', dashed: false, timeNanos: durationNanos * 0.81 },
  ].map((m) => ({ ...m, timeNanos: Math.round(m.timeNanos) }))
  return { count: marks.length, bookmarks: marks }
}
