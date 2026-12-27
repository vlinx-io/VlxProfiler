import type { CallTracerDetail, CallTracerEvent, CallTracerPage, CallTracerStatus } from './types'
import { exactUnsigned } from '../utils/exactInteger'

function integerString(value: unknown) {
  if (typeof value !== 'string') throw new Error('Call Tracer integer protocol mismatch: long integers must be decimal strings')
  exactUnsigned(value)
}
function event(e: CallTracerEvent) {
  for (const k of ['sequence', 'timeNanos', 'callId', 'parentCallId', 'threadId'] as const) integerString(e[k])
  for (const k of ['pairedSequence', 'durationNanos'] as const) if (e[k] !== null) integerString(e[k])
  if (!Number.isSafeInteger(e.methodId) || !Number.isSafeInteger(e.depth) || !['enter', 'exit'].includes(e.kind)) throw new Error('Call Tracer event protocol mismatch')
}
export function validateTracerStatus(s: CallTracerStatus) {
  if (s.version !== 1 || typeof s.available !== 'boolean') throw new Error('Unsupported Call Tracer status protocol')
  if (s.invalidFrames !== undefined) integerString(s.invalidFrames)
  if (s.available) {
    for (const k of ['generation', 'lastSequence', 'dropped', 'depthDropped', 'firstDroppedSequence', 'failures'] as const) integerString(s[k])
    for (const k of ['maxEvents', 'maxBytes', 'maxDepth', 'maxThreads', 'eventCount'] as const) if (!Number.isSafeInteger(s[k])) throw new Error('Call Tracer capacity protocol mismatch')
    if (!Array.isArray(s.methods) || !Array.isArray(s.threads)) throw new Error('Call Tracer missing methods or threads directory')
    s.threads.forEach(t => integerString(t.id))
  }
  return s
}
export function validateTracerPage(p: CallTracerPage) {
  if (p.version !== 1 || p.timeUnit !== 'ns' || !Array.isArray(p.events)) throw new Error('Unsupported Call Tracer events protocol')
  for (const k of ['generation', 'next', 'dropped', 'firstDroppedSequence'] as const) integerString(p[k])
  if (p.windowSequence !== undefined) integerString(p.windowSequence)
  p.events.forEach(event)
  return p
}
export function validateTracerDetail(d: CallTracerDetail) {
  event(d); integerString(d.generation)
  for (const k of ['previous', 'next', 'previousInThread', 'nextInThread'] as const) if (d[k] !== null) integerString(d[k])
  d.stack.forEach(event)
  return d
}
