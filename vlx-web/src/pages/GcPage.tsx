import { api } from '../api/client'
import type { GcEvent } from '../api/types'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { formatBytes, formatCount, formatNanos } from '../utils/format'

/**
 * GC Activity: individual pause events.
 *
 * This differs from the "Cumulative GC Time" telemetry series. That curve only increases
 * and answers "how much time has been spent paused so far"; this view answers "which pause
 * was the longest and what the heap looked like then." Investigating occasional latency
 * spikes requires the latter -- a single 200ms pause is barely visible as a small step on
 * a cumulative curve.
 *
 * Pause timestamps and durations come from JVMTI GC callbacks with nanosecond precision;
 * collector names, causes, and pre/post heap usage come from GC notifications forwarded
 * from Java. Both streams are matched by timestamp, so the page shows how many events
 * were paired.
 */
export default function GcPage() {
  const s = useSession()
  const { data, loading, error, elapsedMs } = useAsync(() => api.gc(s.id), [s.id])

  const events = data?.events ?? []
  const maxPause = Math.max(1, data?.maxPauseNanos ?? 1)

  const columns: Column<GcEvent>[] = [
    { key: 'time', title: 'Time', width: 100, align: 'right', render: (e) => formatNanos(e.timeNanos) },
    {
      key: 'dur',
      title: 'Pause',
      width: 150,
      align: 'right',
      render: (e) => formatNanos(e.durationNanos),
      bar: (e) => e.durationNanos / maxPause,
    },
    {
      key: 'collector',
      title: 'Collector',
      width: 200,
      // Unmatched pauses have no collector name. Show an explicit label instead of leaving
      // the cell blank so readers do not mistake it for a rendering bug.
      render: (e) =>
        e.collectorName ? (
          <span>
            {e.collectorName}
            {e.full && <span className="dim"> · Full</span>}
          </span>
        ) : (
          <span className="faint">Unmatched</span>
        ),
    },
    { key: 'cause', title: 'Cause', width: 200, render: (e) => e.cause || <span className="faint">—</span> },
    {
      key: 'heap',
      title: 'Heap: Before → After',
      render: (e) =>
        e.heapUsedBefore > 0 ? (
          <span>
            {formatBytes(e.heapUsedBefore)} → {formatBytes(e.heapUsedAfter)}
            <span className="dim"> · reclaimed {formatBytes(e.reclaimedBytes)}</span>
          </span>
        ) : (
          <span className="faint">—</span>
        ),
    },
  ]

  const note = data
    ? `${formatCount(data.count)} pauses, total ${formatNanos(data.totalPauseNanos)}, longest ${formatNanos(data.maxPauseNanos)} · fetch ${elapsedMs.toFixed(0)}ms`
    : undefined

  return (
    <div className="page">
      <PageHead title="GC Activity" note={note} />

      <StateView loading={loading} error={error} empty={!!data && data.count === 0} emptyText="No GC events recorded in this snapshot" />

      {data && data.count > 0 && data.named < data.count && (
        <div className="notice">
          {formatCount(data.count - data.named)} pauses have no collector name. Collector names, causes,
          and heap usage come from GC notifications forwarded by the Java agent, which requires{' '}
          <code>-javaagent:vlx-agent.jar</code>. With only <code>-agentpath</code>, pause timestamps
          and durations remain accurate, but those details are unavailable.
        </div>
      )}

      {data && data.detailUnmatched > 0 && (
        <div className="notice">
          {formatCount(data.detailUnmatched)} additional GC detail records had no matching pause.
          This is expected: JVMTI only emits callbacks for stop-the-world pauses, whereas GC
          notifications fire for every collection, including concurrent phases.
        </div>
      )}

      {data && data.count > 0 && (
        <>
          <div className="section-title" style={{ marginTop: 0 }}>
            By Collector
          </div>
          <table className="tbl">
            <thead>
              <tr>
                <th>Collector</th>
                <th style={{ textAlign: 'right' }}>Count</th>
                <th style={{ textAlign: 'right' }}>Total Pause</th>
                <th style={{ textAlign: 'right' }}>Max Pause</th>
              </tr>
            </thead>
            <tbody>
              {data.collectors.map((c) => (
                <tr key={c.name}>
                  <td>{c.name}</td>
                  <td style={{ textAlign: 'right' }}>{formatCount(c.count)}</td>
                  <td style={{ textAlign: 'right' }}>{formatNanos(c.totalPauseNanos)}</td>
                  <td style={{ textAlign: 'right' }}>{formatNanos(c.maxPauseNanos)}</td>
                </tr>
              ))}
            </tbody>
          </table>

          {data.causes.length > 0 && (
            <>
              <div className="section-title">By Cause</div>
              <table className="tbl">
                <tbody>
                  {data.causes.map((c) => (
                    <tr key={c.cause}>
                      <td>{c.cause}</td>
                      <td style={{ textAlign: 'right' }}>{formatCount(c.count)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </>
          )}

          <div className="section-title">Individual Pauses</div>
          <VirtualTable rows={events} columns={columns} rowKey={(_row, i) => i} />
        </>
      )}
    </div>
  )
}
