// Backend response schemas following docs/http-api.md.

export type AvailableKey =
  | 'cpu'
  | 'alloc'
  | 'heap'
  | 'threads'
  | 'monitors'
  | 'telemetry'
  | 'probes'
  | 'exceptions'
  | 'gc'
  | 'threadDumps'
  | 'instrument'
  | 'trace'
  | 'bookmarks'

export interface SessionSummary {
  id: string
  kind: 'snapshot' | 'live'
  path: string
  createdAt: number
  durationNanos: number
}

export interface SessionDetail extends SessionSummary {
  meta: Record<string, string>
  available: Record<AvailableKey, boolean>
  counts: Record<string, number>
}

/**
 * Sampling quality metrics showing how complete this profile is. See docs/http-api.md section 2.1.
 *
 * Aside from `recorded` and `lowThreshold`, all fields are optional because older snapshots
 * and disabled collectors do not emit them; always guard before computing derived ratios.
 */
export interface SamplingQuality {
  recorded: boolean
  /** Coverage threshold below which a warning should be shown (provided by the server) */
  lowThreshold: number
  sampler?: string
  /** 'possible' indicates the JVMTI sampler: no dropped samples, but subject to safepoint bias */
  safepointBias?: 'none' | 'possible'
  /** Coverage excluding non-Java threads (0..1); primary health indicator */
  coverage?: number
  /** Raw ratio: samplesRecorded / signalsReceived; diagnostic only (often ~0.5 on healthy runs) */
  coverageRaw?: number
  counters: {
    signalsReceived?: number
    samplesRecorded?: number
    samplesDroppedBuffer?: number
    noThreadIdentity?: number
    traceFailed?: number
    backtraceGuarded?: number
  }
  /** AsyncGetCallTrace failures grouped by error code, sorted descending by count */
  traceFailedByCode: { code: number; count: number; text?: string }[]
  /** Backtrace guard triggers grouped by agent-defined reason string */
  backtraceGuardedByReason: { reason: string; count: number }[]
}

/** Call Tree node. `parent` is an index into `nodes` (-1 for roots), with parents preceding children. */
export interface TreeNode {
  id: number
  parent: number
  name: string
  sig: string
  cls: string
  total: number
  self: number
  count: number
}

export interface CallTree {
  totalWeight: number
  nodes: TreeNode[]
  /** Whether method-level filters are active (omitted on backtrace responses) */
  filtered?: boolean
  /** Whether a view-level filter is active */
  viewFiltered?: boolean
}

export interface FlameFrame {
  depth: number
  start: number
  width: number
  name: string
  nodeId: number
}

export interface FlameData {
  totalWeight: number
  maxDepth: number
  frames: FlameFrame[]
}

/** Hot spot method entry. */
export interface Hotspot {
  methodId: number
  name: string
  cls: string
  sig: string
  self: number
  total: number
  count: number
}

export interface HotspotList {
  totalWeight: number
  hotspots: Hotspot[]
}

/**
 * Instrumentation scope tuning recommendation.
 *
 * When `usable` is false, omit recommendations because the snapshot lacks measured per-call
 * overhead and guessing could suggest excluding genuine hot spots.
 */
export interface InstrumentAdvice {
  className: string
  hottestMethod: string
  methodCount: number
  invocations: number
  selfNanos: number
  overheadNanos: number
  overheadShare: number
  suggestedRule: string
}

export interface InstrumentTuning {
  usable: boolean
  nanosPerCall: number
  totalInvocations: number
  totalSelfNanos: number
  totalOverheadNanos: number
  overheadShare: number
  suggestedFilter: string
  advice: InstrumentAdvice[]
}

/** Backtrace tree sharing the CallTree shape: root is the hot spot method and children are its callers. */
export interface Backtrace {
  totalWeight: number
  nodes: TreeNode[]
}

export interface ClassHistogramRow {
  classId: number
  name: string
  count: number
  shallow: number
  retained: number
  /** Instances allocated after Mark Heap; present only when ClassHistogram.marked is true. */
  newCount?: number
  /** Total shallow size of new instances after Mark Heap; present only when marked is true. */
  newShallow?: number
}

export interface ClassHistogram {
  totalObjects: number
  totalShallow: number
  classes: ClassHistogramRow[]
  /** Whether Mark Heap was executed during recording (enables the `new` Heap Walker step). */
  marked?: boolean
  /** Total new objects allocated since Mark Heap; present only when marked is true. */
  newObjects?: number
  /** Total shallow size of new objects since Mark Heap; present only when marked is true. */
  newShallow?: number
}

export interface DominatorChild {
  oid: number
  className: string
  shallow: number
  retained: number
  childCount: number
  label?: string
}

export interface DominatorPage {
  parent: number
  children: DominatorChild[]
}

/**
 * Heap object detail matching the actual backend response fields.
 */
export interface HeapObject {
  oid: number
  className: string
  shallow: number
  retained: number
  gcRoot: boolean
  // Optional to stay compatible with mock fixtures; pages must supply defaults when reading.
  classId?: number
  reachable?: boolean
  /** GC root category, or empty string when this object is not a GC root */
  rootType?: string
  /** Immediate dominator object ID; -1 if directly dominated by a GC root */
  dominator?: number
  /** Number of immediate children in the Dominator Tree */
  childCount?: number
  outRefs?: number
  inRefs?: number
  label?: string
  describe?: string
  /**
   * Not returned by the real backend because snapshots do not store arbitrary field values;
   * kept optional only for legacy mock fixtures.
   */
  fields?: { name: string; type: string; value: string; refOid?: number }[]

  // Object value summary fields (only arrays, strings, and collections are recorded)

  /** Value summary kind: array length, String char length, or collection size; empty otherwise */
  valueKind?: 'array' | 'string' | 'collection' | ''
  /** Recorded length/size; -1 means not recorded in this snapshot (distinct from 0) */
  value?: number
  /** Whether String content was captured (distinguishes an empty string from an unrecorded string) */
  hasText?: boolean
  /** Captured String content, or empty string when not recorded */
  text?: string
}

