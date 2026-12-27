import { useCallback, useMemo } from 'react'
import { NavLink, Outlet, useLocation, useOutletContext, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { SessionSummary } from '../api/types'
import { useAsync } from '../hooks/useAsync'
import { CompareStyles } from './DiffBar'

interface ViewEntry {
  to: string
  label: string
  end?: boolean
}

const GROUPS: { title: string; items: ViewEntry[] }[] = [
  {
    title: 'Snapshots',
    items: [{ to: '/compare', label: 'Select Snapshots', end: true }],
  },
  {
    title: 'Memory',
    items: [
      { to: '/compare/objects', label: 'Classes & Footprint' },
      { to: '/compare/alloc-hotspots', label: 'Allocation Hot Spots' },
      { to: '/compare/alloc-tree', label: 'Allocation Call Tree' },
    ],
  },
  {
    title: 'CPU',
    items: [
      { to: '/compare/hotspots', label: 'Hot Spots' },
      { to: '/compare/tree', label: 'Call Tree' },
    ],
  },
  {
    title: 'Probes',
    items: [
      { to: '/compare/probe-hotspots', label: 'Probe Hot Spots' },
      { to: '/compare/probe-tree', label: 'Endpoints & SQL' },
    ],
  },
  {
    title: 'Telemetries',
    items: [{ to: '/compare/telemetry', label: 'Telemetry Comparison' }],
  },
]

export interface CompareContext {
  /** Selected session IDs in selection order: #1 is baseline (before), #2 is target (after) */
  ids: string[]
  /** Resolve a session ID to its filename */
  nameOf: (id: string) => string
  sessions: SessionSummary[]
  sessionsLoading: boolean
  toggle: (id: string) => void
  /** Reload the session list after opening a new snapshot without a full page refresh */
  reloadSessions: () => void
}

/**
 * Shell layout for snapshot comparison views: navigation and snapshot picker on the left,
 * comparison content on the right.
 *
 * Selected snapshot IDs are stored in the `ids` query parameter (e.g., `?ids=s1,s2`) so
 * every comparison view has a bookmarkable URL that survives reloads and view switches.
 */
export default function CompareShell() {
  const [params, setParams] = useSearchParams()
  const location = useLocation()
  const { data, loading, reload } = useAsync(() => api.listSessions(), [])

  const ids = useMemo(() => {
    const raw = params.get('ids')
    return raw ? raw.split(',').filter(Boolean) : []
  }, [params])

  const toggle = useCallback(
    (id: string) => {
      setParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          const cur = (next.get('ids') ?? '').split(',').filter(Boolean)
          const at = cur.indexOf(id)
          // Clicking an already-selected snapshot removes it and compacts remaining indices
          const after = at >= 0 ? cur.filter((x) => x !== id) : [...cur, id]
          if (after.length === 0) next.delete('ids')
          else next.set('ids', after.join(','))
          return next
        },
        { replace: true },
      )
    },
    [setParams],
  )

  const sessions = data ?? []
  const nameOf = useCallback(
    (id: string) => {
      const s = sessions.find((x) => x.id === id)
      if (!s) return id
      return s.path.split('/').pop() || s.id
    },
    [sessions],
  )

  const context: CompareContext = {
    ids,
    nameOf,
    sessions,
    sessionsLoading: loading,
    toggle,
    reloadSessions: reload,
  }

  return (
    <div className="app">
      <CompareStyles />
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-name">vlx-profiler</div>
          <div className="brand-sub">
            <NavLink to="/">← Sessions</NavLink>
          </div>
        </div>

        <div className="brand" style={{ borderBottom: '1px solid var(--line)' }}>
          <div style={{ fontSize: 12 }}>Compare Snapshots</div>
          <div className="brand-sub">
            {ids.length >= 2 ? `${nameOf(ids[0])} → ${nameOf(ids[1])}` : `${ids.length} selected`}
          </div>
        </div>

        {GROUPS.map((g) => (
          <div className="nav-group" key={g.title}>
            <div className="nav-title">{g.title}</div>
            {g.items.map((it) => (
              <NavLink
                key={it.to}
                to={{ pathname: it.to, search: location.search }}
                end={it.end}
                className={({ isActive }) => `nav-item${isActive ? ' active' : ''}`}
              >
                {it.label}
              </NavLink>
            ))}
          </div>
        ))}

        <div className="nav-group">
          <div className="nav-title">Selected Snapshots</div>
          <div className="cmp-pick">
            {loading && <span className="faint" style={{ padding: '4px 6px' }}>Loading…</span>}
            {!loading && sessions.length === 0 && (
              <span className="faint" style={{ padding: '4px 6px', lineHeight: 1.5 }}>
                No snapshots are open yet. Open two snapshots from the Sessions list to compare them here.
              </span>
            )}
            {sessions.map((s) => {
              const at = ids.indexOf(s.id)
              const file = s.path.split('/').pop() || s.id
              return (
                <button
                  key={s.id}
                  className={at >= 0 ? 'on' : undefined}
                  onClick={() => toggle(s.id)}
                  title={s.path}
                >
                  <span className="ord">{at >= 0 ? `#${at + 1}` : ''}</span>
                  <span className="fname">{file}</span>
                </button>
              )
            })}
          </div>
        </div>
      </aside>

      <main className="main">
        <Outlet context={context} />
      </main>
    </div>
  )
}

export function useCompare(): CompareContext {
  return useOutletContext<CompareContext>()
}

/**
 * Empty state shown when fewer than the required number of snapshots are selected.
 */
export function NotEnough({ ids, need = 2 }: { ids: string[]; need?: number }) {
  return (
    <div className="notice" style={{ lineHeight: 1.7 }}>
      {ids.length} snapshot{ids.length === 1 ? '' : 's'} selected; this view requires {need}.
      <br />
      Click open snapshots in the left sidebar to add them: #1 is the baseline (before) and #2 is the target (after).
    </div>
  )
}
