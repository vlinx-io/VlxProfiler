import { useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { useAsync } from '../hooks/useAsync'
import { formatNanos, formatTimestamp } from '../utils/format'
import { MOCK_ENABLED } from '../mock'

export default function SessionsPage() {
  const nav = useNavigate()
  const { data, loading, error, reload } = useAsync(() => api.listSessions(), [])
  const [path, setPath] = useState('/tmp/demo.vlxsnap')
  const [opening, setOpening] = useState(false)
  const [openError, setOpenError] = useState<string | null>(null)

  const open = async () => {
    setOpening(true)
    setOpenError(null)
    try {
      const s = await api.openSession(path.trim())
      nav(`/s/${s.id}`)
    } catch (e) {
      setOpenError(e instanceof Error ? e.message : String(e))
    } finally {
      setOpening(false)
    }
  }

  const close = async (id: string) => {
    await api.closeSession(id)
    reload()
  }

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-name">vlx-profiler</div>
          <div className="brand-sub">JVM Profiler</div>
        </div>
        <div className="nav-group">
          <Link className="nav-item active" to="/">
            Sessions
          </Link>
          <Link className="nav-item" to="/perf">
            Render Benchmark
          </Link>
        </div>
        {MOCK_ENABLED && (
          <div style={{ padding: 16, marginTop: 'auto' }}>
            <span className="chip warn">Mock Data</span>
          </div>
        )}
      </aside>

      <main className="main">
        <div className="page-head">
          <span className="page-title">Sessions</span>
          <span className="page-note">Offline sessions open a snapshot file; live sessions connect to a running JVM</span>
          <span className="spacer" />
          <button className="btn" onClick={reload}>
            Refresh
          </button>
        </div>

        <div className="page-scroll">
          <div className="section-title">Open Snapshot</div>
          <div className="open-form">
            <input
              type="text"
              value={path}
              placeholder="Snapshot file path"
              onChange={(e) => setPath(e.target.value)}
              onKeyDown={(e) => e.key === 'Enter' && open()}
            />
            <button className="btn primary" disabled={opening || !path.trim()} onClick={open}>
              {opening ? 'Opening…' : 'Open'}
            </button>
          </div>
          {openError && <div className="notice error" style={{ padding: '4px 0' }}>{openError}</div>}

          <div className="section-title">Open Sessions</div>
          <div className="dim" style={{ fontSize: 12, paddingBottom: 6 }}>
            Live sessions are initiated by the agent—no need to open a snapshot here. Point the agent at
            the server address with the protected token file shown in the server startup log.
          </div>
          {loading && <div className="notice">Loading…</div>}
          {error && <div className="notice error">Failed to load: {error}</div>}
          {data && data.length === 0 && <div className="notice">No snapshots opened yet</div>}
          {data && data.length > 0 && (
            <div className="session-table-scroll" tabIndex={0} role="region" aria-label="Open sessions">
              <table className="tbl">
              <thead>
                <tr>
                  <th>Session</th>
                  <th>File</th>
                  <th>Source</th>
                  <th className="num">Duration</th>
                  <th>Created</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {data.map((s) => (
                  <tr key={s.id}>
                    <td>
                      {/* Live sessions open directly on the Live page so charts are immediately visible. */}
                      <Link to={s.kind === 'live' ? `/s/${s.id}/live` : `/s/${s.id}`}>{s.id}</Link>
                    </td>
                    <td title={s.path} className={s.path ? undefined : 'dim'}>
                      {s.path || 'Not saved to file yet'}
                    </td>
                    <td>
                      {s.kind === 'live' ? (
                        <span className="chip">Live Session</span>
                      ) : (
                        <span className="dim">Snapshot</span>
                      )}
                    </td>
                    <td className="num">{formatNanos(s.durationNanos)}</td>
                    <td className="dim">{formatTimestamp(s.createdAt)}</td>
                    <td style={{ textAlign: 'right' }}>
                      <button className="btn ghost" onClick={() => close(s.id)}>
                        Close
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
              </table>
            </div>
          )}
        </div>
      </main>
    </div>
  )
}