/**
 * Leak suspect heuristic: an object retaining a large share of the reachable heap (default >= 10%).
 * Caches and constant pools can look similar, so treat findings as leads rather than proof.
 */
export interface LeakSuspect {
  /** Suspect object ID */
  oid: number
  className: string
  /** Display label for the suspect object */
  description: string
  retained: number
  /** Fraction of reachable heap retained (0..1) */
  share: number
  /** Accumulation point object ID where memory actually builds up (may equal `oid`) */
  accumulationOid: number
  accumulationDescription: string
  /** Retained bytes at the accumulation point (denominator for `topClasses`) */
  accumulationRetained: number
  /** One-sentence summary ready for display */
  summary: string
  /** Top classes occupying memory under the accumulation point */
  topClasses: { className: string; retained: number; count: number }[]
}

export interface LeakReport {
  /** Total reachable heap bytes (denominator for suspect shares) */
  totalReachable: number
  reachableObjects: number
  /** Reporting threshold as a fraction of reachable heap (0..1) */
  threshold: number
  suspects: LeakSuspect[]
}

export interface RefEdge {
  oid: number
  className: string
  field: string
  /** Reference edge kind (field, array element, class, etc.) shown when field name is unavailable */
  kind?: string
  shallow: number
  retained: number
}

export interface RefList {
  refs: RefEdge[]
  truncated?: boolean
}

export interface GcRootPath {
  oid?: number
  found?: boolean
  /** Path hops from GC root to target; `rootType` is populated on the first hop (the GC root). */
  path: { oid: number; className: string; field: string; root?: boolean; rootType?: string; rootKind?: string }[]
  text?: string
}

export interface ThreadInfo {
  threadId: number
  name: string
  group: string
  daemon: boolean
  virtual: boolean
  /** Synthetic aggregation bucket for overflow virtual threads; see docs/snapshot-format.md 3.5 */
  virtualBucket: boolean
  /** Thread already existed before profiling started, so startTimeNanos is approximate */
  preExisting: boolean
  osThreadId: number
  startTimeNanos: number
  /** Last recorded thread state; -1 means unknown (no state records in snapshot) */
  state: number
  cpuTimeNanos: number
  cpuSamples: number
  allocBytes: number
  blockedCount: number
  blockedNanos: number
  waitedCount: number
  /** Timestamp of last sample or event for this thread; -1 if never observed */
  lastSeenNanos: number
}

/** Metadata describing virtual threads aggregated into the overflow bucket beyond the registration cap. */
export interface VirtualOverflow {
  /** Number of virtual threads merged into the overflow bucket (0 if none) */
  virtualOverflowCount: number
  /** Thread table index of the overflow bucket, or -1 if absent */
  virtualBucketThreadId: number
  /** Configured virtual thread cap (0 means unlimited) */
  maxVirtualThreads: number
}

export interface ThreadList extends VirtualOverflow {
  /** Total matching threads under current filters (not just the current page) */
  total: number
  threadCount: number
  durationNanos: number
  threads: ThreadInfo[]
}

export interface ThreadTimelineRow {
  threadId: number
  name: string
  daemon: boolean
  virtual: boolean
  /** State transition pairs [startNanos, state] matching THREAD_STATE_NAMES; -1 means unknown */
  segments: [number, number][]
}

/**
 * Thread state timeline.
 *
 * `source` indicates how segments were derived: `stateChanges` (exact state transitions),
 * `cpuSamples` (reconstructed at sampling interval granularity), or `none`.
 */
export interface ThreadTimeline extends VirtualOverflow {
  durationNanos: number
  source: 'stateChanges' | 'cpuSamples' | 'none'
  total: number
  truncated: boolean
  threads: ThreadTimelineRow[]
}

export interface MonitorEvent {
  id: number
  timeNanos: number
  durationNanos: number
  threadId: number
  threadName: string
  monitorClass: string
  /**
   * Monitor identity hash within the recording (0 if unrecorded).
   * Not a heap snapshot object ID; cannot be looked up in Heap Walker.
   */
  monitorIdentity: number
  kind: 'blocked' | 'waited'
  /** Owning thread ID, or -1 if not recorded */
  ownerThreadId: number
  ownerThreadName: string
  stackTop: string
}

/**
 * Which monitor event fields were actually recorded in this snapshot.
 * Unrecorded columns are hidden in the UI instead of displaying misleading zeros or "Unknown".
 */
export interface MonitorRecorded {
  owner: boolean
  /** Whether monitor identity was recorded; without it, contention is grouped by class only */
  monitorIdentity: boolean
  duration: boolean
}

export interface MonitorEventList {
  events: MonitorEvent[]
  total: number
  recorded: MonitorRecorded
}

export interface MonitorStatRow {
  key: string
  count: number
  blockedCount: number
  waitedCount: number
  totalDurationNanos: number
  maxDurationNanos: number
}

/** One link in a deadlock cycle: `threadId` is waiting for the monitor held by `waitsForThreadId`. */
export interface DeadlockLink {
  threadId: number
  threadName: string
  waitsForThreadId: number
  waitsForThreadName: string
  monitor: string
  monitorClass: string
  /** Monitor identity, same semantics as MonitorEvent.monitorIdentity */
  monitorIdentity: number
  sinceNanos: number
  durationNanos: number
  stackTop: string
}

export interface Deadlock {
  id: number
  detectedAtNanos: number
  links: DeadlockLink[]
}

export interface MonitorStats {
  totalEvents: number
  blockedEvents: number
  waitedEvents: number
  totalDurationNanos: number
  recorded: MonitorRecorded
  /** Whether deadlock detection is possible on this snapshot (false means undetectable, not "no deadlocks") */
  deadlockDetectable: boolean
  deadlocks: Deadlock[]
  byMonitor: MonitorStatRow[]
  byClass: MonitorStatRow[]
  byThread: MonitorStatRow[]
}

