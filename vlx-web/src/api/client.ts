import type { ProbeDetailsStatus, ProbeDetailsKind, ProbeDetailsPage, ProbeDetailsEvent, ProbeDetailsAnalysis } from './probeDetails'
import { validateDetailsStatus, validateDetailsPage, validateDetailsEvent, validateDetailsAnalysis } from './probeDetails'
import type {
  CallTracerStatus, CallTracerPage, CallTracerDetail, CallTracerConfig,
  // Inspections and Heap Walker types
  Backtrace,
  BookmarkList,
  CallGraphData,
  CallTree,
  ClassHistogram,
  ClassLoaderList,
  CompareHotspots,
  CompareObjects,
  CompareProbeHotspots,
  CompareProbeTree,
  CompareTelemetry,
  CompareTelemetryMeasure,
  CompareTree,
  DominatorPage,
  ExceptionDetail,
  ExceptionList,
  FlameData,
  GcActivity,
  GcRootPath,
  HeapObject,
  HotspotList,
  InspectionList,
  InspectionReport,
  InstrumentTuning,
  LeakReport,
  LiveSaveResult,
  LiveState,
  LockGraph,
  MBeanDetail,
  MBeanList,
  MBeanNotifications,
  MBeanResult,
  MonitorEventList,
  MonitorStats,
  OutlierReport,
  ProbeBacktrace,
  ProbeControlObjects,
  ProbeEventDetail,
  ProbeEventList,
  ProbeEventQuery,
  ProbeHotspots,
  ProbeList,
  ProbeSplits,
  ProbeTelemetry,
  RefList,
  SamplingQuality,
  SessionDetail,
  SessionSummary,
  Telemetry,
  ThreadDumpDetail,
  ThreadDumpDiff,
  ThreadDumpList,
  ThreadList,
  ThreadTimeline,
  WalkerChain,
  WalkerClassList,
  WalkerDirection,
  WalkerObjectList,
  WalkerRefList,
  WalkerRootPaths,
  TraceList,
  TraceDetail,
  TraceLocations,
  TraceSpanCalls,
} from './types'
import { WIRE_CONTENT_TYPE, decodeCallTree, decodeFlame } from './wire'
import { validateTracerStatus, validateTracerPage, validateTracerDetail } from './callTracer'
import { validateComplexityStatus, validateComplexitySamples, validateComplexityAnalysis } from './complexity'
import type { ComplexityStatus, ComplexityConfig, ComplexitySamplePage, ComplexityAnalysis, ComplexityCommandResult } from './complexity'

/** Normalize backend {"error":"..."} responses into a single ApiError type for pages. */
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message)
  }
}

type Query = Record<string, string | number | boolean | undefined | null>

function withQuery(path: string, query?: Query): string {
  if (!query) return path
  const sp = new URLSearchParams()
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue
    sp.set(k, String(v))
  }
  const s = sp.toString()
  return s ? `${path}?${s}` : path
}

async function failed(res: Response): Promise<ApiError> {
  let msg = res.status >= 500 ? `Analysis service is temporarily unavailable (HTTP ${res.status})` : `HTTP ${res.status}`
  try {
    const body = await res.json()
    if (body && typeof body.error === 'string') msg = body.error
  } catch {
    // Keep the status-code message when the response body is not JSON
  }
  return new ApiError(res.status, msg)
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(path, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) },
  })
  if (!res.ok) {
    throw await failed(res)
  }
  if (res.status === 204) return undefined as T
  return (await res.json()) as T
}

// ---- Binary wire transport for Call Trees and Flame Graphs ----
//
// These two payloads are the largest in the UI. JSON repeats full method names, signatures,
// and class names on every node, whereas the binary wire format deduplicates strings into a
// table and uses varint encoding to cut transfer size and parse time. See docs/wire-format.md.
//
// Enabled by default. To fall back to JSON, call setWireTransport(false) in the console or
// toggle it on the Rendering Benchmark page; the choice is persisted in localStorage.

