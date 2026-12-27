import { Fragment, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import type { MethodOutlier, OutlierReport } from '../api/types'
import SamplingQualityBar from '../components/SamplingQualityBar'
import ViewFilterBar from '../components/ViewFilterBar'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useMethodFilters } from '../components/methodFilters'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatNanos, shortenMethod } from '../utils/format'
import { AGGREGATION_OPTIONS, THREAD_STATE_OPTIONS } from './CallTreePage'

/**
 * Outliers: find methods that are usually fast but occasionally stall.
 *
 * Every duration on this page is estimated from sampling, so the methodology and caveats
 * must be visible by default at the top of the page. Presenting estimates as exact latencies
 * can mislead users—for example, an apparent 800 ms maximum might be 100 back-to-back calls
 * in a tight loop merged into a single episode.
 */
export default function OutliersPage() {
  const s = useSession()
  const [threadState, setThreadState] = useQueryState('threadState', 'runnable')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [view] = useQueryState('view', '')
  const [viewMode] = useQueryState('viewMode', 'contains')
  const [filters] = useMethodFilters(s.id)
  const [openHow, setOpenHow] = useState(false)
  const [openKey, setOpenKey] = useQueryState('open', '')

  const { data, loading, error, elapsedMs } = useAsync(
    () => api.cpuOutliers(s.id, { threadState, aggregation, filters, view, viewMode, limit: 300 }),
    [s.id, threadState, aggregation, filters, view, viewMode],
  )

  return (
    <div className="page">
      <PageHead
        title="Outliers"
        note={
          data
            ? `${formatCount(data.methods.length)} methods, ${formatCount(data.totalEpisodes)} estimated episodes · loaded in ${elapsedMs.toFixed(0)}ms`
            : undefined
        }
      />
      <SamplingQualityBar sessionId={s.id} />

      <div className="quality">
        <div className="quality-line">
          <span className="chip warn">Estimated Durations</span>
          <span className="quality-text">
            CPU data comes from sampling, which does not record exact invocation counts. Durations here are estimated by
            treating consecutive samples of a method on the same thread as one episode, with a resolution of one sampling interval
            {data && data.intervalNanos > 0 ? ` (${formatNanos(data.intervalNanos)} in this snapshot)` : ''}.
          </span>
          <span className="spacer" />
          <button className="btn ghost" onClick={() => setOpenHow(!openHow)}>
            {openHow ? 'Hide Details' : 'How This Is Computed'}
          </button>
        </div>
        {openHow && <HowItWorks data={data} />}
      </div>

      <div className="toolbar">
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Aggregation">
          <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
        </Field>
        <ViewFilterBar sessionId={s.id} filters={filters} />
      </div>

      <div className="page-scroll">
        <StateView
          loading={loading}
          error={error}
          empty={!!data && data.methods.length === 0}
          emptyText="No methods match the current filters. Try clearing the view filter or switching Thread State to All."
        />
        {data && data.methods.length > 0 && (
          <table className="tbl">
            <thead>
              <tr>
                <th>Method</th>
                <th className="num" style={{ width: 90 }} title="(Max - Mean) / Mean">
                  Outlier Factor
                </th>
                <th className="num" style={{ width: 100 }}>
                  Max
                </th>
                <th className="num" style={{ width: 100 }}>
                  Mean
                </th>
                <th className="num" style={{ width: 100 }}>
                  Min
                </th>
                <th className="num" style={{ width: 80 }}>
                  Episodes
                </th>
                <th style={{ width: 150 }} title="Each bucket covers twice the duration of the previous one (shorter on the left, longer on the right)">
                  Duration Distribution
                </th>
                <th className="num" style={{ width: 100 }}>
                  Total
                </th>
              </tr>
            </thead>
            <tbody>
              {data.methods.map((m) => {
                const open = openKey === String(m.key)
                return (
                <Fragment key={m.key}>
                <tr
                  className={open ? 'selected' : undefined}
                  style={{ cursor: 'pointer' }}
                  onClick={() => setOpenKey(open ? '' : String(m.key))}
                >
                  <td title={m.name}>
                    {shortenMethod(m.name)}
                    <span className="mcls">{m.cls}</span>
                  </td>
                  <td className="num" style={{ color: factorColor(m.factor) }}>
                    {m.episodes < 2 ? '—' : m.factor.toFixed(2)}
                  </td>
                  <td className="num">{formatNanos(m.max)}</td>
                  <td className="num dim">{formatNanos(m.mean)}</td>
                  <td className="num dim">{formatNanos(m.min)}</td>
                  <td className="num dim">{formatCount(m.episodes)}</td>
                  <td>
                    <Histogram row={m} interval={data.intervalNanos} />
                  </td>
                  <td className="num dim">{formatNanos(m.total)}</td>
                </tr>
                {open && (
                  <tr>
                    <td colSpan={8} style={{ background: 'var(--bg-panel)', whiteSpace: 'normal' }}>
                      <OutlierDetail
                        row={m}
                        report={data}
                        sessionId={s.id}
                        threadState={threadState}
                        aggregation={aggregation}
                      />
                    </td>
                  </tr>
                )}
                </Fragment>
                )
              })}
            </tbody>
          </table>
        )}
      </div>
    </div>
  )
}

