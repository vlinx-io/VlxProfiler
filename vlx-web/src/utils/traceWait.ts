import type { TraceWaitMeasurement } from '../api/types'
import { formatExactCount, formatExactNanos } from './exactInteger'

/** Legacy numeric values cannot prove a measurement occurred, and unsafe JS numbers cannot recover lost precision. */
export function traceNanos(value: unknown): string {
  try { return formatExactNanos(value) } catch { return 'Precision unavailable' }
}
export function traceCount(value: unknown): string {
  try { return formatExactCount(value) } catch { return 'Precision unavailable' }
}
export function waitLabel(m: TraceWaitMeasurement, value: unknown) {
  if (m.waitMeasured !== true) return 'Not measured'
  return m.waitComplete === true ? `${traceNanos(value)} · complete` : `${traceNanos(value)} · incomplete`
}
export function uncoveredWallLabel(m: TraceWaitMeasurement) {
  return m.waitMeasured === true && m.waitComplete === true && m.uncoveredWallNanos != null ? traceNanos(m.uncoveredWallNanos) : 'Unavailable'
}