const WIRE_PREF_KEY = 'vlx.transport.wire'

function loadWirePreference(): boolean {
  try {
    return localStorage.getItem(WIRE_PREF_KEY) !== 'off'
  } catch {
    // Fall back to default when localStorage is unavailable (e.g., private browsing)
    return true
  }
}

let wireEnabled = loadWirePreference()

/** Returns whether binary wire transport is currently enabled. */
export function isWireTransport(): boolean {
  return wireEnabled
}

/** Toggle binary wire transport for Call Trees and Flame Graphs; other endpoints always use JSON. */
export function setWireTransport(on: boolean): void {
  wireEnabled = on
  try {
    localStorage.setItem(WIRE_PREF_KEY, on ? 'on' : 'off')
  } catch {
    // Ignore storage failures; the preference still applies for the current session
  }
}

/**
 * Fetch a payload that supports binary wire transport.
 *
 * Silently falls back to JSON in three cases: wire transport is disabled, the server
 * responds with JSON (older server or mock layer), or decoding fails (which also disables
 * wire transport for subsequent requests).
 */
async function requestWire<T>(
  path: string,
  query: Query | undefined,
  decode: (buffer: ArrayBuffer) => T,
): Promise<T> {
  if (!wireEnabled) return request<T>(withQuery(path, query))
  const res = await fetch(withQuery(path, { ...query, format: 'binary' }), {
    headers: { Accept: `${WIRE_CONTENT_TYPE}, application/json` },
  })
  if (!res.ok) throw await failed(res)
  if (!(res.headers.get('content-type') ?? '').startsWith(WIRE_CONTENT_TYPE)) {
    return (await res.json()) as T
  }
  const buffer = await res.arrayBuffer()
  try {
    return decode(buffer)
  } catch (e) {
    console.warn('[wire] Binary decode failed; falling back to JSON for this and future requests:', e)
    setWireTransport(false)
    return request<T>(withQuery(path, query))
  }
}

/**
 * Fetch raw response bytes without decoding on the main thread.
 *
 * Used by Call Tree and Flame Graph endpoints so the ArrayBuffer can be transferred directly
 * to a Web Worker for decoding and indexing. `wire` indicates whether the payload is VLXW
 * binary or JSON text. Error responses still throw ApiError.
 */
export interface RawPayload {
  buffer: ArrayBuffer
  /** true when payload bytes are VLXW binary; false when payload bytes are JSON text */
  wire: boolean
}

async function requestRaw(path: string, query?: Query): Promise<RawPayload> {
  if (!wireEnabled) {
    const res = await fetch(withQuery(path, query), { headers: { Accept: 'application/json' } })
    if (!res.ok) throw await failed(res)
    return { buffer: await res.arrayBuffer(), wire: false }
  }
  const res = await fetch(withQuery(path, { ...query, format: 'binary' }), {
    headers: { Accept: `${WIRE_CONTENT_TYPE}, application/json` },
  })
  if (!res.ok) throw await failed(res)
  const wire = (res.headers.get('content-type') ?? '').startsWith(WIRE_CONTENT_TYPE)
  return { buffer: await res.arrayBuffer(), wire }
}

/** Shared filter options for Call Tree, Hot Spots, and Flame Graph endpoints */
export interface ProfileQuery {
  threadState?: string
  thread?: number | string
  aggregation?: string
  measure?: string
  /** Hot Spots sort column: self (default) / total / count / name */
  sort?: string
  /** Hot Spots sort direction: desc (default) / asc */
  order?: string
  // Additional CPU view filters; see docs/http-api.md sections 2.2 and 2.3
  /** Method-level filter rules serialized as e.g. profiled:com.example;compact:org.spring */
  filters?: string
  /** View-level filter text; affects row visibility without altering aggregated metrics */
  view?: string
  /** View-level filter match mode: contains / starts / ends / equals */
  viewMode?: string
}