/**
 * Expanded row details: per-bucket episode counts and links to continue investigation.
 *
 * Sampling can flag that a method occasionally stalls, but cannot isolate an individual
 * invocation boundary. The links lead to Hot Spots (callers) and Call Tree (call paths).
 */
function OutlierDetail({
  row,
  report,
  sessionId,
  threadState,
  aggregation,
}: {
  row: MethodOutlier
  report: OutlierReport
  sessionId: string
  threadState: string
  aggregation: string
}) {
  const buckets = row.histogram
    .map((count, i) => ({ count, from: report.intervalNanos * 2 ** i }))
    .filter((b) => b.count > 0)
  const max = Math.max(1, ...buckets.map((b) => b.count))
  const base = `/s/${sessionId}/cpu`
  const carry = `threadState=${threadState}&aggregation=${aggregation}`

  return (
    <div style={{ padding: '8px 4px 12px' }}>
      <div className="faint" style={{ marginBottom: 6 }}>
        Episode duration distribution (each bucket is twice as wide as the previous one)
      </div>
      <table className="tbl" style={{ width: 'auto', minWidth: 420, marginBottom: 12 }}>
        <tbody>
          {buckets.map((b) => (
            <tr key={b.from}>
              <td className="num dim" style={{ width: 170 }}>
                {formatNanos(b.from)} to {formatNanos(b.from * 2)}
              </td>
              <td className="num" style={{ width: 70 }}>
                {formatCount(b.count)}
              </td>
              <td className="barcell" style={{ width: 200 }}>
                <span className="barfill" style={{ width: `${(b.count / max) * 100}%` }} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="links" style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
        <Link className="btn" to={`${base}/hotspots?method=${row.key}&${carry}`}>
          Show Callers in Hot Spots
        </Link>
        <Link
          className="btn"
          to={`${base}/tree?view=${encodeURIComponent(row.name)}&viewMode=contains&${carry}`}
        >
          Locate in Call Tree
        </Link>
      </div>
      <p className="faint" style={{ margin: '10px 0 0', maxWidth: 680 }}>
        Sampling cannot pinpoint which individual invocation stalled. Use instrumentation or the Call Tracer
        to measure exact single-call latency for this method.
      </p>
    </div>
  )
}

/** Higher outlier factors warrant closer inspection: >= 2 amber, >= 10 red. */
function factorColor(factor: number): string {
  if (factor >= 10) return 'var(--danger)'
  if (factor >= 2) return 'var(--warn)'
  return 'var(--fg)'
}

/** 16-bucket log-scaled mini histogram; each bucket doubles the duration range of the previous one. */
function Histogram({ row, interval }: { row: MethodOutlier; interval: number }) {
  const max = Math.max(1, ...row.histogram)
  return (
    <span style={{ display: 'inline-flex', alignItems: 'flex-end', gap: 1, height: 16 }}>
      {row.histogram.map((count, i) => {
        const h = count === 0 ? 0 : Math.max(2, Math.round((Math.log2(count + 1) / Math.log2(max + 1)) * 16))
        const from = interval * 2 ** i
        return (
          <span
            key={i}
            title={
              count === 0
                ? `${formatNanos(from)} to ${formatNanos(from * 2)}: 0`
                : `${formatNanos(from)} to ${formatNanos(from * 2)}: ${count}`
            }
            style={{
              width: 7,
              height: Math.max(1, h),
              background: count === 0 ? 'var(--line)' : 'var(--bar)',
              display: 'inline-block',
            }}
          />
        )
      })}
    </span>
  )
}

/** Methodology and limitations: clearly explain what these numbers can and cannot answer. */
function HowItWorks({ data }: { data: OutlierReport | null }) {
  return (
    <div className="quality-advice">
      <p>
        Sampling captures periodic stack snapshots of threads without emitting method entry or exit events.
        To estimate outliers, consecutive samples where a method appears on the same thread are grouped into
        a single episode whose estimated duration is the sum of those sample weights; when the method disappears
        from the stack and later reappears, a new episode begins. Gaps between consecutive samples that exceed
        the threshold
        {data && data.gapNanos > 0 ? ` (${formatNanos(data.gapNanos)})` : ''}
        {' '}break the episode so off-CPU gaps are not counted as one long stall.
      </p>
      <p>Three limitations follow from this model:</p>
      <ul>
        <li>
          <b>Calls shorter than the sampling interval are rarely captured.</b>
          {data && data.intervalNanos > 0 ? ` With an interval of ${formatNanos(data.intervalNanos)},` : ''}
          {' '}a 1 µs method called 10,000 times may only be sampled once and appear with a single episode or not at all.
        </li>
        <li>
          <b>Back-to-back calls in a loop merge into one episode.</b> If no other method separates consecutive
          calls between samples, sampling sees the method continuously on the stack and cannot tell one slow call
          apart from a hundred fast calls.
        </li>
        <li>
          <b>Durations reflect CPU time by default, not wall-clock time.</b> Only runnable samples are included
          by default, excluding lock wait and I/O wait. Switch Thread State to "All" for an estimate closer to wall-clock time.
        </li>
      </ul>
      <p>
        Use this table as a lead: inspect top-ranked methods in the Call Tree, and confirm exact latency spikes
        with instrumentation or the Call Tracer.
      </p>
    </div>
  )
}