/** Edge in the lock history graph. `held` points monitor -> thread; `blocked`/`waited` point thread -> monitor. */
export interface LockGraphEdge {
  kind: 'blocked' | 'waited' | 'held'
  threadId: number
  threadName: string
  /** Graph key identifying the monitor across edges */
  monitor: string
  monitorLabel: string
  count: number
  totalDurationNanos: number
  maxDurationNanos: number
}

export interface LockGraphThread {
  threadId: number
  name: string
  blockedCount: number
  blockedNanos: number
  waitedCount: number
  waitedNanos: number
  /** Number of times this thread held a lock that blocked another thread */
  heldCount: number
  /** Total blocking duration inflicted on other threads while holding locks */
  causedNanos: number
}

export interface LockGraphMonitor {
  key: string
  label: string
  monitorClass: string
  monitorIdentity: number
  count: number
  totalDurationNanos: number
}

export interface LockGraph {
  fromNanos: number
  toNanos: number
  /** True when no time range filter was applied (covers the full recording) */
  wholeRange: boolean
  eventCount: number
  firstEventNanos: number
  lastEventEndNanos: number
  recorded: MonitorRecorded
  edgeCounts: { blocked: number; waited: number; held: number }
  totalEdges: number
  truncated: boolean
  threads: LockGraphThread[]
  monitors: LockGraphMonitor[]
  edges: LockGraphEdge[]
}

/** One thread entry inside a Thread Dump. */
export interface ThreadDumpEntry {
  threadId: number
  name: string
  /** Thread state index matching THREAD_STATE_NAMES */
  state: number
  daemon: boolean
  virtual: boolean
  /** Present only when the thread is blocked waiting on a monitor */
  waitMonitor?: string
  waitMonitorIdentity?: number
  waitOwnerThreadId?: number
  waitOwnerThreadName?: string
  held?: { monitor: string; monitorIdentity: number }[]
}

/** Group of threads sharing an identical stack trace. */
export interface ThreadDumpGroup {
  stackId: number
  count: number
  stackTop: string
  /** Stack frames ordered from top to bottom */
  frames: string[]
  threads: ThreadDumpEntry[]
  threadsTruncated: boolean
}

export interface ThreadDumpSummary {
  index: number
  timeNanos: number
  label: string
  threadCount: number
  groupCount: number
  hasLocks: boolean
  /**
   * Number of live virtual threads when this dump was captured. JVMTI cannot capture virtual
   * thread stacks, so this count discloses what is omitted from the dump.
   */
  liveVirtualThreads: number
}

export interface ThreadDumpList {
  count: number
  dumps: ThreadDumpSummary[]
}

export interface ThreadDumpDetail extends ThreadDumpSummary {
  groups: ThreadDumpGroup[]
}

export interface ThreadDumpChange {
  threadId: number
  name: string
  fromState: number
  toState: number
  fromStackTop: string
  toStackTop: string
  fromStackId: number
  toStackId: number
}

export interface ThreadDumpDiff {
  a: { index: number; timeNanos: number; label: string; threadCount: number }
  b: { index: number; timeNanos: number; label: string; threadCount: number }
  counts: { added: number; removed: number; changed: number; same: number }
  added: ThreadDumpEntry[]
  removed: ThreadDumpEntry[]
  changed: ThreadDumpChange[]
  virtualThreads: { liveAtA: number; liveAtB: number }
}

/**
 * A bookmark recorded at a specific moment during profiling.
 *
 * `timeNanos` uses the same baseline as telemetry points and GC events (nanoseconds since
 * recording start) so bookmarks can be overlaid directly on time-series charts.
 */
export interface Bookmark {
  timeNanos: number
  name: string
  /** Hex #rrggbb color formatted by the backend */
  color: string
  dashed: boolean
}

export interface BookmarkList {
  count: number
  bookmarks: Bookmark[]
}

/**
 * Live session control commands matching backend `LiveFrames.commandName`; see docs/http-api.md 6.1.
 */
export type LiveCommand =
  | 'startCpuSampling'
  | 'stopCpuSampling'
  | 'startAllocSampling'
  | 'stopAllocSampling'
  | 'startMonitorRecording'
  | 'stopMonitorRecording'
  | 'takeHeapSnapshot'
  | 'takeThreadDump'
  | 'saveSnapshot'
  | 'runGc'
  | 'markHeap'
  | 'setSamplingInterval'
  | 'startProbe'
  | 'stopProbe'
  | 'addBookmark'

/**
 * Availability of a live control command.
 *
 * `why` explains why a disabled command cannot run (empty when enabled), e.g., when a
 * collector hook such as `alloc=true` was not installed at JVM startup.
 */
export interface LiveCommandState {
  cmd: LiveCommand
  enabled: boolean
  why: string
}

/** Current live session status. */
export interface LiveState {
  connected: boolean
  durationNanos: number
  /** Records dropped by the agent because its outbound buffer filled up */
  agentDropped: number
  /** Records dropped by the server ring buffer */
  serverDropped: number
  /** Server buffer fill level in basis points (per myriad, 0..10000) */
  serverBufferPermyriad: number
  disconnectReason?: string
  /** Whether heap data has been received for this live session */
  hasHeap?: boolean
  /** Whether a heap dump transfer is currently in progress */
  receivingHeap?: boolean
  heapProgressPermyriad?: number
  commands: LiveCommandState[]
}

export interface LiveLogLine {
  level: 'debug' | 'info' | 'warn' | 'error'
  timeNanos: number
  text: string
}

/** Result returned after saving a live session buffer to a snapshot file. */
export interface LiveSaveResult {
  path: string
  /** Session ID of the newly opened snapshot (omitted when open=false) */
  sessionId?: string
  agentDropped: number
  serverDropped: number
}

/** MBean Browser types. Available only for live sessions, never for offline snapshots. */
export interface MBeanRef {
  name: string
  domain: string
}