/** Filter and sort parameters for the Threads list */
export interface ThreadQuery {
  /** all / platform / virtual */
  kind?: string
  /** Filter by thread name; empty disables filtering */
  q?: string
  /** cpu / name / start / alloc / blocked */
  sort?: string
  order?: 'asc' | 'desc'
  limit?: number
  offset?: number
}

/** Filter parameters for Monitor events */
export interface MonitorQuery {
  /** all / blocked / waited */
  kind?: string
  thread?: number
  /** time / duration */
  sort?: string
  limit?: number
  offset?: number
}

/** Filter options for CPU / Allocation comparison views */
export interface CompareProfileQuery extends ProfileQuery {
  /** cpu (default) or alloc */
  kind?: string
  limit?: number
  /** Diff tree pruning threshold: branches below this total weight on both sides are omitted */
  minWeight?: number
}

/** Sort options for Class Histogram comparison */
export interface CompareObjectsQuery {
  /** shallow (default) / instances / retained / name */
  sort?: string
  limit?: number
}

const S = (id: string) => `/api/sessions/${encodeURIComponent(id)}`

export const api = {
  async probeDetailsStatus(id: string) { return validateDetailsStatus(await request<ProbeDetailsStatus>(`${S(id)}/probes/details/status`)) },
  async probeDetailsEvents(id: string, kind: ProbeDetailsKind, query: Query) { return validateDetailsPage(await request<ProbeDetailsPage>(withQuery(`${S(id)}/probes/details/${kind}`, query))) },
  async probeDetailsEvent(id: string, kind: ProbeDetailsKind, sequence: string, generation: string) { return validateDetailsEvent(await request<ProbeDetailsEvent>(withQuery(`${S(id)}/probes/details/${kind}/${encodeURIComponent(sequence)}`, { generation }))) },
  async probeDetailsAnalysis(id: string, kind: ProbeDetailsKind, query: Query) { return validateDetailsAnalysis(await request<ProbeDetailsAnalysis>(withQuery(`${S(id)}/probes/details/${kind}/analysis`, query))) },
  probeDetailsCommand(id: string, kind: ProbeDetailsKind, action: 'start' | 'stop' | 'clear' | 'config', config?: { maxEvents: number; classPrefix: string }) { return request<{ ok: boolean; reply: string }>(`${S(id)}/probes/details/${kind}/${action}`, { method: 'POST', ...(config ? { body: JSON.stringify(config) } : {}) }) },
  async complexityStatus(id: string) {
    return validateComplexityStatus(await request<ComplexityStatus>(`${S(id)}/complexity/status`))
  },
  complexityConfig(id: string, configId: string) {
    return request<ComplexityConfig>(`${S(id)}/complexity/configs/${encodeURIComponent(configId)}`)
  },
  async complexitySamples(id: string, query: Query) {
    return validateComplexitySamples(await request<ComplexitySamplePage>(withQuery(`${S(id)}/complexity/samples`, query)))
  },
  async complexityAnalysis(id: string, query: Query) {
    return validateComplexityAnalysis(await request<ComplexityAnalysis>(withQuery(`${S(id)}/complexity/analysis`, query)))
  },
  complexityCommand(id: string, command: 'start' | 'stop' | 'clear') {
    return request<ComplexityCommandResult>(`${S(id)}/complexity/${command}`, { method: 'POST' })
  },
  complexitySaveConfig(id: string, configId: string | null, body: { className: string; methodName: string; descriptor: string; scaleExpression: string; expectedVersion: string }) {
    return request<ComplexityCommandResult>(`${S(id)}/complexity/configs${configId ? `/${encodeURIComponent(configId)}` : ''}`, { method: 'POST', body: JSON.stringify(body) })
  },
  complexityDeleteConfig(id: string, configId: string, expectedVersion: string) {
    return request<ComplexityCommandResult>(`${S(id)}/complexity/configs/${encodeURIComponent(configId)}`, { method: 'DELETE', body: JSON.stringify({ expectedVersion }) })
  },
  complexityCapacity(id: string, capacity: string) {
    return request<ComplexityCommandResult>(`${S(id)}/complexity/capacity`, { method: 'POST', body: JSON.stringify({ capacity }) })
  },
  async callTracerStatus(id: string) {
    return validateTracerStatus(await request<CallTracerStatus>(`${S(id)}/cpu/call-tracer/status`))
  },
  async callTracerEvents(id: string, query: Query) {
    return validateTracerPage(await request<CallTracerPage>(withQuery(`${S(id)}/cpu/call-tracer/events`, query)))
  },
  async callTracerEvent(id: string, sequence: string, generation: string) {
    return validateTracerDetail(await request<CallTracerDetail>(withQuery(`${S(id)}/cpu/call-tracer/events/${encodeURIComponent(sequence)}`, { generation })))
  },
  callTracerCommand(id: string, command: 'start' | 'stop' | 'clear') {
    return request<{ ok: boolean; reply: string }>(`${S(id)}/cpu/call-tracer/${command}`, { method: 'POST' })
  },
  callTracerConfig(id: string, config: CallTracerConfig) {
    return request<{ ok: boolean; reply: string }>(`${S(id)}/cpu/call-tracer/config`, { method: 'POST', body: JSON.stringify(config) })
  },
  async listSessions(): Promise<SessionSummary[]> {
    // Accept either a bare array or a {sessions:[...]} wrapper from the backend
    const r = await request<SessionSummary[] | { sessions: SessionSummary[] }>('/api/sessions')
    return Array.isArray(r) ? r : (r.sessions ?? [])
  },

  openSession(path: string): Promise<SessionDetail> {
    return request<SessionDetail>('/api/sessions/open', {
      method: 'POST',
      body: JSON.stringify({ path }),
    })
  },

  getSession(id: string): Promise<SessionDetail> {
    return request<SessionDetail>(S(id))
  },

  closeSession(id: string): Promise<void> {
    return request<void>(S(id), { method: 'DELETE' })
  },

  /** Sampling quality metrics. Older snapshots return recorded: false instead of an error. */
  sampling(id: string): Promise<SamplingQuality> {
    return request<SamplingQuality>(`${S(id)}/sampling`)
  },

  cpuTree(id: string, q: ProfileQuery): Promise<CallTree> {
    return requestWire<CallTree>(`${S(id)}/cpu/tree`, q as Query, decodeCallTree)
  },

  cpuHotspots(id: string, q: ProfileQuery): Promise<HotspotList> {
    return request<HotspotList>(withQuery(`${S(id)}/cpu/hotspots`, q as Query))
  },

  cpuBacktrace(id: string, methodId: number, q: ProfileQuery): Promise<Backtrace> {
    return request<Backtrace>(withQuery(`${S(id)}/cpu/hotspots`, { ...q, method: methodId } as Query))
  },

  cpuFlame(id: string, q: ProfileQuery): Promise<FlameData> {
    return requestWire<FlameData>(`${S(id)}/cpu/flame`, q as Query, decodeFlame)
  },

  // ---- Raw payload variants for Worker-side decoding and indexing ----
  // Same endpoints as cpuTree / allocTree / cpuFlame above.

  cpuTreeRaw(id: string, q: ProfileQuery): Promise<RawPayload> {
    return requestRaw(`${S(id)}/cpu/tree`, q as Query)
  },

  allocTreeRaw(id: string, q: ProfileQuery): Promise<RawPayload> {
    return requestRaw(`${S(id)}/alloc/tree`, q as Query)
  },

  cpuFlameRaw(id: string, q: ProfileQuery): Promise<RawPayload> {
    return requestRaw(`${S(id)}/cpu/flame`, q as Query)
  },

  // ---- Instrumentation profiling endpoints ----
  // Kept separate from sampling endpoints because sampling counts represent samples while
  // instrumentation counts represent exact method invocations.

  instrumentTree(id: string, q: ProfileQuery): Promise<CallTree> {
    return requestWire<CallTree>(`${S(id)}/instrument/tree`, q as Query, decodeCallTree)
  },

  instrumentHotspots(id: string, q: ProfileQuery): Promise<HotspotList> {
    return request<HotspotList>(withQuery(`${S(id)}/instrument/hotspots`, q as Query))
  },

  instrumentFlame(id: string, q: ProfileQuery): Promise<FlameData> {
    return requestWire<FlameData>(`${S(id)}/instrument/flame`, q as Query, decodeFlame)
  },

  instrumentTuning(id: string): Promise<InstrumentTuning> {
    return request<InstrumentTuning>(`${S(id)}/instrument/tuning`)
  },

  // ---- Request Tracing ----

  traces(id: string, sort: string): Promise<TraceList> {
    return request<TraceList>(withQuery(`${S(id)}/traces`, { sort }))
  },

  trace(id: string, traceId: string): Promise<TraceDetail> {
    return request<TraceDetail>(`${S(id)}/traces/${encodeURIComponent(traceId)}`)
  },

  /**
   * Locate all open snapshots containing this trace ID.
   *
   * This is the only session-independent tracing endpoint, enabling cross-process navigation.
   */
  traceLocations(traceId: string): Promise<TraceLocations> {
    return request<TraceLocations>(`/api/traces/${encodeURIComponent(traceId)}`)
  },

  /**
   * Probe calls inferred to have occurred on a span's thread during its time window.
   *
   * Results are inferred by thread and time range rather than recorded causality; the UI must
   * make this explicit.
   */
  traceSpanCalls(id: string, traceId: string, spanId: string): Promise<TraceSpanCalls> {
    return request<TraceSpanCalls>(
      `${S(id)}/traces/${encodeURIComponent(traceId)}/spans/${encodeURIComponent(spanId)}/calls`,
    )
  },

  // ---- Call Graph & Outliers ----

  /** Call Graph. minEdge is the edge-hiding threshold in percent (server defaults to 1%). */
  cpuGraph(id: string, q: ProfileQuery & { minEdge?: number }): Promise<CallGraphData> {
    return request<CallGraphData>(withQuery(`${S(id)}/cpu/graph`, q as Query))
  },

  /** Outliers report. All counts and durations are estimated from samples, not exact timings. */
  cpuOutliers(id: string, q: ProfileQuery & { limit?: number }): Promise<OutlierReport> {
    return request<OutlierReport>(withQuery(`${S(id)}/cpu/outliers`, q as Query))
  },

  allocTree(id: string, q: ProfileQuery): Promise<CallTree> {
    return requestWire<CallTree>(`${S(id)}/alloc/tree`, q as Query, decodeCallTree)
  },

  allocHotspots(id: string, q: ProfileQuery): Promise<HotspotList> {
    return request<HotspotList>(withQuery(`${S(id)}/alloc/hotspots`, q as Query))
  },

  allocBacktrace(id: string, methodId: number, q: ProfileQuery): Promise<Backtrace> {
    return request<Backtrace>(withQuery(`${S(id)}/alloc/hotspots`, { ...q, method: methodId } as Query))
  },

  heapClasses(id: string): Promise<ClassHistogram> {
    return request<ClassHistogram>(`${S(id)}/heap/classes`)
  },

  dominators(id: string, parent: number, limit = 100): Promise<DominatorPage> {
    return request<DominatorPage>(withQuery(`${S(id)}/heap/dominators`, { parent, limit }))
  },

  heapObject(id: string, oid: number): Promise<HeapObject> {
    return request<HeapObject>(`${S(id)}/heap/objects/${oid}`)
  },

  refsOut(id: string, oid: number): Promise<RefList> {
    return request<RefList>(`${S(id)}/heap/objects/${oid}/refs/out`)
  },

  refsIn(id: string, oid: number): Promise<RefList> {
    return request<RefList>(`${S(id)}/heap/objects/${oid}/refs/in`)
  },

  gcRoot(id: string, oid: number): Promise<GcRootPath> {
    return request<GcRootPath>(`${S(id)}/heap/objects/${oid}/gcroot`)
  },

  /** Leak suspects: objects retaining a large share of the reachable heap and their accumulation points. */
  heapLeaks(id: string): Promise<LeakReport> {
    return request<LeakReport>(`${S(id)}/heap/leaks`)
  },

  threads(id: string, q?: ThreadQuery): Promise<ThreadList> {
    return request<ThreadList>(withQuery(`${S(id)}/threads`, q as Query))
  },

  threadTimeline(id: string, q?: { q?: string; limit?: number }): Promise<ThreadTimeline> {
    return request<ThreadTimeline>(withQuery(`${S(id)}/threads/timeline`, q as Query))
  },

  monitorEvents(id: string, q?: MonitorQuery): Promise<MonitorEventList> {
    return request<MonitorEventList>(withQuery(`${S(id)}/monitors/events`, q as Query))
  },

  monitorStats(id: string): Promise<MonitorStats> {
    return request<MonitorStats>(`${S(id)}/monitors/stats`)
  },

  /** Lock history graph. Omit from/to for the full recording; range is half-open [from, to). */
  monitorGraph(id: string, q?: { from?: number; to?: number; limit?: number }): Promise<LockGraph> {
    return request<LockGraph>(withQuery(`${S(id)}/monitors/graph`, q as Query))
  },

  // ---------------- Thread Dumps ----------------

  threadDumps(id: string): Promise<ThreadDumpList> {
    return request<ThreadDumpList>(`${S(id)}/threads/dumps`)
  },

  threadDump(id: string, index: number): Promise<ThreadDumpDetail> {
    return request<ThreadDumpDetail>(`${S(id)}/threads/dumps/${index}`)
  },

  threadDumpDiff(id: string, a: number, b: number): Promise<ThreadDumpDiff> {
    return request<ThreadDumpDiff>(withQuery(`${S(id)}/threads/dumps/diff`, { a, b }))
  },

  // ---------------- Probes ----------------

  probes(id: string): Promise<ProbeList> {
    return request<ProbeList>(`${S(id)}/probes`)
  },

  probeEvents(id: string, q?: ProbeEventQuery): Promise<ProbeEventList> {
    return request<ProbeEventList>(withQuery(`${S(id)}/probes/events`, q as Query))
  },

  probeHotspots(
    id: string,
    q?: { probe?: number; sort?: string; limit?: number; split?: string },
  ): Promise<ProbeHotspots> {
    return request<ProbeHotspots>(withQuery(`${S(id)}/probes/hotspots`, q as Query))
  },

  probeSplits(
    id: string,
    q?: { sort?: string; limit?: number; children?: boolean; childLimit?: number },
  ): Promise<ProbeSplits> {
    return request<ProbeSplits>(withQuery(`${S(id)}/probes/splits`, q as Query))
  },

  /** Backtrace call tree for a probe payload showing which code paths emit it. */
  probeBacktrace(
    id: string,
    payload: string,
    q?: { probe?: number; split?: string },
  ): Promise<ProbeBacktrace> {
    return request<ProbeBacktrace>(
      withQuery(`${S(id)}/probes/backtrace`, { payload, ...q } as Query),
    )
  },

  probeControls(id: string, q?: { leaked?: boolean; sort?: string; limit?: number }): Promise<ProbeControlObjects> {
    return request<ProbeControlObjects>(withQuery(`${S(id)}/probes/controls`, q as Query))
  },

  probeTelemetry(id: string, q?: { probe?: number; split?: string; buckets?: number }): Promise<ProbeTelemetry> {
    return request<ProbeTelemetry>(withQuery(`${S(id)}/probes/telemetry`, q as Query))
  },

  probeEvent(id: string, eventId: number): Promise<ProbeEventDetail> {
    return request<ProbeEventDetail>(`${S(id)}/probes/events/${eventId}`)
  },

  telemetry(id: string, channels: number[]): Promise<Telemetry> {
    return request<Telemetry>(withQuery(`${S(id)}/telemetry`, { channels: channels.join(',') }))
  },

  bookmarks(id: string): Promise<BookmarkList> {
    return request<BookmarkList>(`${S(id)}/bookmarks`)
  },

  // ---------------- Live Session ----------------
  // Control commands normally go over WebSocket. This HTTP endpoint serves fallback cases
  // and routes into the same server-side sendCommand handler.

  liveState(id: string): Promise<LiveState> {
    return request<LiveState>(`${S(id)}/live`)
  },

  liveCommand(id: string, cmd: string, arg?: string): Promise<{ id: number; cmd: string }> {
    return request(`${S(id)}/live/command`, {
      method: 'POST',
      body: JSON.stringify({ cmd, arg: arg ?? '' }),
    })
  },

  // ---------------- MBean Browser ----------------
  // Available only for live sessions; offline snapshots return HTTP 409 and hide this entry.

  mbeans(id: string): Promise<MBeanList> {
    return request<MBeanList>(`${S(id)}/mbeans`)
  },

  mbeanInfo(id: string, name: string): Promise<MBeanDetail> {
    return request<MBeanDetail>(withQuery(`${S(id)}/mbeans/info`, { name }))
  },

  mbeanWrite(id: string, name: string, attr: string, value: string): Promise<MBeanResult> {
    return request<MBeanResult>(`${S(id)}/mbeans/write`, {
      method: 'POST',
      body: JSON.stringify({ name, attr, value }),
    })
  },

  mbeanInvoke(
    id: string,
    name: string,
    operation: string,
    args: string[] = [],
  ): Promise<MBeanResult> {
    return request<MBeanResult>(`${S(id)}/mbeans/invoke`, {
      method: 'POST',
      body: JSON.stringify({ name, operation, args }),
    })
  },

  mbeanSubscribe(id: string, name: string): Promise<MBeanResult> {
    return request<MBeanResult>(`${S(id)}/mbeans/subscribe`, {
      method: 'POST',
      body: JSON.stringify({ name }),
    })
  },

  mbeanUnsubscribe(id: string, name: string): Promise<MBeanResult> {
    return request<MBeanResult>(`${S(id)}/mbeans/unsubscribe`, {
      method: 'POST',
      body: JSON.stringify({ name }),
    })
  },

  /**
   * Drain queued MBean notifications in one request.
   *
   * Draining clears the agent-side queue, so this request must NOT be retried immediately
   * on failure; wait for the next polling cycle instead.
   */
  mbeanNotifications(id: string): Promise<MBeanNotifications> {
    return request<MBeanNotifications>(`${S(id)}/mbeans/notifications`)
  },

  /** Save the current live session buffer as a snapshot file; opens it by default when open=true. */
  liveSave(id: string, path: string, open = true): Promise<LiveSaveResult> {
    return request<LiveSaveResult>(`${S(id)}/live/save`, {
      method: 'POST',
      body: JSON.stringify({ path, open: open ? 'true' : 'false' }),
    })
  },

  // ---------------- Snapshot Comparison ----------------
  // Comparison endpoints live at /api/compare/... because they span two or more snapshots.
  // `a` is the baseline ("before") session ID and `b` is the target ("after") session ID.

  compareObjects(a: string, b: string, q?: CompareObjectsQuery): Promise<CompareObjects> {
    return request<CompareObjects>(withQuery('/api/compare/objects', { a, b, ...q } as Query))
  },

  compareHotspots(a: string, b: string, q?: CompareProfileQuery): Promise<CompareHotspots> {
    return request<CompareHotspots>(withQuery('/api/compare/hotspots', { a, b, ...q } as Query))
  },

  compareTree(a: string, b: string, q?: CompareProfileQuery): Promise<CompareTree> {
    return request<CompareTree>(withQuery('/api/compare/tree', { a, b, ...q } as Query))
  },

  /**
   * Probe hotspot comparison: compare invocation count and duration for the same SQL template.
   *
   * `probe` takes a probe name (e.g., jdbc, redis) rather than a numeric ID, since probe IDs
   * are assigned per snapshot and do not match across snapshots.
   */
  compareProbeHotspots(
    a: string,
    b: string,
    q?: { probe?: string; split?: string; limit?: number },
  ): Promise<CompareProbeHotspots> {
    return request<CompareProbeHotspots>(
      withQuery('/api/compare/hotspots', { a, b, kind: 'probe', ...q } as Query),
    )
  },

  /** Two-level comparison of request endpoints and their nested probe calls. */
  compareProbeTree(a: string, b: string, q?: { minWeight?: number }): Promise<CompareProbeTree> {
    return request<CompareProbeTree>(
      withQuery('/api/compare/tree', { a, b, kind: 'probe', ...q } as Query),
    )
  },

  /** Telemetry is the only comparison view supporting more than two snapshots (ordered by index). */
  compareTelemetry(ids: string[], measure?: CompareTelemetryMeasure): Promise<CompareTelemetry> {
    return request<CompareTelemetry>(
      withQuery('/api/compare/telemetry', { ids: ids.join(','), measure } as Query),
    )
  },

  // -------- Heap Walker --------
  //
  // `steps` is the full selection chain (e.g., class:12|in|ofclass:45) carried in the URL,
  // so these endpoints are completely stateless.

  walkerChain(id: string, steps: string): Promise<WalkerChain> {
    return request<WalkerChain>(withQuery(`${S(id)}/heap/walker`, { steps }))
  },

  walkerObjects(
    id: string,
    steps: string,
    q?: { offset?: number; limit?: number; sort?: string },
  ): Promise<WalkerObjectList> {
    return request<WalkerObjectList>(withQuery(`${S(id)}/heap/walker/objects`, { steps, ...q }))
  },

  walkerClasses(id: string, steps: string, limit = 2000): Promise<WalkerClassList> {
    return request<WalkerClassList>(withQuery(`${S(id)}/heap/walker/classes`, { steps, limit }))
  },

  walkerRefs(id: string, steps: string, direction: WalkerDirection, limit = 2000): Promise<WalkerRefList> {
    return request<WalkerRefList>(withQuery(`${S(id)}/heap/walker/refs`, { steps, direction, limit }))
  },

  walkerGcRoots(id: string, steps: string, limit = 3): Promise<WalkerRootPaths> {
    return request<WalkerRootPaths>(withQuery(`${S(id)}/heap/walker/gcroots`, { steps, limit }))
  },

  classLoaders(id: string): Promise<ClassLoaderList> {
    return request<ClassLoaderList>(`${S(id)}/heap/loaders`)
  },

  // -------- Inspections, Exceptions & GC --------

  /**
   * Exception throw sites.
   *
   * sort=count orders by total throws; sort=uncaught orders by uncaught throws, which typically
   * highlights real failures rather than exceptions used for control flow.
   */
  exceptions(id: string, opts: { sort?: string; q?: string; limit?: number } = {}): Promise<ExceptionList> {
    const q = new URLSearchParams()
    if (opts.sort) q.set('sort', opts.sort)
    if (opts.q) q.set('q', opts.q)
    if (opts.limit) q.set('limit', String(opts.limit))
    return request<ExceptionList>(`${S(id)}/exceptions?${q.toString()}`)
  },

  exceptionSite(id: string, index: number): Promise<ExceptionDetail> {
    return request<ExceptionDetail>(`${S(id)}/exceptions/${index}`)
  },

  /** GC activity: individual GC pause events rather than the cumulative telemetry curve. */
  gc(id: string, limit = 5000): Promise<GcActivity> {
    return request<GcActivity>(`${S(id)}/gc?limit=${limit}`)
  },

  inspections(id: string): Promise<InspectionList> {
    return request<InspectionList>(`${S(id)}/inspections`)
  },

  inspection(id: string, name: string): Promise<InspectionReport> {
    return request<InspectionReport>(`${S(id)}/inspections/${encodeURIComponent(name)}`)
  },
}
