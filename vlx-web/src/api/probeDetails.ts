import { exactInteger, exactUnsigned } from '../utils/exactInteger'
export type ProbeDetailsKind = 'grpc' | 'class-loading'
export interface ProbeDetailsLane {
  recording: boolean; generation: string; lastSequence: string; dropped: string; eventCount: number; maxEvents: number
  available?: boolean; reason?: string; classPrefix?: string; loaderCount?: number; loaderOverflow?: string; transformed?: string; transformFailures?: string
}
export interface ProbeDetailsStatus {
  version: number; available: boolean; reason?: string; readOnly: boolean; connected: boolean; payloadDropped?: string
  grpc?: ProbeDetailsLane; classLoading?: ProbeDetailsLane
  catalog?: { eventTypes: { id: number; name: string }[]; statusCodes: { code: number; name: string }[]; terminalStates: string[]; outcomes: string[]; sides: string[]; validatedGrpcVersions: string[] }
  configSpec?: { classLoading: { maxEvents: { min: number; max: number; default: number }; classPrefix: { maxLength: number; default: string } }; grpc: { maxEvents: number } }
  pageSpec?: { minLimit: number; maxLimit: number; defaultLimit: number }
}
interface EventBase { sequence: string; startNanos: string; durationNanos: string }
export interface GrpcDetailEvent extends EventBase {
  callId: string; methodFullName: string | null; nameAvailable: boolean; side: string; eventType: number; statusCode: number; terminalState: string
  sentMessages: string; receivedMessages: string; traceAvailable: boolean; traceId: string | null; spanId: string | null; parentSpanId: string | null
}
export interface ClassLoadDetailEvent extends EventBase {
  eventId: string; className: string; loaderId: string; definingLoaderId: string; parentLoaderId: string; parentEventId: string; depth: number
  outcome: string; success: boolean; errorType: string | null
}
export type ProbeDetailsEvent = GrpcDetailEvent | ClassLoadDetailEvent
export interface ProbeDetailsPage {
  version: number; kind: ProbeDetailsKind; timeUnit: string; generation: string; events: ProbeDetailsEvent[]
  next: string; hasMore: boolean; matchedCount: number; dropped: string; payloadDropped: string; truncated: boolean
}
export interface ProbeDetailsGroup {
  methodFullName?: string | null; side?: string; eventType?: number; loaderId?: string; className?: string
  count: string; totalNanos: string; sentMessages?: string; receivedMessages?: string; nonOkCalls?: string; cancelledCalls?: string
  uncachedSuccess?: string; cacheHits?: string; failures?: string; nestedEvents?: string
}
export interface ProbeDetailsAnalysis { kind: ProbeDetailsKind; generation: string; timeUnit: string; groups: ProbeDetailsGroup[]; truncated: boolean }
function integer(v: unknown, signed = false) {
  if (typeof v !== 'string') throw new Error('Probe details long integers must be decimal strings')
  signed ? exactInteger(v) : exactUnsigned(v)
}
export function validateDetailsStatus(s: ProbeDetailsStatus) {
  if (s.version !== 1 || typeof s.available !== 'boolean') throw new Error('Unsupported probe details status protocol')
  if (s.available) {
    integer(s.payloadDropped)
    for (const lane of [s.grpc, s.classLoading]) {
      if (!lane) throw new Error('Missing probe details lane status')
      for (const k of ['generation', 'lastSequence', 'dropped'] as const) integer(lane[k])
    }
  }
  return s
}
export function validateDetailsEvent(e: ProbeDetailsEvent) {
  integer(e.sequence); integer(e.startNanos, true); integer(e.durationNanos)
  if ('className' in e) for (const k of ['eventId', 'parentEventId', 'loaderId', 'parentLoaderId', 'definingLoaderId'] as const) integer(e[k], k.endsWith('LoaderId') || k === 'loaderId')
  else for (const k of ['callId', 'sentMessages', 'receivedMessages'] as const) integer(e[k])
  return e
}
export function validateDetailsPage(p: ProbeDetailsPage) {
  if (p.version !== 1 || p.timeUnit !== 'ns' || !Array.isArray(p.events)) throw new Error('Unsupported probe details page protocol')
  for (const k of ['generation', 'next', 'dropped', 'payloadDropped'] as const) integer(p[k])
  p.events.forEach(validateDetailsEvent); return p
}
export function validateDetailsAnalysis(a: ProbeDetailsAnalysis) {
  integer(a.generation)
  if (a.timeUnit !== 'ns' || !Array.isArray(a.groups)) throw new Error('Unsupported probe details analysis protocol')
  a.groups.forEach(g => { for (const k of ['count', 'totalNanos', 'sentMessages', 'receivedMessages', 'nonOkCalls', 'cancelledCalls', 'uncachedSuccess', 'cacheHits', 'failures', 'nestedEvents'] as const) if (g[k] !== undefined) integer(g[k]) })
  return a
}
