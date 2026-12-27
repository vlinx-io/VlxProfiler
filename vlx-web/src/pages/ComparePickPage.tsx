import { useState } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import { useCompare } from '../components/CompareShell'
import { PageHead } from '../components/common'
import { formatTimestamp } from '../utils/format'

/**
 * Comparison entry page: open snapshots and select which ones to compare.
 *
 * Routed at /compare; selecting snapshots updates the URL to /compare?ids=s1,s2 so direct
 * navigation and browser reloads restore the same selection.
 */
export default function ComparePickPage() {
  const { ids, sessions, sessionsLoading, toggle, nameOf, reloadSessions } = useCompare()
  const location = useLocation()
  const [, setParams] = useSearchParams()
  const [path, setPath] = useState('')
  const [opening, setOpening] = useState(false)
  const [openError, setOpenError] = useState<string | null>(null)

  const open = async () => {
    setOpening(true)
    setOpenError(null)
    try {
      const s = await api.openSession(path.trim())
      // Automatically select the newly opened snapshot unless it is already selected
      setParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          const cur = (next.get('ids') ?? '').split(',').filter(Boolean)
          if (!cur.includes(s.id)) cur.push(s.id)
          next.set('ids', cur.join(','))
          return next
        },
        { replace: true },
      )
      setPath('')
      // Reload the session list so the newly opened snapshot appears immediately
      reloadSessions()
    } catch (e) {
      setOpenError(e instanceof Error ? e.message : String(e))
    } finally {
      setOpening(false)
    }
  }

  // The sessions list endpoint returns openedAt; capture duration and creation time are only in
  // session detail, so display only available fields rather than fabricating zeros.
  const openedAt = (s: (typeof sessions)[number]) =>
    (s as unknown as { openedAt?: number }).openedAt ?? s.createdAt

  const views = [
    { to: '/compare/objects', label: 'Classes & Memory', note: 'Which classes grew in instance count and Shallow Size' },
    { to: '/compare/hotspots', label: 'Hot Spots', note: 'Which methods increased in self CPU time' },
    { to: '/compare/tree', label: 'Call Tree', note: 'Where CPU changes occurred along call paths' },
    { to: '/compare/alloc-hotspots', label: 'Allocation Hot Spots', note: 'Which methods increased in allocated bytes' },
    { to: '/compare/alloc-tree', label: 'Allocation Call Tree', note: 'How allocations changed along call paths' },
    { to: '/compare/telemetry', label: 'Telemetries', note: 'Side-by-side comparison of heap, thread, and class metrics' },
  ]

  return (
    <div className="page">
      <PageHead title="Snapshot Comparison" note="Compare snapshots captured before and after a change" />

      <div className="page-scroll">
        <div className="section-title">Open Snapshot</div>
        <div className="open-form">
          <input
            type="text"
            value={path}
            placeholder="Snapshot file path"
            onChange={(e) => setPath(e.target.value)}
            onKeyDown={(e) => e.key === 'Enter' && path.trim() && open()}
          />
          <button className="btn primary" disabled={opening || !path.trim()} onClick={open}>
            {opening ? 'Opening...' : 'Open'}
          </button>
        </div>
        {openError && (
          <div className="notice error" style={{ padding: '4px 0' }}>
            {openError}
          </div>
        )}

        <div className="section-title">Opened Snapshots</div>
        {sessionsLoading && <div className="notice">Loading...</div>}
        {!sessionsLoading && sessions.length === 0 && (
          <div className="notice">
            No snapshots are open yet. Enter a snapshot path above or open one from the{' '}
            <Link to="/">Sessions list</Link>.
          </div>
        )}
        {sessions.length > 0 && (
          <div className="table-scroll" tabIndex={0} role="region" aria-label="Opened snapshots table">
          <table className="tbl">
            <thead>
              <tr>
                <th style={{ width: 90 }}>Order</th>
                <th style={{ width: 180 }}>File</th>
                <th>Path</th>
                <th style={{ width: 140 }}>Opened At</th>
                <th style={{ width: 90 }} />
              </tr>
            </thead>
            <tbody>
              {sessions.map((s) => {
                const at = ids.indexOf(s.id)
                const file = s.path.split('/').pop() || s.id
                return (
                  <tr
                    key={s.id}
                    className={at >= 0 ? 'selected' : undefined}
                    onClick={() => toggle(s.id)}
                    style={{ cursor: 'pointer' }}
                  >
                    <td className="num">
                      {at === 0 && <span className="chip">#1 Baseline</span>}
                      {at === 1 && <span className="chip">#2 Current</span>}
                      {at > 1 && <span className="chip">#{at + 1}</span>}
                    </td>
                    <td>{file}</td>
                    <td className="dim" title={s.path}>
                      {s.path}
                    </td>
                    <td className="dim">{formatTimestamp(openedAt(s))}</td>
                    <td style={{ textAlign: 'right' }} className="faint">
                      {at >= 0 ? 'Click to deselect' : ''}
                    </td>
                  </tr>
                )
              })}
            </tbody>
          </table>
          </div>
        )}

        <div className="section-title">Comparison Views</div>
        <div className="notice" style={{ lineHeight: 1.7 }}>
          All views except Telemetries compare two snapshots at a time: #1 Baseline vs. #2 Current.
          Telemetries supports three or more snapshots plotted by snapshot order.
          {ids.length >= 2 && (
            <>
              <br />
              Currently comparing <b>{nameOf(ids[0])}</b> → <b>{nameOf(ids[1])}</b>
              {ids.length > 2 && `, plus ${ids.length - 2} more in Telemetries`}.
            </>
          )}
        </div>
        <div className="table-scroll" tabIndex={0} role="region" aria-label="Comparison views table">
        <table className="tbl">
          <tbody>
            {views.map((v) => (
              <tr key={v.to}>
                <td style={{ width: 160 }}>
                  <Link to={{ pathname: v.to, search: location.search }}>{v.label}</Link>
                </td>
                <td className="dim">{v.note}</td>
              </tr>
            ))}
          </tbody>
        </table>
        </div>
      </div>
    </div>
  )
}