export interface MBeanList {
  ok: boolean
  error?: string
  count: number
  /** True when the agent was started with mbeanreadonly=true; disables writes and invocations */
  readOnly: boolean
  beans: MBeanRef[]
  /** True when the MBean list hit the server limit and was truncated */
  truncated: boolean
}

export interface MBeanAttribute {
  name: string
  type: string
  readable: boolean
  writable: boolean
  description: string
  value?: string
  /** Error message if reading this attribute threw an exception */
  error?: string
}

export interface MBeanOperation {
  name: string
  returnType: string
  description: string
  parameters: { name: string; type: string }[]
  /** Parameterized operations cannot be invoked from this UI and are disabled with a notice */
  callable: boolean
}

export interface MBeanDetail {
  ok: boolean
  error?: string
  name: string
  className: string
  description: string
  readOnly: boolean
  attributes: MBeanAttribute[]
  operations: MBeanOperation[]
}

export interface MBeanResult {
  ok: boolean
  error?: string
  value?: string
  result?: string
}

/** One MBean notification record. */
export interface MBeanNotification {
  bean: string
  type: string
  sequence: number
  timeStamp: number
  message: string
  userData: string
}

export interface MBeanNotifications {
  ok: boolean
  error?: string
  count: number
  /** Number of notifications dropped when the agent queue filled up */
  dropped: number
  /** Number of currently subscribed MBeans */
  subscribed: number
  notifications: MBeanNotification[]
}

export interface TelemetryChannel {
  id: number
  name: string
  unit: 'bytes' | 'count' | 'percent' | 'nanos' | 'permyriad'
  /** [relativeNanos, value] data points */
  points: [number, number][]
}

export interface Telemetry {
  channels: TelemetryChannel[]
}

/** Thread state labels matching the snapshot format state indices */
export const THREAD_STATE_NAMES = ['Runnable', 'Waiting', 'Blocked', 'Net I/O', 'File I/O', 'Inactive']

export const THREAD_STATE_COLORS = [
  '#4caf6d', // Runnable
  '#e0b341', // Waiting
  '#e05c5c', // Blocked
  '#4a9bd8', // Net I/O
  '#9a6fd0', // File I/O
  '#4a5058', // Inactive
]

/**
 * Telemetry channel catalog matching `VlxFormat.TELEMETRY_*` IDs 1:1.
 */
export const TELEMETRY_CHANNELS: { id: number; name: string; unit: TelemetryChannel['unit'] }[] = [
  { id: 0, name: 'Heap Used', unit: 'bytes' },
  { id: 1, name: 'Heap Committed', unit: 'bytes' },
  { id: 2, name: 'Heap Max', unit: 'bytes' },
  { id: 3, name: 'Non-Heap Used', unit: 'bytes' },
  { id: 4, name: 'Non-Heap Committed', unit: 'bytes' },
  { id: 5, name: 'Threads', unit: 'count' },
  { id: 6, name: 'Daemon Threads', unit: 'count' },
  { id: 7, name: 'Virtual Threads', unit: 'count' },
  { id: 8, name: 'Loaded Classes', unit: 'count' },
  { id: 9, name: 'Process CPU Load', unit: 'permyriad' },
  { id: 10, name: 'System CPU Load', unit: 'permyriad' },
  { id: 11, name: 'Cumulative GC Time', unit: 'nanos' },
  { id: 12, name: 'Recorded Objects', unit: 'count' },
  { id: 13, name: 'Recorded Bytes', unit: 'bytes' },
]

// ---------------- Snapshot Comparison (see docs/http-api.md section 8) ----------------

/**
 * Whether a compared row exists in both snapshots or only one side.
 * Explicit presence avoids confusing an absent path with a zero-weight path.
 */
export type ComparePresence = 'both' | 'beforeOnly' | 'afterOnly'

/** Snapshot metadata for one side of a comparison */
export interface CompareSide {
  id: string
  /** Filename shown in the UI */
  name: string
  path: string
}

export interface CompareClassRow {
  name: string
  presence: ComparePresence
  instancesBefore: number
  instancesAfter: number
  instanceDelta: number
  shallowBefore: number
  shallowAfter: number
  shallowDelta: number
  retainedBefore: number
  retainedAfter: number
  retainedDelta: number
}

export interface CompareObjects {
  a: CompareSide
  b: CompareSide
  sort: string
  /** Total matching classes across the comparison (not just the current page) */
  total: number
  instancesBefore: number
  instancesAfter: number
  shallowBefore: number
  shallowAfter: number
  /** Full-result maximum absolute deltas used as bar chart scale */
  maxAbsInstanceDelta: number
  maxAbsShallowDelta: number
  maxAbsRetainedDelta: number
  classes: CompareClassRow[]
}

export interface CompareHotspotRow {
  name: string
  cls: string
  sig: string
  presence: ComparePresence
  selfBefore: number
  selfAfter: number
  selfDelta: number
  totalBefore: number
  totalAfter: number
  totalDelta: number
  countBefore: number
  countAfter: number
}

export interface CompareHotspots {
  a: CompareSide
  b: CompareSide
  kind: 'cpu' | 'alloc'
  unit: 'nanos' | 'bytes'
  totalBefore: number
  totalAfter: number
  total: number
  /** Per-side top-N limit applied before pairing; one-sided rows may have fallen outside the cap */
  analysisLimit: number
  truncatedBefore: boolean
  truncatedAfter: boolean
  maxAbsSelfDelta: number
  maxAbsTotalDelta: number
  hotspots: CompareHotspotRow[]
}

/** Diff tree node. `parent` is an index into `nodes` (-1 for roots), with parents preceding children. */
export interface CompareTreeNode {
  id: number
  parent: number
  name: string
  presence: ComparePresence
  totalBefore: number
  totalAfter: number
  totalDelta: number
  selfBefore: number
  selfAfter: number
  selfDelta: number
  countBefore: number
  countAfter: number
}

