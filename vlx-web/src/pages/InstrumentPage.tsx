import { useMemo } from 'react'
import { api } from '../api/client'
import ViewFilterBar from '../components/ViewFilterBar'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useMethodFilters } from '../components/methodFilters'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatPercent, formatValue, shortenMethod } from '../utils/format'
import { AGGREGATION_OPTIONS } from './CallTreePage'

const VIEW_OPTIONS = [
  { value: 'methods', label: 'Methods' },
  { value: 'tuning', label: 'Scope Tuning' },
]

/**
 * Instrumentation recording view.
 *
 * Kept separate from the CPU sampling views because their counts have different meanings:
 * sampling counts represent sample hits (estimates), whereas instrumentation counts are
 * exact invocation counts recorded on method entry/exit. Keeping them separate with an
 * always-visible banner avoids confusing estimated and exact metrics.
 */
export default function InstrumentPage() {
  const s = useSession()
  const [view, setView] = useQueryState('view', 'methods')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [viewFilter] = useQueryState('view2', '')
  const [filters] = useMethodFilters(s.id)

  // Fetch both views eagerly; the tuning payload is tiny, so loading both avoids a delay
  // when toggling between Methods and Scope Tuning.
  const methods = useAsync(
    () => api.instrumentHotspots(s.id, { aggregation, filters, view: viewFilter }),
    [s.id, aggregation, filters, viewFilter],
  )
  const tuning = useAsync(() => api.instrumentTuning(s.id), [s.id])

  const total = methods.data?.totalWeight ?? 1
  const totalCalls = useMemo(
    () => (methods.data?.hotspots ?? []).reduce((sum, h) => sum + h.count, 0),
    [methods.data],
  )

  return (
    <div className="page">
      <PageHead
        title="Instrumentation"
        note={
          view === 'methods' && methods.data
            ? `${methods.data.hotspots.length} methods, ${formatCount(totalCalls)} total invocations`
            : undefined
        }
      />

      {/* Intentionally non-dismissible: readers always need to know how these counts
          differ from sampled counts on the CPU pages. */}
      <div className="notice">
        Invocation counts on this page are <b>exact counts</b> recorded on method entry and exit;
        counts on the CPU sampling pages are sample hits and represent estimates. Do not combine them.
      </div>

      <div className="toolbar">
        <Field label="View">
          <Select value={view} onChange={setView} options={VIEW_OPTIONS} />
        </Field>
        {view === 'methods' && (
          <>
            <Field label="Aggregation">
              <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
            </Field>
            <ViewFilterBar sessionId={s.id} filters={filters} />
          </>
        )}
      </div>

      <div className="page-scroll">
        {view === 'methods' && (
          <>
            <StateView loading={methods.loading} error={methods.error} />
            {methods.data && (
              <div className="table-scroll" tabIndex={0} role="region" aria-label="Instrumented methods table">
              <table className="tbl">
                <thead>
                  <tr>
                    <th>Method</th>
                    <th className="num" style={{ width: 110 }}>
                      Invocations
                    </th>
                    <th className="num" style={{ width: 110 }}>
                      Self Time
                    </th>
                    <th style={{ width: 150 }}>Share</th>
                    <th className="num" style={{ width: 110 }}>
                      Total
                    </th>
                    <th className="num" style={{ width: 100 }}>
                      Avg / Call
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {methods.data.hotspots.map((h) => (
                    <tr key={h.methodId}>
                      <td title={h.name}>
                        {shortenMethod(h.name)}
                        <span className="mcls">{h.cls}</span>
                      </td>
                      <td className="num">{formatCount(h.count)}</td>
                      <td className="num">{formatValue(h.self, 'nanos')}</td>
                      <td className="barcell">
                        <span
                          className="barfill"
                          style={{ width: `${Math.min(100, (h.self / total) * 100)}%` }}
                        />
                        <span className="barlabel">{formatPercent(h.self, total)}</span>
                      </td>
                      <td className="num dim">{formatValue(h.total, 'nanos')}</td>
                      <td className="num dim">
                        {h.count > 0 ? formatValue(Math.round(h.self / h.count), 'nanos') : '—'}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              </div>
            )}
          </>
        )}

        {view === 'tuning' && (
          <>
            <StateView loading={tuning.loading} error={tuning.error} />
            {tuning.data && !tuning.data.usable && (
              <div className="notice">
                This snapshot does not contain measured per-call overhead, so tuning advice is
                unavailable. That figure is calibrated by the agent at startup; guessing it could
                recommend excluding genuine hot spots, which is worse than offering no advice.
              </div>
            )}
            {tuning.data && tuning.data.usable && (
              <>
                <div className="notice">
                  Measured overhead is {tuning.data.nanosPerCall.toFixed(1)} ns per call. Across{' '}
                  {formatCount(tuning.data.totalInvocations)} recorded invocations, instrumentation
                  itself spent {formatValue(tuning.data.totalOverheadNanos, 'nanos')}, accounting for{' '}
                  {(tuning.data.overheadShare * 100).toFixed(0)}% of (self time + instrumentation
                  overhead).
                </div>
                {tuning.data.advice.length === 0 ? (
                  <p className="faint">No classes need narrowing; the current instrumentation scope looks well-tuned.</p>
                ) : (
                  <>
                    <div className="table-scroll" tabIndex={0} role="region" aria-label="Scope tuning advice table">
                    <table className="tbl">
                      <thead>
                        <tr>
                          <th>Class (Hottest Method)</th>
                          <th className="num" style={{ width: 110 }}>
                            Invocations
                          </th>
                          <th className="num" style={{ width: 110 }}>
                            Self Time
                          </th>
                          <th className="num" style={{ width: 110 }}>
                            Overhead
                          </th>
                          <th className="num" style={{ width: 90 }}>
                            Overhead %
                          </th>
                        </tr>
                      </thead>
                      <tbody>
                        {tuning.data.advice.map((a) => (
                          <tr key={a.className}>
                            <td title={a.className}>
                              {a.className}
                              <span className="mcls">{a.hottestMethod}</span>
                            </td>
                            <td className="num">{formatCount(a.invocations)}</td>
                            <td className="num dim">{formatValue(a.selfNanos, 'nanos')}</td>
                            <td className="num">{formatValue(a.overheadNanos, 'nanos')}</td>
                            <td className="num">{(a.overheadShare * 100).toFixed(0)}%</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                    </div>
                    <p style={{ marginTop: 12 }}>Add this option to the agent arguments:</p>
                    <pre
                      style={{
                        fontFamily: 'var(--mono)',
                        fontSize: 12,
                        background: 'var(--bg-panel)',
                        padding: '8px 10px',
                        borderRadius: 4,
                        overflowX: 'auto',
                      }}
                    >
                      instrfilter={tuning.data.suggestedFilter}
                    </pre>
                  </>
                )}
              </>
            )}
          </>
        )}
      </div>
    </div>
  )
}
