import { useMemo, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { TELEMETRY_CHANNELS, type LiveCommand, type TelemetryChannel } from '../api/types'
import TimeSeriesChart from '../components/TimeSeriesChart'
import { useSession } from '../components/SessionShell'
import { PageHead } from '../components/common'
import { useLiveSession } from '../hooks/useLiveSession'
import { formatCount, formatNanos, formatValue } from '../utils/format'

/** Top recording toggles; each entry pairs a start and stop live command. */
const RECORDINGS: { label: string; on: LiveCommand; off: LiveCommand }[] = [
  { label: 'CPU Sampling', on: 'startCpuSampling', off: 'stopCpuSampling' },
  { label: 'Allocation Sampling', on: 'startAllocSampling', off: 'stopAllocSampling' },
  { label: 'Monitor Contention', on: 'startMonitorRecording', off: 'stopMonitorRecording' },
  { label: 'Probes', on: 'startProbe', off: 'stopProbe' },
]

/** One-shot actions triggered immediately on the target JVM. */
const ACTIONS: { label: string; cmd: LiveCommand; confirm?: string }[] = [
  { label: 'Take Heap Snapshot', cmd: 'takeHeapSnapshot' },
  { label: 'Take Thread Dump', cmd: 'takeThreadDump' },
  { label: 'Mark Heap', cmd: 'markHeap' },
  { label: 'Run GC', cmd: 'runGc', confirm: 'This will pause the target JVM briefly. Continue?' },
]

/** Default channels: Heap Used, Threads, Loaded Classes, Process CPU Load. */
const DEFAULT_CHANNELS = [0, 5, 8, 9]

export default function LivePage() {
  const s = useSession()
  const nav = useNavigate()
  const live = useLiveSession(s.id)
  const [savePath, setSavePath] = useState(`/tmp/${s.id}-${Date.now()}.vlxsnap`)
  const [saving, setSaving] = useState(false)
  const [saved, setSaved] = useState<string | null>(null)

  // Group streamed telemetry points by channel to reuse the offline chart component
  const channels: TelemetryChannel[] = useMemo(() => {
    const byChannel = new Map<number, [number, number][]>()
    for (const p of live.points) {
      if (!DEFAULT_CHANNELS.includes(p.channel)) continue
      const list = byChannel.get(p.channel) ?? []
      list.push([p.timeNanos, p.value])
      byChannel.set(p.channel, list)
    }
    return DEFAULT_CHANNELS.filter((id) => byChannel.has(id)).map((id) => {
      const meta = TELEMETRY_CHANNELS.find((c) => c.id === id)
      return {
        id,
        name: meta?.name ?? `Channel ${id}`,
        unit: meta?.unit ?? 'count',
        points: byChannel.get(id)!,
      }
    })
  }, [live.points])

  const state = live.state
  const enabled = (cmd: LiveCommand) => state?.commands.find((c) => c.cmd === cmd)
  const run = (cmd: LiveCommand, confirm?: string) => {
    if (confirm && !window.confirm(confirm)) return
    live.send(cmd)
  }

  const save = async () => {
    setSaving(true)
    setSaved(null)
    try {
      const result = await api.liveSave(s.id, savePath.trim())
      setSaved(result.path)
      if (result.sessionId) nav(`/s/${result.sessionId}`)
    } catch (e) {
      live.clearError()
      setSaved(null)
      window.alert(e instanceof Error ? e.message : String(e))
    } finally {
      setSaving(false)
    }
  }

  if (live.offline) {
    return (
      <div className="page">
        <PageHead title="Live Session" />
        <div className="page-scroll">
          <div className="notice">This is an offline snapshot with no live data.</div>
        </div>
      </div>
    )
  }

  const dropped = (state?.agentDropped ?? 0) + (state?.serverDropped ?? 0)

  return (
    <div className="page">
      <PageHead
        title="Live Session"
        note={
          state
            ? `${state.connected ? 'Agent connected' : 'Agent disconnected'} · Recorded ${formatNanos(state.durationNanos)}`
            : live.socketOpen
              ? 'Waiting for server status…'
              : 'Live channel disconnected'
        }
      >
        <button className="btn" onClick={() => live.send('addBookmark', window.prompt('Bookmark label:') ?? '')}>
          Add Bookmark
        </button>
      </PageHead>

      <div className="toolbar">
        {RECORDINGS.map((r) => {
          const on = enabled(r.on)
          const off = enabled(r.off)
          const usable = on?.enabled ?? false
          return (
            <span
              key={r.label}
              className="field"
              title={usable ? undefined : on?.why || 'This recording type is currently unavailable'}
            >
              <span style={{ opacity: usable ? 1 : 0.45 }}>{r.label}</span>
              <button className="btn ghost" disabled={!usable} onClick={() => run(r.on)}>
                Start
              </button>
              <button className="btn ghost" disabled={!(off?.enabled ?? false)} onClick={() => run(r.off)}>
                Stop
              </button>
            </span>
          )
        })}
      </div>

      <div className="toolbar">
        {ACTIONS.map((a) => {
          const c = enabled(a.cmd)
          return (
            <button
              key={a.cmd}
              className="btn"
              disabled={!(c?.enabled ?? false)}
              title={c?.enabled ? undefined : c?.why || 'Currently unavailable'}
              onClick={() => run(a.cmd, a.confirm)}
            >
              {a.label}
            </button>
          )
        })}
      </div>

      <div className="page-scroll">
        {/* Explain why disabled recording buttons are unavailable instead of leaving them mysterious */}
        {state && state.connected && state.commands.some((c) => !c.enabled && /startup|launch|not enabled/i.test(c.why)) && (
          <div className="notice" style={{ marginBottom: 8 }}>
            Some recording categories are disabled: the agent can only toggle categories whose hooks
            were enabled at startup. To use them, add the corresponding startup flags and reattach
            the agent. Hover over a disabled button to see what is missing.
          </div>
        )}

        {state && !state.connected && (
          <div className="notice error" style={{ marginBottom: 8 }}>
            Agent disconnected{state.disconnectReason ? `: ${state.disconnectReason}` : ''}.
            Collected data remains browsable and can still be saved as a snapshot, but control
            commands can no longer be sent.
          </div>
        )}

        {state?.receivingHeap && (
          <div className="notice" style={{ marginBottom: 8 }}>
            Receiving heap snapshot ({((state.heapProgressPermyriad ?? 0) / 100).toFixed(0)}%).
            Once transfer finishes, Class Histogram, Dominator Tree, and related views will populate.
          </div>
        )}

        {state?.hasHeap && !state.receivingHeap && (
          <div className="notice" style={{ marginBottom: 8 }}>
            Heap data is loaded in this session; Class Histogram, Dominator Tree, and Inspections
            are available. Clicking "Take Heap Snapshot" again will replace it with a fresh capture.
          </div>
        )}

        {dropped > 0 && (
          <div className="notice error" style={{ marginBottom: 8 }}>
            Dropped {formatCount(dropped)} records ({formatCount(state?.agentDropped ?? 0)} on agent,{' '}
            {formatCount(state?.serverDropped ?? 0)} on server). The views below are missing those
            records.
          </div>
        )}

        {live.error && (
          <div className="notice error" style={{ marginBottom: 8 }}>
            {live.error}
            <button className="btn ghost" style={{ marginLeft: 8 }} onClick={live.clearError}>
              Dismiss
            </button>
          </div>
        )}

        <div className="section-title">Telemetries</div>
        {channels.length === 0 ? (
          <div className="notice">No telemetry data received yet.</div>
        ) : (
          <TimeSeriesChart
            channels={channels}
            durationNanos={state?.durationNanos ?? 1}
            height={320}
          />
        )}

        <div className="section-title">Save Snapshot</div>
        <div className="open-form">
          <input
            type="text"
            value={savePath}
            placeholder="Destination file path"
            onChange={(e) => setSavePath(e.target.value)}
            onKeyDown={(e) => e.key === 'Enter' && save()}
          />
          <button className="btn primary" disabled={saving || !savePath.trim()} onClick={save}>
            {saving ? 'Saving…' : 'Save & Open'}
          </button>
        </div>
        <div className="dim" style={{ fontSize: 12, padding: '4px 0' }}>
          Saves the server-buffered stream currently visible in these views. For a full snapshot
          directly from the target JVM, use "Save Snapshot on Agent" below.
        </div>
        {saved && <div className="notice">Saved to {saved}</div>}

        <div className="toolbar" style={{ borderTop: 'none' }}>
          <button
            className="btn"
            disabled={!(enabled('saveSnapshot')?.enabled ?? false)}
            title={enabled('saveSnapshot')?.why || undefined}
            onClick={() => {
              const path = window.prompt('Destination path on the target agent host:')
              if (path) live.send('saveSnapshot', path)
            }}
          >
            Save Snapshot on Agent
          </button>
        </div>

        {live.logs.length > 0 && (
          <>
            <div className="section-title">Agent Logs</div>
            <table className="tbl">
              <thead>
                <tr>
                  <th style={{ width: 90 }}>Time</th>
                  <th style={{ width: 60 }}>Level</th>
                  <th>Message</th>
                </tr>
              </thead>
              <tbody>
                {live.logs
                  .slice()
                  .reverse()
                  .map((l, i) => (
                    <tr key={i}>
                      <td className="num dim">{formatNanos(l.timeNanos)}</td>
                      <td className={l.level === 'warn' || l.level === 'error' ? 'bad' : 'dim'}>
                        {l.level}
                      </td>
                      <td>{l.text}</td>
                    </tr>
                  ))}
              </tbody>
            </table>
          </>
        )}

        {state && (
          <>
            <div className="section-title">Buffers</div>
            <table className="tbl">
              <tbody>
                <tr>
                  <td>Server Buffer Fill</td>
                  <td className="num">
                    {formatValue(state.serverBufferPermyriad, 'permyriad')}
                  </td>
                </tr>
                <tr>
                  <td>Dropped on Agent</td>
                  <td className="num">{formatCount(state.agentDropped)}</td>
                </tr>
                <tr>
                  <td>Dropped on Server</td>
                  <td className="num">{formatCount(state.serverDropped)}</td>
                </tr>
              </tbody>
            </table>
          </>
        )}
      </div>
    </div>
  )
}
