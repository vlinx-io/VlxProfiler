import { useMemo } from 'react'
import { api } from '../api/client'
import type { LockGraph as LockGraphData, MonitorEvent, MonitorRecorded, MonitorStatRow } from '../api/types'
import LockGraph, { LockGraphLegend } from '../components/LockGraph'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { CompareStyles } from '../components/DiffBar'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatNanos, shortenMethod } from '../utils/format'

const VIEW_OPTIONS = [
  { value: 'events', label: 'Contention Events' },
  { value: 'monitor', label: 'By Monitor' },
  { value: 'class', label: 'By Monitor Class' },
  { value: 'thread', label: 'By Thread' },
  { value: 'graph', label: 'Lock History Graph' },
  { value: 'deadlock', label: 'Deadlocks' },
]

/** Time windows available for the lock history graph. Options other than "Full" slice relative to the recording duration. */
const RANGE_OPTIONS = [
  { value: 'all', label: 'Full' },
  { value: 'first', label: 'First Half' },
  { value: 'second', label: 'Second Half' },
  { value: 'tail', label: 'Last Second' },
]

const KIND_OPTIONS = [
  { value: 'all', label: 'All' },
  { value: 'blocked', label: 'Blocked' },
  { value: 'waited', label: 'Waited' },
]

export default function MonitorsPage() {
  const s = useSession()
  const [view, setView] = useQueryState('view', 'events')
  const [kind, setKind] = useQueryState('kind', 'all')
  const [range, setRange] = useQueryState('range', 'all')

  const events = useAsync(() => api.monitorEvents(s.id, { kind }), [s.id, kind])
  const stats = useAsync(() => api.monitorStats(s.id), [s.id])
  const window = rangeOf(range, s.durationNanos)
  // Fetch the lock graph only when viewing it; scanning all lock events can be expensive on large recordings.
  const graph = useAsync(
    () => (view === 'graph' ? api.monitorGraph(s.id, window) : Promise.resolve(null)),
    [s.id, view, window.from, window.to],
  )

  const recorded: MonitorRecorded | undefined = events.data?.recorded ?? stats.data?.recorded
  const rows = events.data?.events ?? []
  const maxDur = useMemo(() => rows.reduce((m, e) => Math.max(m, e.durationNanos), 1), [rows])

  const eventColumns: Column<MonitorEvent>[] = useMemo(() => {
    const cols: Column<MonitorEvent>[] = [
      { key: 'time', title: 'Time', width: 92, align: 'right', render: (e) => formatNanos(e.timeNanos) },
      { key: 'kind', title: 'Type', width: 88, render: (e) => (e.kind === 'blocked' ? 'Blocked' : 'Waited') },
      { key: 'thread', title: 'Thread', width: 180, render: (e) => e.threadName || `#${e.threadId}` },
      {
        key: 'monitor',
        title: 'Monitor',
        width: 200,
        render: (e) => (
          <span
            title={
              e.monitorIdentity
                ? `${e.monitorClass}\nThe number after # is the monitor identity (${e.monitorIdentity}), which identifies the same monitor within one run; it is not a heap object ID.`
                : `${e.monitorClass}\nThis snapshot did not record monitor identity.`
            }
          >
            {e.monitorClass}
            {e.monitorIdentity ? `#${e.monitorIdentity}` : ''}
          </span>
        ),
      },
      { key: 'stack', title: 'Blocked At', render: (e) => <span title={e.stackTop}>{shortenMethod(e.stackTop)}</span> },
    ]
    // Omit columns for fields not recorded in the snapshot instead of showing misleading zeros or "unknown".
    if (recorded?.duration) {
      cols.splice(1, 0, {
        key: 'dur',
        title: 'Duration',
        width: 150,
        render: (e) => formatNanos(e.durationNanos),
        bar: (e) => e.durationNanos / maxDur,
      })
    }
    if (recorded?.owner) {
      cols.splice(cols.length - 1, 0, {
        key: 'owner',
        title: 'Owner',
        width: 180,
        // Never display -1 as "#-1": -1 means no owner was recorded (e.g., waited events have no owner).
        render: (e) => (
          <span className="dim" title={e.ownerThreadId < 0 ? 'No owner was recorded for this event' : e.ownerThreadName}>
            {e.ownerThreadId < 0 ? '—' : e.ownerThreadName || `#${e.ownerThreadId}`}
          </span>
        ),
      })
    }
    return cols
  }, [recorded, maxDur])

  const statRows: MonitorStatRow[] =
    view === 'monitor'
      ? (stats.data?.byMonitor ?? [])
      : view === 'class'
        ? (stats.data?.byClass ?? [])
        : (stats.data?.byThread ?? [])

  const maxStat = statRows.reduce((m, r) => Math.max(m, r.totalDurationNanos), 1)

  const statColumns: Column<MonitorStatRow>[] = useMemo(() => {
    const cols: Column<MonitorStatRow>[] = [
      { key: 'key', title: view === 'thread' ? 'Thread' : view === 'class' ? 'Class' : 'Monitor', render: (r) => r.key },
      { key: 'count', title: 'Count', width: 88, align: 'right', render: (r) => formatCount(r.count) },
      { key: 'blocked', title: 'Blocked', width: 88, align: 'right', render: (r) => formatCount(r.blockedCount) },
      { key: 'waited', title: 'Waited', width: 88, align: 'right', render: (r) => formatCount(r.waitedCount) },
    ]
    if (recorded?.duration) {
      cols.push(
        {
          key: 'total',
          title: 'Total Blocked',
          width: 160,
          render: (r) => formatNanos(r.totalDurationNanos),
          bar: (r) => r.totalDurationNanos / maxStat,
        },
        { key: 'max', title: 'Max Single', width: 104, align: 'right', render: (r) => formatNanos(r.maxDurationNanos) },
      )
    }
    return cols
  }, [view, recorded, maxStat])

  return (
    <div className="page">
      <PageHead title="Monitors" note={<HeadNote view={view} total={events.data?.total} stats={stats.data} />} />
      <div className="toolbar">
        <Field label="View">
          <Select value={view} onChange={setView} options={VIEW_OPTIONS} />
        </Field>
        {view === 'events' && (
          <Field label="Event Type">
            <Select value={kind} onChange={setKind} options={KIND_OPTIONS} />
          </Field>
        )}
        {view === 'graph' && (
          <Field label="Time Range">
            <Select value={range} onChange={setRange} options={RANGE_OPTIONS} />
          </Field>
        )}
      </div>

      <RecordedNote recorded={recorded} view={view} />
      <IdentityNote recorded={recorded} view={view} />

      {view === 'events' && (
        <>
          <StateView loading={events.loading} error={events.error} empty={!events.loading && rows.length === 0} emptyText="No monitor contention events in this snapshot" />
          {events.data && rows.length > 0 && (
            <VirtualTable rows={rows} columns={eventColumns} rowKey={(e) => e.id} />
          )}
        </>
      )}

      {(view === 'monitor' || view === 'class' || view === 'thread') && (
        <>
          <StateView loading={stats.loading} error={stats.error} empty={!stats.loading && statRows.length === 0} emptyText="No monitor contention events in this snapshot" />
          {stats.data && statRows.length > 0 && (
            <VirtualTable rows={statRows} columns={statColumns} rowKey={(r) => r.key} />
          )}
        </>
      )}

      {view === 'graph' && (
        <>
          <StateView loading={graph.loading} error={graph.error} />
          {graph.data && <GraphView graph={graph.data} range={range} />}
        </>
      )}

      {view === 'deadlock' && (
        <>
          <StateView loading={stats.loading} error={stats.error} />
          {stats.data && <DeadlockView stats={stats.data} />}
        </>
      )}
    </div>
  )
}

