import { NavLink, Outlet, useOutletContext, useParams } from 'react-router-dom'
import { api } from '../api/client'
import type { AvailableKey, SessionDetail } from '../api/types'
import { useAsync } from '../hooks/useAsync'

interface NavEntry {
  to: string
  label: string
  need?: AvailableKey
  end?: boolean
  /** Shown only for live sessions; hidden on offline snapshots which have no live channel. */
  liveOnly?: boolean
}

const GROUPS: { title: string; items: NavEntry[] }[] = [
  {
    title: 'Overview',
    items: [
      { to: '', label: 'Session Overview', end: true },
      { to: 'live', label: 'Live', liveOnly: true },
      // MBeans represent the live state of a running process and do not exist in snapshots.
      // Hide the entry completely on offline sessions instead of disabling it.
      { to: 'mbeans', label: 'MBeans', liveOnly: true },
      { to: 'telemetry', label: 'Telemetries', need: 'telemetry' },
    ],
  },
  {
    title: 'CPU',
    items: [
      { to: 'cpu/tree', label: 'Call Tree', need: 'cpu' },
      { to: 'cpu/hotspots', label: 'Hot Spots', need: 'cpu' },
      { to: 'cpu/flame', label: 'Flame Graph', need: 'cpu' },
      { to: 'cpu/call-tracer', label: 'Call Tracer' },
      { to: 'cpu/complexity', label: 'Complexity Analysis' },
      // Additional CPU analysis views
      { to: 'cpu/graph', label: 'Call Graph', need: 'cpu' },
      { to: 'cpu/outliers', label: 'Outliers', need: 'cpu' },
      { to: 'cpu/filters', label: 'Method Filters', need: 'cpu' },
      // Instrumentation measures exact invocation counts and timings rather than statistical samples.
      // Grouped under CPU because it answers where method time goes; the page banner explains the difference.
      { to: 'instrument', label: 'Instrumentation', need: 'instrument' },
    ],
  },
  {
    title: 'Memory',
    items: [
      { to: 'memory/tree', label: 'Allocation Call Tree', need: 'alloc' },
      { to: 'memory/hotspots', label: 'Allocation Hot Spots', need: 'alloc' },
      { to: 'heap/classes', label: 'Class Histogram', need: 'heap' },
      { to: 'heap/dominators', label: 'Biggest Objects', need: 'heap' },
      { to: 'heap/leaks', label: 'Leak Suspects', need: 'heap' },
      { to: 'inspections', label: 'Inspections', need: 'heap' },
    ],
  },
  {
    title: 'Concurrency',
    items: [
      { to: 'threads', label: 'Threads', need: 'threads' },
      { to: 'threads/dumps', label: 'Thread Dumps', need: 'threadDumps' },
      { to: 'monitors', label: 'Monitors', need: 'monitors' },
    ],
  },
  {
    title: 'Middleware',
    items: [
      { to: 'probes', label: 'Probes', need: 'probes', end: true },
      { to: 'probes/grpc', label: 'gRPC Calls' },
      { to: 'probes/class-loading', label: 'Class Loading' },
      // Probes and Request Tracing view the same latency at two scales: probes answer which
      // call in this process was slow; Request Tracing shows which process along a request was slow.
      { to: 'trace', label: 'Request Tracing', need: 'trace' },
    ],
  },
  {
    title: 'JVM',
    items: [
      { to: 'gc', label: 'GC Activity', need: 'gc' },
      { to: 'exceptions', label: 'Exceptions', need: 'exceptions' },
    ],
  },
]

/**
 * Explains why a navigation entry is disabled.
 *
 * <p>Offline snapshots and live sessions have different reasons, so using the same message
 * would be misleading (for example, a live session may not have received monitor events yet
 * or may need a heap dump triggered from the Live view).
 */
function whyEmpty(need: AvailableKey | undefined, live: boolean): string {
  if (live && need === 'heap') {
    return 'This session has no heap data yet. Open the Live view and trigger a heap snapshot to populate these views.'
  }
  if (live) {
    return 'No data of this type has been collected for this process yet, or the collector was not enabled at attach time.'
  }
  return 'This snapshot does not contain data of this type.'
}

/** Shared shell for all session pages: left sidebar navigation and main outlet. Fetches session details once. */
export default function SessionShell() {
  const { id = '' } = useParams()
  const response = useAsync(() => api.getSession(id), [id])
  const { loading, error } = response
  // Do not reuse the previous session when deep navigation fails, avoiding stale controls on a new URL.
  const data = !error && response.data?.id === id ? response.data : null

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-name">vlx-profiler</div>
          <div className="brand-sub">
            <NavLink to="/">← Sessions</NavLink>
          </div>
        </div>

        {data && (
          <div className="brand" style={{ borderBottom: '1px solid var(--line)' }}>
            <div style={{ fontSize: 12 }}>{data.path.split('/').pop()}</div>
            <div className="brand-sub">
              {data.kind === 'snapshot' ? 'Offline Snapshot' : 'Live Session'} · {data.id}
            </div>
          </div>
        )}

        {GROUPS.map((g) => (
          <div className="nav-group" key={g.title}>
            <div className="nav-title">{g.title}</div>
            {g.items.map((it) => {
              // Hide live-only entries on offline snapshots rather than showing permanently disabled items.
              if (it.liveOnly && data?.kind !== 'live') return null
              const ok = !it.need || !data || data.available[it.need]
              return (
                <NavLink
                  key={it.to}
                  to={it.to ? `/s/${id}/${it.to}` : `/s/${id}`}
                  end={it.end}
                  className={({ isActive }) => `nav-item${isActive ? ' active' : ''}${ok ? '' : ' disabled'}`}
                  title={ok ? undefined : whyEmpty(it.need, data?.kind === 'live')}
                >
                  {it.label}
                </NavLink>
              )
            })}
          </div>
        ))}
      </aside>

      <main className="main">
        {loading && <div className="notice">Opening session…</div>}
        {error && <div className="notice error">Failed to open session: {error}</div>}
        {data && <Outlet context={data satisfies SessionDetail} />}
      </main>
    </div>
  )
}

/** Child pages use this hook to read session details without refetching. */
export function useSession(): SessionDetail {
  return useOutletContext<SessionDetail>()
}