export interface CompareTree {
  a: CompareSide
  b: CompareSide
  kind: 'cpu' | 'alloc'
  unit: 'nanos' | 'bytes'
  totalBefore: number
  totalAfter: number
  minWeight: number
  /** True if truncated at the node limit (smaller deltas at each level are dropped first) */
  truncated: boolean
  nodes: CompareTreeNode[]
}

/** One grouped probe payload row (SQL template, endpoint path) in probe comparison; see docs/http-api.md 8.5. */
export interface CompareProbeGroupRow {
  /** Normalized payload string used as the pairing key */
  payload: string
  /** Probe name (probe IDs are per-snapshot, so cross-snapshot pairing uses names) */
  probeName: string
  presence: ComparePresence
  countBefore: number
  countAfter: number
  countDelta: number
  totalBefore: number
  totalAfter: number
  totalDelta: number
  avgBefore: number
  avgAfter: number
  /** Change in average duration per call, distinct from total duration delta */
  avgDelta: number
  maxBefore: number
  maxAfter: number
}

export interface CompareProbeHotspots {
  a: CompareSide
  b: CompareSide
  kind: 'probe'
  unit: 'nanos'
  /** Active probe name filter, or empty string */
  probe: string
  /** Active split/endpoint filter, or empty string */
  split: string
  totalBefore: number
  totalAfter: number
  countBefore: number
  countAfter: number
  /** Total paired payload groups (not just the current page) */
  total: number
  maxAbsTotalDelta: number
  maxAbsCountDelta: number
  groups: CompareProbeGroupRow[]
}

/** Probe diff tree node: level 1 is endpoints (`parent === -1`), level 2 is nested calls. */
export interface CompareProbeTreeNode {
  id: number
  parent: number
  name: string
  presence: ComparePresence
  countBefore: number
  countAfter: number
  countDelta: number
  /** Endpoint duration excluding nested probe calls on level 1 */
  totalBefore: number
  totalAfter: number
  totalDelta: number
  /** Count and duration of nested calls (always 0 on level-2 leaf nodes) */
  nestedCountBefore: number
  nestedCountAfter: number
  nestedNanosBefore: number
  nestedNanosAfter: number
}

export interface CompareProbeTree {
  a: CompareSide
  b: CompareSide
  kind: 'probe'
  unit: 'nanos'
  totalBefore: number
  totalAfter: number
  minWeight: number
  /** Whether splitting probes were enabled on each side; if false on both, only a fallback group exists */
  hasSplitsBefore: boolean
  hasSplitsAfter: boolean
  truncated: boolean
  nodes: CompareProbeTreeNode[]
}

/** Summary statistics for one telemetry channel in one snapshot (`present: false` if unrecorded). */
export interface CompareTelemetryStat {
  present: boolean
  points?: number
  min?: number
  max?: number
  avg?: number
  first?: number
  last?: number
}

export type CompareTelemetryMeasure = 'min' | 'max' | 'avg' | 'first' | 'last'

export interface CompareTelemetryChannel {
  id: number
  name: string
  unit: 'bytes' | 'count' | 'permyriad' | 'nanos'
  /** Aligned 1:1 with `snapshots` */
  stats: CompareTelemetryStat[]
}

export interface CompareTelemetry {
  measure: CompareTelemetryMeasure
  snapshots: { id: string; name: string; path: string; createdAt: number; durationNanos: number }[]
  channels: CompareTelemetryChannel[]
}

// ======== Additional CPU views: Call Graph, Outliers, Method & View Filters (docs/http-api.md 2.2-2.5) ========

/** Method-level filter modes matching JProfiler semantics; see docs/http-api.md 2.2 */
export type MethodFilterType = 'profiled' | 'compact' | 'ignored'

export interface MethodFilterRule {
  type: MethodFilterType
  /** Dot-separated class pattern: prefix match without wildcards, or full wildcard match with * / ? */
  pattern: string
}

export const METHOD_FILTER_LABELS: Record<MethodFilterType, string> = {
  profiled: 'Profiled',
  compact: 'Compact',
  ignored: 'Ignored',
}

/** View-level filter match modes */
export type ViewFilterMode = 'contains' | 'starts' | 'ends' | 'equals'

export const VIEW_FILTER_MODES: { value: ViewFilterMode; label: string }[] = [
  { value: 'contains', label: 'Contains' },
  { value: 'starts', label: 'Starts with' },
  { value: 'ends', label: 'Ends with' },
  { value: 'equals', label: 'Equals' },
]

/** Call Graph node. Each method appears once; `layer` and `order` are computed server-side. */
export interface CallGraphNode {
  id: number
  key: number
  name: string
  cls: string
  self: number
  total: number
  /** Sum of incoming edge weights */
  in: number
  /** Sum of outgoing edge weights */
  out: number
  layer: number
  order: number
}

export interface CallGraphEdge {
  from: number
  to: number
  weight: number
}

export interface CallGraphData {
  totalWeight: number
  /** Active edge-hiding threshold in percent */
  minEdgePercent: number
  /** Absolute weight corresponding to `minEdgePercent` */
  minEdgeWeight: number
  /** Counts of edges and nodes hidden by the threshold, surfaced in the UI */
  hiddenEdges: number
  hiddenEdgeWeight: number
  hiddenNodes: number
  layerCount: number
  nodes: CallGraphNode[]
  edges: CallGraphEdge[]
}

/**
 * Outlier row for one method.
 *
 * All metrics are estimated from consecutive samples on the same thread ("episodes"), not
 * exact invocation timings; the UI must disclose that these figures are sample-estimated.
 */
export interface MethodOutlier {
  key: number
  name: string
  cls: string
  /** Estimated number of execution episodes */
  episodes: number
  /** Total samples hitting this method */
  samples: number
  total: number
  max: number
  min: number
  mean: number
  /** Outlier factor: (max - mean) / mean; list is sorted descending by this field */
  factor: number
  /** Bucket i counts episodes falling in [2^i * intervalNanos, 2^(i+1) * intervalNanos) */
  histogram: number[]
}

