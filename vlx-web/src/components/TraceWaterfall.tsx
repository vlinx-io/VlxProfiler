import { useMemo } from 'react'
import { Link } from 'react-router-dom'
import type { TraceSpan } from '../api/types'
import { exactInteger, exactUnsigned, plotFraction } from '../utils/exactInteger'
import { traceNanos, waitLabel } from '../utils/traceWait'

/** Complete measurements display wait proportions; unmeasured or incomplete spans do not derive wall-time deltas. */
const BUSY_COLOR = '#4caf6d'
const WAIT_COLOR = '#e0b341'
const UNKNOWN_COLOR = '#7e8791'

const ROOT_PARENT = '0000000000000000'

interface Row {
  span: TraceSpan
  depth: number
}

interface Props {
  spans: TraceSpan[]
  selected: string
  hrefForSpan: (spanId: string) => string
}

/**
 * Waterfall chart for a single request trace: one horizontal bar per span, indented by
 * parent-child hierarchy and aligned on the timeline.
 *
 * <p>Complements the flat span table by making nesting and concurrency immediately visible
 * without having to mentally reconstruct parent-child relationships from hex `parentSpanId`s.
 *
 * <p>Two caveats are stated explicitly in the chart legend:
 *
 * <p>1. **Each bar covers only the local-process portion of the span.** Upstream or downstream
 * work in other processes is not part of this snapshot, so the longest bar is not the end-to-end
 * duration. Spans whose parent lives in another process are labeled accordingly rather than
 * synthesizing placeholder bars.
 *
 * <p>2. **The wait portion drawn on the right represents proportion only, not when waiting occurred.**
 * The snapshot records total wait time per span, not its exact sub-intervals.
 */
export default function TraceWaterfall({ spans, selected, hrefForSpan }: Props) {
  const { rows, start, span: totalSpan, error } = useMemo(() => {
    try { return { ...build(spans), error: false } }
    catch { return { rows: [], start: 0n, span: 1n, error: true } }
  }, [spans])

  if (error) {
    return (
      <div className="notice error">
        Legacy timestamp fields exceed the safe integer range, so the waterfall cannot be rendered accurately.
        Use a backend that provides exact timestamp fields; the UI does not reconstruct lost precision.
      </div>
    )
  }

  if (rows.length === 0) {
    return null
  }

  const percent = (n: bigint) => Number(n * 1_000_000n / totalSpan) / 10_000

  return (
    <div className="waterfall">
      <div className="legend" style={{ paddingLeft: 0 }}>
        <span>
          <i style={{ background: BUSY_COLOR }} />
          Wall time not covered by measured wait
        </span>
        <span>
          <i style={{ background: WAIT_COLOR }} />
          Measured wait
        </span>
        <span><i style={{ background: UNKNOWN_COLOR }} />Unmeasured or incomplete</span>
        <span className="spacer" />
        <span className="faint">
          Bars reflect only this process (not end-to-end duration); the right-side wait segment shows proportion only,
          not when waiting occurred
        </span>
      </div>

      {rows.map(({ span, depth }) => {
        const duration = exactUnsigned(span.durationNanosExact ?? span.durationNanos)
        const left = percent(exactInteger(span.startNanosExact ?? span.startNanos) - start)
        const width = Math.max(percent(duration), 0.4)
        const complete = span.waitMeasured === true && span.waitComplete === true && span.uncoveredWallNanos != null
        const waitRatio = span.waitMeasured === true && duration > 0n ? plotFraction(span.measuredWaitNanos ?? span.waitNanosExact ?? span.waitNanos, '0', duration.toString()) : 0
        return (
          <Link
            key={span.spanId}
            className={`wf-row${span.spanId === selected ? ' selected' : ''}`}
            to={hrefForSpan(span.spanId)}
            title={`${span.name}  ${traceNanos(span.durationNanosExact ?? span.durationNanos)} · Wait: ${waitLabel(span, span.measuredWaitNanos ?? span.waitNanosExact ?? span.waitNanos)} · CPU time unmeasured`}
          >
            <div className="wf-name" style={{ paddingLeft: 8 + depth * 14 }}>
              <span className={span.kind === 'server' ? 'chip' : 'chip dim'}>
                {span.kind === 'server' ? 'Server' : 'Client'}
              </span>{' '}
              {span.name}
              {span.parentIsRemote && (
                <span className="faint" title={`Parent span ID: ${span.parentSpanId}`}>
                  {'  '}Parent in remote process
                </span>
              )}
            </div>
            <div className="wf-track">
              <div className="wf-bar" style={{ left: `${left}%`, width: `${width}%` }}>
                <span
                  className="wf-busy"
                  style={{ width: `${(1 - waitRatio) * 100}%`, background: complete ? BUSY_COLOR : UNKNOWN_COLOR }}
                />
                {waitRatio > 0 && (
                  <span
                    className="wf-wait"
                    style={{ width: `${waitRatio * 100}%`, background: WAIT_COLOR }}
                  />
                )}
              </div>
            </div>
            <div className="wf-num">{traceNanos(span.durationNanosExact ?? span.durationNanos)}</div>
          </Link>
        )
      })}
    </div>
  )
}

/**
 * Organizes spans into a forest, flattens them into rows, and computes timeline start and span.
 *
 * <p>A span is treated as a local root whenever its parent is absent from this snapshot
 * (either because the parent ran in another process or because the snapshot was truncated),
 * ensuring every span in the table also appears in the waterfall.
 */
function build(spans: TraceSpan[]): { rows: Row[]; start: bigint; span: bigint } {
  if (spans.length === 0) {
    return { rows: [], start: 0n, span: 1n }
  }
  const byId = new Map<string, TraceSpan>()
  for (const s of spans) byId.set(s.spanId, s)

  const children = new Map<string, TraceSpan[]>()
  const roots: TraceSpan[] = []
  for (const s of spans) {
    const parent = s.parentSpanId !== ROOT_PARENT && byId.has(s.parentSpanId) ? s.parentSpanId : null
    if (parent === null) {
      roots.push(s)
    } else {
      const list = children.get(parent)
      if (list) list.push(s)
      else children.set(parent, [s])
    }
  }

  const startOf = (s: TraceSpan) => exactInteger(s.startNanosExact ?? s.startNanos)
  const byStart = (a: TraceSpan, b: TraceSpan) => startOf(a) < startOf(b) ? -1 : startOf(a) > startOf(b) ? 1 : 0
  roots.sort(byStart)
  for (const list of children.values()) list.sort(byStart)

  const rows: Row[] = []
  const walk = (s: TraceSpan, depth: number) => {
    rows.push({ span: s, depth })
    for (const child of children.get(s.spanId) ?? []) walk(child, depth + 1)
  }
  for (const root of roots) walk(root, 0)

  let start = startOf(spans[0])
  let end = start
  for (const s of spans) {
    if (s.waitMeasured === true) exactUnsigned(s.measuredWaitNanos ?? s.waitNanosExact ?? s.waitNanos)
    const from = startOf(s), to = from + exactUnsigned(s.durationNanosExact ?? s.durationNanos)
    if (from < start) start = from
    if (to > end) end = to
  }
  // Guard against a zero span when all spans are instantaneous to avoid division by zero.
  return { rows, start, span: end > start ? end - start : 1n }
}