function HeadNote({
  view,
  total,
  stats,
}: {
  view: string
  total?: number
  stats?: import('../api/types').MonitorStats | null
}) {
  if (view === 'deadlock') {
    if (!stats) return undefined
    return stats.deadlocks.length > 0 ? `${stats.deadlocks.length} deadlock cycle${stats.deadlocks.length === 1 ? '' : 's'}` : undefined
  }
  if (view === 'events') {
    return total === undefined ? undefined : `${formatCount(total)} events`
  }
  if (!stats) return undefined
  return `${formatCount(stats.totalEvents)} events, ${formatCount(stats.blockedEvents)} blocked`
}

/** State explicitly which monitor event fields were not recorded in this snapshot. */
function RecordedNote({ recorded, view }: { recorded?: MonitorRecorded; view: string }) {
  if (!recorded || view === 'deadlock') return null
  const missing: string[] = []
  if (!recorded.duration) missing.push('blocking duration')
  if (!recorded.owner) missing.push('lock owner')
  if (!recorded.monitorIdentity && view !== 'class') missing.push('monitor identity')
  if (missing.length === 0) return null
  return (
    <div className="notice">
      Monitor events in this snapshot do not include {missing.join(', ')}, so those columns are hidden.
      {!recorded.monitorIdentity && view === 'monitor' && ' Monitors of the same class are grouped into a single row.'}
    </div>
  )
}

/** Clarify what the #id suffix on monitor names represents so it is not confused with heap object IDs. */
function IdentityNote({ recorded, view }: { recorded?: MonitorRecorded; view: string }) {
  if (!recorded?.monitorIdentity) return null
  if (view !== 'events' && view !== 'monitor') return null
  return (
    <div className="notice faint">
      The number after # in a monitor name is its runtime identity, which identifies the same monitor within one run.
      It is not a heap object ID and cannot be looked up in the Heap Walker.
    </div>
  )
}

/**
 * Lock interactions between threads and monitors over a time interval.
 *
 * Important caveat shown directly in the UI: "held" edges are inferred from the owner
 * field of blocked events, so uncontended locks never appear here. To inspect uncontended
 * locks held at a point in time, use Thread Dumps instead.
 */