export interface OutlierReport {
  /** Always true to make it explicit that values are estimated from sampling */
  estimated: boolean
  /** Estimated typical sampling interval (lower bound on duration resolution) */
  intervalNanos: number
  /** Gap threshold beyond which consecutive samples split into separate episodes */
  gapNanos: number
  totalEpisodes: number
  buckets: number
  /** Total methods before filtering */
  total: number
  methods: MethodOutlier[]
}

// ==================== Heap Walker (see docs/http-api.md 3.1) ====================
//
// The selection chain is encoded as a URL string (e.g., class:12|in|ofclass:45) with no
// server-side session state; every request carries the complete chain.

/** One step in the Heap Walker chain; `spec` is the chain prefix up to this step. */
export interface WalkerStep {
  index: number
  spec: string
  kind: string
  title: string
  objects: number
  shallow: number
  retained: number
}

export interface WalkerChain {
  steps: string
  heapObjects: number
  heapShallow: number
  chain: WalkerStep[]
}

export interface WalkerObject {
  oid: number
  classId: number
  className: string
  shallow: number
  retained: number
  /** Value summary kind matching HeapObject.valueKind; empty string otherwise */
  valueKind?: 'array' | 'string' | 'collection' | ''
  /** Array length, String char length, or collection size; -1 if not recorded */
  value?: number
}

export interface WalkerObjectList {
  steps: string
  total: number
  offset: number
  objects: WalkerObject[]
}

export interface WalkerClassRow {
  classId: number
  name: string
  count: number
  shallow: number
  retained: number
}

export interface WalkerClassList {
  steps: string
  classes: WalkerClassRow[]
}

/**
 * One row in the merged references view.
 *
 * `retained` is a sum of individual retained sizes and therefore an upper bound (nested
 * dominated objects can be counted more than once); the UI notes this explicitly.
 */
export interface WalkerRefRow {
  classId: number
  name: string
  count: number
  edges: number
  shallow: number
  retained: number
  fields: string[]
}

export interface WalkerRefList {
  steps: string
  direction: WalkerDirection
  rows: WalkerRefRow[]
}

export type WalkerDirection = 'out' | 'in' | 'dominating'

export interface WalkerRootHop {
  oid: number
  className: string
  shallow: number
  retained: number
  field: string
  /** Edge kind shown when the field name is unavailable */
  kind?: string
  root: boolean
  rootType: string
}

/**
 * One path from an object to a GC root; `route` indexes multiple paths for the same object
 * so users can inspect paths beyond a trivial shortest root (e.g., a JNI local reference).
 */
export interface WalkerRootPath {
  oid: number
  className: string
  retained: number
  route: number
  found: boolean
  path: WalkerRootHop[]
}

export interface WalkerRootPaths {
  steps: string
  paths: WalkerRootPath[]
}

export interface ClassLoaderRow {
  name: string
  classes: number
  instances: number
}

export interface ClassLoaderList {
  loaders: ClassLoaderRow[]
}

// ---------------- Probes ----------------
// Probes capture high-level operations and wall durations (e.g., SQL queries, HTTP requests)
// that may spend most of their time waiting on I/O and remain invisible in CPU profiles.

export interface ProbeSummary {
  id: number
  name: string
  displayName: string
  eventCount: number
  totalNanos: number
  threwCount: number
  /** Events dropped by rate limiting; non-zero means recorded counts are partial */
  throttledCount: number
  /** Whether this is a user-defined custom probe */
  custom: boolean
  /** Nanoseconds spent resolving payload strings (custom probes only; 0 for built-in probes) */
  resolveNanos: number
  /** Number of payload resolver invocations */
  resolveCalls: number
  /** Payload resolver failures; non-zero indicates some events have empty payloads */
  resolveFailures: number
}

export interface ProbeList {
  total: number
  /** Configured stack frames captured per probe event (0 means no stacks captured) */
  stackDepth: number
  probes: ProbeSummary[]
}

export interface ProbeEvent {
  id: number
  timeNanos: number
  durationNanos: number
  probeId: number
  probeName: string
  eventType: number
  eventTypeName: string
  threadId: number
  threadName: string
  payload: string
  threw: boolean
  /** When false, `stackTop` is empty and should be omitted; see docs/http-api.md 9.2 */
  hasStack: boolean
  stackTop: string
  /** Concrete example text for this normalized template, or empty string */
  sampleText?: string
  /** Request split/endpoint this event belongs to, or empty string */
  split?: string
}

export interface ProbeEventList {
  total: number
  events: ProbeEvent[]
}

export interface ProbeGroup {
  payload: string
  probeId: number
  probeName: string
  count: number
  totalNanos: number
  avgNanos: number
  minNanos: number
  maxNanos: number
  threwCount: number
  /** Event ID of the slowest instance in this group, opened when inspecting stack traces */
  sampleEventId: number
  /** Representative concrete example for this normalized template */
  sampleText: string
}

export interface ProbeHotspots {
  groupCount: number
  totalNanos: number
  /** Active split/endpoint filter, or empty string */
  split: string
  hasSplits: boolean
  groups: ProbeGroup[]
}

/** Level-2 probe tree node: an aggregated probe call under a request split/endpoint. */
export interface ProbeSplitChild {
  name: string
  probeId: number
  probeName: string
  count: number
  totalNanos: number
  avgNanos: number
  maxNanos: number
  threwCount: number
}

/** A splitting context (typically an HTTP/RPC endpoint). */
export interface ProbeSplit {
  name: string
  probeId: number
  probeName: string
  count: number
  totalNanos: number
  avgNanos: number
  maxNanos: number
  threwCount: number
  /** Count and total duration of nested probe calls (e.g., SQL) inside this endpoint */
  nestedCount: number
  nestedNanos: number
  /** Present only when requested with `children=true` */
  children?: ProbeSplitChild[]
  /** True when nested children were truncated by `childLimit` */
  childrenTruncated?: boolean
}

