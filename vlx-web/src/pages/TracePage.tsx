import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import type { TraceLocations } from '../api/types'
import { useSession } from '../components/SessionShell'
import TraceWaterfall from '../components/TraceWaterfall'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount } from '../utils/format'
import { traceCount, traceNanos, uncoveredWallLabel, waitLabel } from '../utils/traceWait'

const SORT_OPTIONS = [
  { value: 'longest', label: 'Longest Span' },
  { value: 'time', label: 'Start Time' },
  { value: 'spans', label: 'Span Count' },
  { value: 'wait', label: 'Measured Wait' },
  { value: 'busy', label: 'Uncovered Wall-Clock (Legacy)' },
]

/**
 * Request Tracing: correlates spans sharing a trace ID across multiple JVM snapshots.
 *
 * Selecting a trace queries which other open sessions also contain that trace ID and
 * provides direct cross-session navigation links.
 */
export default function TracePage() {
  const s = useSession()
  const [sort, setSort] = useQueryState('sort', 'longest')
  const [selected] = useQueryState('trace', '')
  // Selected span ID shared between the waterfall and table, persisted in URL.
  const [spanId] = useQueryState('span', '')
  const traceUrl = (trace: string, span = '') => {
    const query = new URLSearchParams({ sort, trace })
    if (span) query.set('span', span)
    return `/s/${s.id}/trace?${query}`
  }

  const list = useAsync(() => api.traces(s.id, sort), [s.id, sort])
  const detail = useAsync(
    () => (selected ? api.trace(s.id, selected) : Promise.resolve(null)),
    [s.id, selected],
  )
  // Probe calls occurring on this thread during the selected span (inferred by time window, not causal links).
  const spanCalls = useAsync(
    () =>
      selected && spanId ? api.traceSpanCalls(s.id, selected, spanId) : Promise.resolve(null),
    [s.id, selected, spanId],
  )
  const [locations, setLocations] = useState<TraceLocations | null>(null)

  // Always look up cross-session trace locations whenever `selected` changes so deep links
  // arriving via ?trace= from another session also show return links.
  useEffect(() => {
    if (!selected) {
      setLocations(null)
      return
    }
    let alive = true
    setLocations(null)
    api
      .traceLocations(selected)
      .then((found) => alive && setLocations(found))
      .catch(() => alive && setLocations(null))
    return () => {
      alive = false
    }
  }, [selected])

  const data = list.data

  return (
    <div className="page">
      <PageHead
        title="Request Tracing"
        note={data ? `${data.traceCount} traces, ${data.spanCount} spans` : undefined}
      />

      <div className="page-scroll trace-content">
        {/* Keep this notice permanently visible so in-process durations are not mistaken for end-to-end latency. */}
        <div className="notice">
          Durations shown here cover only the spans inside <b>this process</b>, not end-to-end request latency.
          Open the snapshots of upstream or downstream processes to inspect their segments of the same trace.
        </div>

        {/* Measurement completeness is driven by explicit status fields, never inferred from non-zero values. */}
        {data && data.traceCount > 0 && (
          <div className="notice">
            Wait measurements are explicitly marked as Complete, Unmeasured, or Incomplete; a completely measured wait of 0 displays as 0.
            Uninstrumented blocking, I/O, and scheduler waits are outside this measurement scope.
            Uncovered wall-clock time is only provided by the backend when wait measurement is complete, and CPU time is not measured.
            Wait times from parallel or nested spans must not be summed as end-to-end wait; legacy snapshots without completeness metadata display as Unmeasured.
          </div>
        )}

        {data && data.injectFailed > 0 && (
          <div className="notice">
            Trace header injection failed on {traceCount(data.injectFailedExact ?? data.injectFailed)} outbound requests;
            downstream services will start separate traces for those hops (for example, immutable OkHttp or java.net.http requests cannot be mutated in place).
          </div>
        )}

        {data && data.batchShared > 0 && (
          <div className="notice">
            {traceCount(data.batchSharedExact ?? data.batchShared)} spans <b>share a single inbound batch duration</b> with other traces
            (e.g. a single Kafka poll returning messages from multiple traces). Summing their durations will double-count that poll time.
          </div>
        )}

        {data && data.untrackedCalls > 0 && (
          <div className="notice">
            {traceCount(data.untrackedCallsExact ?? data.untrackedCalls)} calls out of{' '}
            {traceCount(data.splitCallsExact ?? data.splitCalls)} were not attributed to any request, usually because work hopped across threads
            without propagating context. Add <code>asynctrace=callsite</code> to <code>-javaagent</code> when recording to propagate async context.
          </div>
        )}

        <div className="toolbar">
          <Field label="Sort By">
            <Select value={sort} onChange={setSort} options={SORT_OPTIONS} />
          </Field>
        </div>

        <StateView
          loading={list.loading}
          error={list.error}
          empty={!list.loading && (!data || data.traceCount === 0)}
          emptyText="No trace data in this snapshot. Enable request tracing with trace=true on -javaagent."
        />
        {data && data.traceCount > 0 && (
            <div className="trace-table-scroll"><table className="tbl">
              <thead>
                <tr>
                  <th>Trace ID</th>
                  <th>Entry</th>
                  <th className="num">Spans</th>
                  <th className="num">Server</th>
                  <th className="num">Client</th>
                  <th className="num">Longest Span</th>
                  <th className="num">Uncovered Wall-Clock</th>
                  <th className="num">Wait Measurement</th>
                </tr>
              </thead>
              <tbody>
                {data.traces.map((t) => (
                  <tr
                    key={t.traceId}
                    className={t.traceId === selected ? 'selected' : undefined}
                  >
                    <td className="mono"><Link to={traceUrl(t.traceId)}>{t.traceId}</Link></td>
                    <td>{t.rootName}</td>
                    <td className="num">{t.spanCount}</td>
                    <td className="num">{t.serverSpans}</td>
                    <td className="num">{t.clientSpans}</td>
                    <td className="num">{traceNanos(t.longestSpanNanosExact ?? t.longestSpanNanos)}</td>
                    <td className="num">{uncoveredWallLabel(t)}</td>
                    <td className="num">
                      {waitLabel(t, t.measuredWaitNanos ?? t.waitNanosExact ?? t.waitNanos)}
                      {(t.waitUnmeasuredSpanCount ?? 0) > 0 && <div className="faint">{t.waitUnmeasuredSpanCount} spans unmeasured</div>}
                      {(t.waitIncompleteSpanCount ?? 0) > 0 && <div className="faint">{t.waitIncompleteSpanCount} spans incomplete</div>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table></div>
        )}

        {selected && (
          <section className="card trace-detail">
            <h3>Trace <span className="mono">{selected}</span></h3>

            {locations && locations.found > 1 && (
              <div className="notice">
                This trace also appears in {locations.found - 1} other open snapshot{locations.found - 1 === 1 ? '' : 's'}:
                {locations.sessions
                  .filter((loc) => loc.sessionId !== s.id)
                  .map((loc) => (
                    <span key={loc.sessionId}>
                      {' '}
                      <Link to={`/s/${loc.sessionId}/trace?trace=${selected}`}>
                        {loc.processName || loc.path} ({loc.spanCount} spans)
                      </Link>
                    </span>
                  ))}
              </div>
            )}
            {locations && locations.found <= 1 && (
              <div className="notice">
                Only this snapshot currently contains this trace. Open the peer process's snapshot to see direct cross-session links here.
              </div>
            )}

            <StateView
              loading={detail.loading}
              error={detail.error}
              empty={!detail.loading && !detail.data}
            />
            {detail.data && (
              <>
                {/* Render the waterfall above the span table so parent-child nesting is immediately clear. */}
                <TraceWaterfall
                  spans={detail.data.spans}
                  selected={spanId}
                  hrefForSpan={(id) => traceUrl(selected, id === spanId ? '' : id)}
                />
                <div className="trace-table-scroll"><table className="tbl">
                  <thead>
                    <tr>
                      <th>Span ID</th>
                      <th>Parent Span</th>
                      <th>Kind</th>
                      <th>Name</th>
                      <th>Thread</th>
                      <th className="num">Duration</th>
                      <th className="num">Uncovered Wall-Clock</th>
                      <th className="num">Wait Measurement</th>
                    </tr>
                  </thead>
                  <tbody>
                    {detail.data.spans.map((row) => (
                      <tr
                        key={row.spanId}
                        className={row.spanId === spanId ? 'selected' : undefined}
                      >
                        <td className="mono"><Link to={traceUrl(selected, row.spanId === spanId ? '' : row.spanId)}>{row.spanId}</Link></td>
                        <td className="mono">
                          {row.parentSpanId === '0000000000000000'
                            ? '(none, local root)'
                            : row.parentIsRemote
                              ? `${row.parentSpanId} (remote process)`
                              : row.parentSpanId}
                        </td>
                        <td>{row.kind === 'server' ? 'Server' : 'Client'}</td>
                        <td>{row.name}</td>
                        <td>{row.threadName}</td>
                        <td className="num">{traceNanos(row.durationNanosExact ?? row.durationNanos)}</td>
                        <td className="num">{uncoveredWallLabel(row)}</td>
                        <td className="num">
                          {waitLabel(row, row.measuredWaitNanos ?? row.waitNanosExact ?? row.waitNanos)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table></div>
              </>
            )}

            {spanId && (
              <>
                <h4>Probe Calls on This Thread During Span</h4>
                {/* Explicitly note that these calls are matched by thread + time window rather than recorded causal edges. */}
                <div className="notice">
                  The calls below are matched by <b>thread and time window</b>, not recorded causal links.
                  Spans do not carry stack traces, so this is the closest available approximation.
                  {spanCalls.data && spanCalls.data.overlappingSpanCount > 0 && (
                    <>
                      {' '}{spanCalls.data.overlappingSpanCount} nested or overlapping spans occurred inside this window,
                      so their calls are included here as well.
                    </>
                  )}
                </div>
                <StateView loading={spanCalls.loading} error={spanCalls.error} />
                {spanCalls.data && spanCalls.data.callCount === 0 && (
                  <div className="notice">
                    No probe calls occurred on this thread during this span. Either no SQL/probe calls ran,
                    or the work executed on a different thread.
                  </div>
                )}
                {spanCalls.data && spanCalls.data.callCount > 0 && (
                  <div className="trace-table-scroll"><table className="tbl">
                    <thead>
                      <tr>
                        <th className="num">Time</th>
                        <th className="num">Duration</th>
                        <th>Probe</th>
                        <th>Description</th>
                      </tr>
                    </thead>
                    <tbody>
                      {spanCalls.data.calls.map((call) => (
                        <tr key={call.id}>
                          <td className="num">{traceNanos(call.timeNanosExact ?? call.timeNanos)}</td>
                          <td className="num">{traceNanos(call.durationNanosExact ?? call.durationNanos)}</td>
                          <td>
                            {call.probeName}
                            {call.threw && <span className="chip danger"> Threw</span>}
                          </td>
                          <td>
                            {/* Link to the Probes page to inspect the full stack trace of this call. */}
                            <Link
                              to={`/s/${s.id}/probes?view=events&event=${call.id}`}
                              title={call.payload}
                            >
                              {call.payload}
                            </Link>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table></div>
                )}
                {spanCalls.data && spanCalls.data.callCount > spanCalls.data.calls.length && (
                  <div className="faint">
                    Showing first {formatCount(spanCalls.data.calls.length)} of{' '}
                    {formatCount(spanCalls.data.callCount)} calls
                  </div>
                )}
              </>
            )}
          </section>
        )}
      </div>
    </div>
  )
}