function GraphView({ graph, range }: { graph: LockGraphData; range: string }) {
  if (graph.eventCount === 0) {
    return (
      <div className="notice">
        {range === 'all'
          ? 'No monitor contention events in this snapshot; cannot render a lock graph.'
          : 'No monitor contention events in this time range. Try another range or switch to "Full".'}
      </div>
    )
  }
  const topEdges = graph.edges.slice(0, 30)
  return (
    <div className="page-scroll">
      <CompareStyles />
      <div className="notice faint">
        "Held" edges are inferred from the owner field of blocked events, so only <b>contended locks</b> appear here.
        Uncontended locks produce no events and will not appear in this graph; inspect those in Thread Dumps.
      </div>
      <div className="split" style={{ alignItems: 'flex-start', gap: 16 }}>
        <div style={{ flex: 'none' }}>
          <LockGraph graph={graph} />
          <div style={{ marginTop: 8 }}>
            <LockGraphLegend />
          </div>
        </div>
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="dim" style={{ marginBottom: 8 }}>
            {formatCount(graph.eventCount)} events: {graph.edgeCounts.blocked} blocked,{' '}
            {graph.edgeCounts.waited} waited, {graph.edgeCounts.held} held edges
            {graph.truncated && ` (too many edges; showing top ${topEdges.length} by weight)`}
          </div>
          <table className="tbl">
            <thead>
              <tr>
                <th style={{ width: 76 }}>Relation</th>
                <th>Thread</th>
                <th>Monitor</th>
                <th className="num" style={{ width: 70 }}>Count</th>
                <th className="num" style={{ width: 110 }}>Total</th>
              </tr>
            </thead>
            <tbody>
              {topEdges.map((e, i) => (
                <tr key={i}>
                  <td>
                    <span className={`chip ${e.kind === 'blocked' ? 'danger' : ''}`}>
                      {e.kind === 'blocked' ? 'Blocked' : e.kind === 'waited' ? 'Waited' : 'Held'}
                    </span>
                  </td>
                  <td>{e.threadName || `#${e.threadId}`}</td>
                  <td title={e.monitorLabel}>{e.monitorLabel}</td>
                  <td className="num">{formatCount(e.count)}</td>
                  <td className="num">{formatNanos(e.totalDurationNanos)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  )
}

/**
 * Convert preset time range choices into half-open [from, to) nanosecond intervals.
 *
 * When durationNanos is 0 (legacy snapshots without recorded duration), fall back to
 * the full recording so we do not slice an empty interval.
 */
function rangeOf(range: string, durationNanos: number): { from?: number; to?: number } {
  if (range === 'all' || !durationNanos) return {}
  const half = Math.floor(durationNanos / 2)
  if (range === 'first') return { from: 0, to: half }
  if (range === 'second') return { from: half, to: durationNanos + 1 }
  if (range === 'tail') {
    return { from: Math.max(0, durationNanos - 1_000_000_000), to: durationNanos + 1 }
  }
  return {}
}

function DeadlockView({ stats }: { stats: import('../api/types').MonitorStats }) {
  if (!stats.deadlockDetectable) {
    return (
      <div className="notice">
        Monitor events in this snapshot do not record lock owners, so wait-for cycles and deadlocks cannot be detected.
      </div>
    )
  }
  if (stats.deadlocks.length === 0) {
    return (
      <div className="notice">
        No threads were stuck in a mutual wait cycle when recording stopped.
        <div className="faint" style={{ marginTop: 6 }}>
          Detection only inspects blocks that remained unresolved at the end of recording.
          True deadlocks never clear on their own; transient contention that later resolved is excluded to avoid false cycles.
        </div>
      </div>
    )
  }
  return (
    <div className="page-scroll">
      <div className="notice" style={{ marginBottom: 16 }}>
        The cycles below remained unresolved when recording stopped. Every thread in a cycle is waiting
        for a monitor held by the next thread in the cycle.
      </div>
      {stats.deadlocks.map((deadlock) => (
        <div key={deadlock.id} style={{ marginBottom: 24 }}>
          <div className="section-title">
            Deadlock Cycle {deadlock.id + 1}
            <span className="faint">
              {' '}· {deadlock.links.length} threads, formed at {formatNanos(deadlock.detectedAtNanos)}
            </span>
          </div>
          <div className="split" style={{ alignItems: 'flex-start', gap: 16 }}>
            <div style={{ flex: 'none' }}>
              <LockGraph deadlock={deadlock} />
            </div>
            <div style={{ flex: 1, minWidth: 0 }}>
              <table className="tbl">
                <thead>
                  <tr>
                    <th>Thread</th>
                    <th>Waiting For Monitor</th>
                    <th>Held By</th>
                    <th>Blocked At</th>
                    <th className="num">Since</th>
                  </tr>
                </thead>
                <tbody>
                  {deadlock.links.map((link) => (
                    <tr key={link.threadId}>
                      <td>
                        <span className="chip danger">{link.threadName || `#${link.threadId}`}</span>
                      </td>
                      <td title={link.monitor}>{link.monitor}</td>
                      <td>{link.waitsForThreadName || `#${link.waitsForThreadId}`}</td>
                      <td title={link.stackTop}>{shortenMethod(link.stackTop)}</td>
                      <td className="num">{formatNanos(link.sinceNanos)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </div>
      ))}
    </div>
  )
}