export interface ProbeSplits {
  splitCount: number
  hasSplits: boolean
  /** Events outside any request split (e.g., startup migrations, background jobs) */
  outside: {
    count: number
    totalNanos: number
    /** Present only when `children=true` (rendered as the last root node in the tree) */
    name?: string
    children?: ProbeSplitChild[]
    childrenTruncated?: boolean
  }
  splits: ProbeSplit[]
}

/** Backtrace tree for a probe payload showing which code paths emit it. */
export interface ProbeBacktrace {
  payload: string
  /** Total events aggregated */
  eventCount: number
  /** Events lacking stack traces (included in `totalNanos` but not in tree nodes) */
  noStackCount: number
  totalNanos: number
  /** Configured stack frames per event (0 explains why the backtrace tree is empty) */
  stackDepth: number
  /** Denominator for percentages (sum of events with stack traces) */
  totalWeight: number
  nodes: TreeNode[]
}

export interface ProbeStackFrame {
  className: string
  methodName: string
  signature: string
  sourceFile: string
}

export interface ProbeEventDetail extends Omit<ProbeEvent, 'stackTop'> {
  stack: ProbeStackFrame[]
}

export interface ProbeEventQuery {
  probe?: number
  thread?: number
  q?: string
  split?: string
  minNanos?: number
  sort?: string
  limit?: number
  offset?: number
}

/** Long-lived control object (e.g., database connection, socket) that should be opened and closed. */
export interface ProbeControlObject {
  id: number
  probeId: number
  probeName: string
  /** Resource description (e.g., JDBC connection URL) */
  name: string
  openNanos: number
  /** Close timestamp in nanoseconds, or -1 if still open at recording end */
  closeNanos: number
  aliveNanos: number
  leaked: boolean
  threadId: number
  threadName: string
  openStackTop: string
  openStack: ProbeStackFrame[]
}

export interface ProbeControlObjects {
  total: number
  leakedCount: number
  matched: number
  objects: ProbeControlObject[]
}

export interface ProbeTelemetry {
  bucketNanos: number
  buckets: number
  eventsPerSecond: number[]
  avgNanos: number[]
}

// -------- Inspections (see docs/http-api.md 3.2) --------
// Each finding's `steps` string plugs directly into `/s/{id}/heap/walker?steps=` for drill-down.

export interface InspectionFinding {
  index: number
  title: string
  detail: string
  objects: number
  shallow: number
  retained: number
  /** Estimated savings according to the rule described in `savingsBasis` */
  savings: number
  savingsBasis: string
  /** True when the object list hit the 50,000 cap (`objects` remains exact; `savings` is extrapolated) */
  truncated: boolean
  listed: number
  /** Heap Walker step chain, e.g., `inspection:large-arrays/0` */
  steps: string
}

export interface InspectionReport {
  id: string
  title: string
  summary: string
  /** Whether this inspection can run on the snapshot; when false, display `unavailableReason` */
  available: boolean
  unavailableReason: string
  savings: number
  objects: number
  elapsedMs: number
  findingCount: number
  findings: InspectionFinding[]
}

export interface InspectionList {
  totalSavings: number
  /** Whether `heap.primitives` was enabled during capture (required by two inspections) */
  heapPrimitives: boolean
  inspections: InspectionReport[]
}

// ---- Exceptions ----

/** An exception throw site aggregating throws of one exception class from one code location. */
export interface ExceptionSite {
  index: number
  exceptionClass: string
  throwSite: string
  sourceFile: string
  location: number
  count: number
  uncaughtCount: number
  firstNanos: number
  lastNanos: number
  hasStack: boolean
  stackTop: string
}

/**
 * Exception throw site list with recording accounting fields (`seen`, `dropped`, `overCapacity`,
 * `maxPerSecond`) surfaced up front so rate-limited tables are never mistaken for complete counts.
 */
export interface ExceptionList {
  enabled: boolean
  seen: number
  dropped: number
  overCapacity: number
  maxPerSecond: number
  siteCount: number
  matched: number
  totalCount: number
  totalUncaught: number
  sites: ExceptionSite[]
}

export interface ExceptionDetail extends ExceptionSite {
  stack: ProbeStackFrame[]
}

// ---- GC ----

/** A single GC pause correlating JVMTI pause callbacks with GC notification details by timestamp. */
export interface GcEvent {
  timeNanos: number
  durationNanos: number
  collectorName: string
  cause: string
  heapUsedBefore: number
  heapUsedAfter: number
  reclaimedBytes: number
  full: boolean
}

export interface GcCollectorRow {
  name: string
  count: number
  totalPauseNanos: number
  maxPauseNanos: number
}

/**
 * GC activity summary.
 *
 * `named` counts pauses matched to a collector name; `detailUnmatched` counts GC notifications
 * without a matching STW pause (expected for concurrent GC phases).
 */
export interface GcActivity {
  count: number
  totalPauseNanos: number
  maxPauseNanos: number
  fullCount: number
  reclaimedBytes: number
  named: number
  detailUnmatched: number
  collectors: GcCollectorRow[]
  causes: { cause: string; count: number }[]
  events: GcEvent[]
}


// ---- Request Tracing: correlate spans across processes by trace ID ----

/** Exact decimal-string fields from newer servers; legacy numbers are safe only within MAX_SAFE_INTEGER. */
export interface TraceExactFields {
  startNanosExact?: string
  localSpanNanosExact?: string
  longestSpanNanosExact?: string
  busyNanosExact?: string
  waitNanosExact?: string
  durationNanosExact?: string
  fromNanosExact?: string
  toNanosExact?: string
  totalNanosExact?: string
  timeNanosExact?: string
  continuedExact?: string
  injectedExact?: string
  injectFailedExact?: string
  malformedExact?: string
  overflowExact?: string
  batchSharedExact?: string
  untrackedCallsExact?: string
  splitCallsExact?: string
}
export interface TraceWaitMeasurement extends TraceExactFields {
  waitMeasured?: boolean
  waitComplete?: boolean
  cpuTimeMeasured?: false
  uncoveredWallNanos?: string | null
  measuredWaitNanos?: string
  waitUnmeasuredSpanCount?: number
  waitIncompleteSpanCount?: number
}
export interface TraceSummary extends TraceWaitMeasurement {
  traceId: string
  rootName: string
  rootKind: string
  spanCount: number
  serverSpans: number
  clientSpans: number
  startNanos: number
  /** Wall-clock span duration within this process (not end-to-end across remote services) */
  localSpanNanos: number
  longestSpanNanos: number
  /** Sum of wall duration minus measured wait across spans (not equivalent to CPU time) */
  busyNanos: number
  /** Sum of measured wait durations across spans (not end-to-end wait or CPU time) */
  waitNanos: number
}

export interface TraceList extends TraceExactFields {
  enabled: boolean
  continued: number
  injected: number
  /** Outbound calls where trace header injection failed because the client request was immutable */
  injectFailed: number
  malformed: number
  overflow: number
  /**
   * Spans sharing the same inbound batch duration (e.g., a single Kafka poll returning messages
   * from multiple traces); summing them would double-count wall time.
   */
  batchShared: number
  /** Probe events outside any traced request (signal of untracked async handoffs) */
  untrackedCalls: number
  splitCalls: number
  spanCount: number
  traceCount: number
  /** Spans with non-zero measured wait duration (0 means no wait source populated wait time) */
  waitingSpanCount: number
  traces: TraceSummary[]
}

export interface TraceSpan extends TraceWaitMeasurement {
  spanId: string
  parentSpanId: string
  /** True when the parent span is absent from this snapshot (originated in a remote process) */
  parentIsRemote: boolean
  name: string
  kind: string
  startNanos: number
  /** Total wall-clock duration of this span */
  durationNanos: number
  /**
   * Measured wait duration recorded by the agent.
   * Availability is governed by `waitMeasured`/`waitComplete` (a measured 0 differs from unmeasured).
   */
  waitNanos: number
  /** Wall-clock duration minus measured wait (not equivalent to CPU time) */
  busyNanos: number
  threadId: number
  threadName: string
}

export interface TraceDetail extends TraceWaitMeasurement {
  traceId: string
  spanCount: number
  startNanos: number
  localSpanNanos: number
  busyNanos: number
  waitNanos: number
  spans: TraceSpan[]
}

export interface TraceLocation {
  sessionId: string
  path: string
  processName: string
  pid: number
  spanCount: number
  rootName: string
}

export interface TraceLocations {
  traceId: string
  found: number
  sessions: TraceLocation[]
}

/** One probe call observed on a span's thread during its time interval */
export interface TraceSpanCall extends TraceExactFields {
  /** Probe event index for navigating to full event details on the Probes page */
  id: number
  timeNanos: number
  durationNanos: number
  probeName: string
  payload: string
  threw: boolean
}

/**
 * Probe calls inferred to have occurred on a span's thread during its time range.
 *
 * Inferred by thread and timestamp overlap rather than recorded causal links; when
 * `overlappingSpanCount` is non-zero, calls from nested spans are included as well.
 */
export interface TraceSpanCalls extends TraceExactFields {
  traceId: string
  spanId: string
  spanName: string
  threadId: number
  threadName: string
  fromNanos: number
  toNanos: number
  overlappingSpanCount: number
  /** Always true so the UI explicitly labels these calls as inferred rather than causal */
  inferred: boolean
  callCount: number
  totalNanos: number
  calls: TraceSpanCall[]
}
/** Call Tracer layout 1; all JVM longs are transmitted as decimal strings. */
export interface CallTracerEvent {
  sequence: string; timeNanos: string; callId: string; parentCallId: string
  threadId: string; threadName: string | null; methodId: number
  className: string; methodName: string; descriptor: string; depth: number
  kind: 'enter' | 'exit'; threw: boolean; synthetic: boolean; exitReason: string
  pairedSequence: string | null; pairState: string; durationNanos: string | null
}
export interface CallTracerConfig {
  maxEvents: number; maxBytes: number; maxDepth: number; maxThreads: number
  classFilter: string; methodFilter: string
}
export interface CallTracerConfigurationOptions {
  maxEvents: { min: number; max: number; default: number }
  maxBytes: { min: number; max: number; default: number; unit: string }
  maxDepth: { min: number; max: number; default: number }
  maxThreads: { min: number; max: number; default: number }
  classFilter: { maxLength: number; match: string }
  methodFilter: { maxLength: number; match: string }
}
export interface CallTracerStatus extends Partial<CallTracerConfig> {
  version: number; available: boolean; reason?: string; readOnly: boolean; connected: boolean
  generation?: string; recording?: boolean; eventCount?: number; lastSequence?: string
  dropped?: string; depthDropped?: string; firstDroppedSequence?: string; failures?: string
  truncated?: boolean; retention?: string; ordering?: string; timeUnit?: string
  methods?: { id: number; className: string; name: string; descriptor: string }[]
  threads?: { id: string; name: string }[]
  state?: string; canControl?: boolean; configurationOptions?: CallTracerConfigurationOptions
  invalidFrames?: string
  queryDefaults?: { limit: number; after: string; from: string; to: string; sort: string; direction: string }
  queryOptions?: { sort: string[]; direction: string[]; limitMin: number; limitMax: number }
}
export interface CallTracerPage {
  version: number; timeUnit: string; generation: string; events: CallTracerEvent[]
  matchedCount: number; next: string; hasMore: boolean; truncated: boolean
  dropped: string; firstDroppedSequence: string
  windowSequence?: string; sort?: string; direction?: string
}
export interface CallTracerDetail extends CallTracerEvent {
  generation: string; previous: string | null; next: string | null
  previousInThread: string | null; nextInThread: string | null
  stack: CallTracerEvent[]; stackComplete: boolean
}
