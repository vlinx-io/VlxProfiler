import { useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { Link, useLocation, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { CallTracerConfig, CallTracerConfigurationOptions, CallTracerDetail, CallTracerEvent, CallTracerStatus } from '../api/types'
import { useSession } from '../components/SessionShell'
import { useRemoteResource } from '../hooks/useRemoteResource'
import { exactUnsigned, formatExactCount, formatExactNanos } from '../utils/exactInteger'
import { groupTracerPage, recordingHref } from '../utils/recordingUrl'

const PAIRS: Record<string, string> = { paired: 'Paired', active: 'In progress', 'missing-enter': 'Missing enter event', 'missing-exit': 'Missing exit event', 'capacity-or-active': 'Exit unrecorded or dropped by capacity' }
const EXITS: Record<string, string> = { stopped: 'Closed on stop', 'thread-ended': 'Closed on thread exit', returned: 'Returned' }
function Time({ value }: { value: string | null | undefined }) {
  return <span title={value == null ? undefined : `${value} ns`}>{value == null ? 'Not recorded' : formatExactNanos(value)}</span>
}
function configOf(s: CallTracerStatus): CallTracerConfig | null {
  if (!s.available || s.maxEvents == null || s.maxBytes == null || s.maxDepth == null || s.maxThreads == null || s.classFilter == null || s.methodFilter == null) return null
  return { maxEvents: s.maxEvents, maxBytes: s.maxBytes, maxDepth: s.maxDepth, maxThreads: s.maxThreads, classFilter: s.classFilter, methodFilter: s.methodFilter }
}
function ConfigForm({ config, options, disabled, save }: { config: CallTracerConfig; options?: CallTracerConfigurationOptions; disabled: boolean; save: (c: CallTracerConfig) => Promise<void> }) {
  const [form, setForm] = useState(() => Object.fromEntries(Object.entries(config).map(([k, v]) => [k, String(v)])))
  const [error, setError] = useState('')
  async function submit(e: FormEvent) {
    e.preventDefault(); setError('')
    try {
      const numbers = Object.fromEntries(['maxEvents', 'maxBytes', 'maxDepth', 'maxThreads'].map(k => {
        const n = Number(form[k])
        if (!/^\d+$/.test(form[k]) || !Number.isSafeInteger(n)) throw new Error('Capacity fields must be exact integers; valid ranges are validated by the server.')
        return [k, n]
      }))
      await save({ ...numbers, classFilter: form.classFilter, methodFilter: form.methodFilter } as CallTracerConfig)
    } catch (e) { setError(e instanceof Error ? e.message : String(e)) }
  }
  const labels: Record<string, string> = { maxEvents: 'Max Events', maxBytes: 'Raw Record Budget (bytes)', maxDepth: 'Max Stack Depth', maxThreads: 'Max Threads', classFilter: 'Class Name Prefix', methodFilter: 'Exact Method Name' }
  return <form className="recording-form" onSubmit={submit}>
    <p className="faint">Current values come from the target runtime. Configuration can only be changed while recording is stopped; saving clears the previous window and advances the recording generation. The byte budget is not the total agent heap limit.</p>
    {Object.entries(labels).map(([key, label]) => {
      const limits = options?.[key as keyof CallTracerConfigurationOptions]
      return <label className="field" key={key}>{label}<input name={key} value={form[key]} disabled={disabled} inputMode={key.endsWith('Filter') ? 'text' : 'numeric'} maxLength={limits && 'maxLength' in limits ? limits.maxLength : undefined} onChange={e => setForm({ ...form, [key]: e.target.value })} />{limits && 'min' in limits && <span className="faint">Allowed {limits.min}-{limits.max}; default {limits.default}</span>}</label>
    })}
    {!options && <div className="notice">Configuration constraints are not available from the backend; saving is disabled.</div>}
    {error && <div className="notice error" role="alert">{error}</div>}
    <button className="btn" disabled={disabled} type="submit">Save Configuration</button>
  </form>
}
function Detail({ d, href }: { d: CallTracerDetail; href: (changes: Record<string, string | null>) => string }) {
  const entry = d.stack.find(e => e.callId === d.callId)
  const relative = entry ? (exactUnsigned(d.timeNanos) - exactUnsigned(entry.timeNanos)).toString() : null
  return <>
    <h3>Event {d.sequence}</h3>
    <div className="recording-method">{d.className}.{d.methodName}<code>{d.descriptor}</code></div>
    <dl className="recording-metrics">
      <div><dt>Event</dt><dd>{d.kind === 'enter' ? 'Enter' : 'Exit'}{d.threw ? ' · Exceptional exit' : ''}</dd></div>
      <div><dt>Thread</dt><dd>{d.threadName ?? 'Unnamed thread'} · {d.threadId}</dd></div>
      <div><dt>Generation Relative Time</dt><dd><Time value={d.timeNanos} /></dd></div>
      <div><dt>Since Enter</dt><dd><Time value={relative} /></dd></div>
      <div><dt>Invocation Duration</dt><dd><Time value={d.durationNanos} /></dd></div>
      <div><dt>Call / Parent Call</dt><dd>{d.callId} / {d.parentCallId}</dd></div>
    </dl>
    <p>{PAIRS[d.pairState] ?? d.pairState}{d.synthetic ? ` · Synthetic exit: ${EXITS[d.exitReason] ?? d.exitReason}` : ''}</p>
    <nav className="recording-controls" aria-label="Event Navigation">
      {([['Previous Event', d.previous], ['Next Event', d.next], ['Previous in Thread', d.previousInThread], ['Next in Thread', d.nextInThread], [d.kind === 'enter' ? 'Go to Exit' : 'Go to Enter', d.pairedSequence]] as const).map(([label, value]) => value ? <Link key={label} to={href({ selected: value })}>{label}</Link> : <span className="faint" key={label}>{label}: Not retained</span>)}
      <Link to={href({ selected: null })}>Close Details</Link>
    </nav>
    <h3>Invocation Call Stack</h3>
    {!d.stackComplete && <div className="notice">Call stack is incomplete; missing events are not filled in from the aggregated Call Tree.</div>}
    <ol className="recording-stack">{d.stack.map(e => <li key={e.sequence}><Link to={href({ selected: e.sequence })}>{e.className}.{e.methodName}{e.descriptor}</Link></li>)}</ol>
  </>
}

export default function CallTracerPage() {
  const session = useSession(), location = useLocation()
  const [params, setParams] = useSearchParams()
  const base = `/s/${encodeURIComponent(session.id)}/cpu/call-tracer`
  const settings = location.pathname.endsWith('/settings')
  const [refresh, setRefresh] = useState(0), [busy, setBusy] = useState(false), [commandError, setCommandError] = useState('')
  const status = useRemoteResource(`tracer-status:${session.id}`, () => api.callTracerStatus(session.id), refresh)
  const s = status.data, generation = params.get('generation') ?? s?.generation ?? ''
  const selected = params.get('selected') ?? ''
  const query: Record<string, string | undefined> = { generation }
  for (const key of ['after', 'limit', 'thread', 'method', 'class', 'package', 'from', 'to', 'sort', 'direction', 'windowSequence']) query[key] = params.get(key) ?? undefined
  const queryKey = JSON.stringify(query)
  const page = useRemoteResource(`${session.id}:${queryKey}:${Boolean(s?.available)}`, () => s?.available ? api.callTracerEvents(session.id, query) : Promise.resolve(null), refresh)
  const detail = useRemoteResource(`${session.id}:${generation}:${selected}:${Boolean(s?.available)}`, () => s?.available && selected ? api.callTracerEvent(session.id, selected, generation) : Promise.resolve(null), refresh)
  useEffect(() => {
    if (session.kind !== 'live') return
    const timer = window.setInterval(() => setRefresh(v => v + 1), 4000)
    return () => window.clearInterval(timer)
  }, [session.id, session.kind])
  const writable = Boolean(s?.available && s.canControl === true && !s.readOnly && s.connected && !status.loading && !status.error && !busy)
  const config = s ? configOf(s) : null
  const href = (changes: Record<string, string | null>, path = base) => recordingHref(path, params, { generation: generation || null, ...changes })
  const groups = groupTracerPage(page.data?.events ?? [], params.get('group') ?? 'none')
  let collapsed: string[] = []
  try { const value = JSON.parse(params.get('collapsed') ?? '[]'); if (Array.isArray(value) && value.every(v => typeof v === 'string')) collapsed = value } catch { /* Invalid display state falls back to expanded without affecting backend queries. */ }
  async function command(action: 'start' | 'stop' | 'clear') {
    if (!writable) return
    setBusy(true); setCommandError('')
    try {
      await api.callTracerCommand(session.id, action)
      const next = new URLSearchParams(params)
      for (const k of ['generation', 'after', 'back', 'selected', 'windowSequence']) next.delete(k)
      setParams(next); setRefresh(v => v + 1)
    } catch (e) { setCommandError(e instanceof Error ? e.message : String(e)); setRefresh(v => v + 1) }
    finally { setBusy(false) }
  }
  async function save(c: CallTracerConfig) {
    if (!writable || s?.recording) throw new Error('Configuration cannot be modified in the current session.')
    setBusy(true)
    try {
      await api.callTracerConfig(session.id, c)
      setParams(new URLSearchParams([...params].filter(([k]) => !['generation', 'after', 'back', 'selected', 'windowSequence'].includes(k))))
      setRefresh(v => v + 1)
    } finally { setBusy(false) }
  }
  function filter(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    const values = new FormData(e.currentTarget), next = new URLSearchParams(params)
    for (const k of ['thread', 'method', 'class', 'package', 'from', 'to', 'limit', 'sort', 'direction']) {
      const value = String(values.get(k) ?? '')
      value ? next.set(k, value) : next.delete(k)
    }
    for (const k of ['after', 'back', 'selected', 'windowSequence']) next.delete(k)
    if (generation) next.set('generation', generation)
    setParams(next)
  }
  const back = (params.get('back') ?? '').split(',').filter(Boolean)
  return <div className="page recording-page">
    <header className="page-head"><div><h1 className="page-title">Call Tracer</h1><p className="page-note">Individual method enter and exit events ordered by capture sequence; clock resolution does not guarantee strict cross-thread ordering.</p></div><nav className="recording-controls"><Link to={href({}, settings ? base : `${base}/settings`)}>{settings ? 'Back to Events' : 'Recording Settings'}</Link><button className="btn" onClick={() => setRefresh(v => v + 1)} disabled={busy}>Refresh</button></nav></header>
    <div className="page-scroll recording-content">
      {status.loading && <div className="notice" aria-live="polite">Loading Call Tracer status...</div>}
      {status.error && <div className="notice error" role="alert">Call Tracer unavailable: {status.error}. Controls are disabled.</div>}
      {s && <section className="card recording-panel" aria-label="Recording Status">
        <div className="recording-controls"><strong>{s.available ? `${session.kind === 'snapshot' ? 'At snapshot save: ' : !s.connected ? 'Before disconnect: ' : ''}${s.recording ? 'Recording' : 'Stopped'}` : 'Call Tracer data unavailable'}</strong><span>{session.kind === 'snapshot' ? 'Offline snapshot · Read-only' : s.connected ? 'Live Session' : 'Disconnected · Read-only'}</span>
          <button className="btn" disabled={!writable || s.recording} onClick={() => command('start')}>Start</button><button className="btn" disabled={!writable || !s.recording} onClick={() => command('stop')}>Stop</button><button className="btn" disabled={!writable} onClick={() => command('clear')}>Clear</button>
        </div>
        {!s.available && <div className="notice">{session.kind === 'snapshot' ? 'This snapshot does not contain Call Tracer data.' : 'The agent does not expose Call Tracer capability or data. Ensure instrumentation is enabled and the JAR matches the native agent.'}{s.reason && <span className="faint"> Reason: {s.reason}</span>}</div>}
        {s.available && <dl className="recording-metrics"><div><dt>Generation</dt><dd>{s.generation}</dd></div><div><dt>Retained Events</dt><dd>{formatExactCount(s.eventCount)}</dd></div><div><dt>Dropped</dt><dd>{formatExactCount(s.dropped)}</dd></div><div><dt>Depth-Dropped Enters</dt><dd>{formatExactCount(s.depthDropped)}</dd></div><div><dt>Capture Failures</dt><dd>{formatExactCount(s.failures)}</dd></div><div><dt>Event Capacity / Byte Budget</dt><dd>{formatExactCount(s.maxEvents)} / {formatExactCount(s.maxBytes)}</dd></div></dl>}
        {s.truncated && <div className="notice">Recording truncated: subsequent events were dropped starting at sequence {s.firstDroppedSequence}. Unretained pairings and durations are not synthesized.</div>}
        {s.invalidFrames !== undefined && s.invalidFrames !== '0' && <div className="notice error">The backend rejected {formatExactCount(s.invalidFrames)} invalid capture frames; showing only the last validated retained window.</div>}
        {generation && s.generation && generation !== s.generation && <div className="notice error">The generation in the URL is stale. <Link to={href({ generation: s.generation, after: null, selected: null, back: null, windowSequence: null })}>Open current generation</Link></div>}
      </section>}
      {commandError && <div className="notice error" role="alert">Command failed: {commandError}</div>}
      {settings && <section className="card recording-panel"><h2>Recording Settings</h2>{config ? <ConfigForm key={`${session.id}:${s?.generation}`} config={config} options={s?.configurationOptions} disabled={!writable || Boolean(s?.recording) || !s?.configurationOptions} save={save} /> : <div className="notice">Configuration is not yet available from the backend; editing and default generation are disabled.</div>}{s?.recording && <div className="notice">Stop recording before modifying configuration.</div>}</section>}
      {!settings && s?.available && <>
        <section className="card recording-panel"><h2>Event Filters</h2><form key={`${session.id}:${params}`} className="recording-filter" onSubmit={filter}>
          <label className="field">Thread<select name="thread" defaultValue={params.get('thread') ?? ''}><option value="">All threads</option>{s.threads?.map(t => <option key={t.id} value={t.id}>{t.name} · {t.id}</option>)}</select></label>
          <label className="field">Method<select name="method" defaultValue={params.get('method') ?? ''}><option value="">All methods</option>{s.methods?.map(m => <option key={m.id} value={m.id}>{m.className}.{m.name}{m.descriptor}</option>)}</select></label>
          {([['class', 'Exact Class Name'], ['package', 'Package'], ['from', 'From (relative ns)'], ['to', 'To (relative ns)'], ['limit', 'Events per Page']] as const).map(([key, label]) => <label className="field" key={key}>{label}<input name={key} defaultValue={params.get(key) ?? ''} placeholder={key === 'limit' ? String(s.queryDefaults?.limit ?? '') : undefined} /></label>)}
          {s.queryOptions && <><label className="field">Sort<select name="sort" defaultValue={params.get('sort') ?? s.queryDefaults?.sort}>{s.queryOptions.sort.map(v => <option key={v} value={v}>{{ sequence: 'Sequence', time: 'Relative Time', duration: 'Duration' }[v] ?? v}</option>)}</select></label><label className="field">Direction<select name="direction" defaultValue={params.get('direction') ?? s.queryDefaults?.direction}>{s.queryOptions.direction.map(v => <option key={v} value={v}>{{ asc: 'Ascending', desc: 'Descending' }[v] ?? v}</option>)}</select></label></>}
          <button className="btn" type="submit">Apply Filters</button><Link to={recordingHref(base, new URLSearchParams(), { generation })}>Clear Filters</Link>
        </form><p className="faint">Filtering and pagination run on the backend. Empty fields use backend defaults; grouping applies only to the current page without downloading all events.</p></section>
        <div className="recording-grid">
          <section className="card recording-panel"><div className="recording-controls"><h2>Recorded Events</h2><label>Group Page By <select value={params.get('group') ?? 'none'} onChange={e => setParams(new URLSearchParams(href({ group: e.target.value, collapsed: null }).split('?')[1]))}><option value="none">Sequence</option><option value="thread">Thread</option><option value="class">Class</option><option value="method">Method</option></select></label></div>
            {page.loading && <div className="notice">Loading event page...</div>}{page.error && <div className="notice error" role="alert">Event query failed: {page.error}. <Link to={href({ after: null, back: null, windowSequence: null, generation: s.generation ?? null })}>Reload first page</Link></div>}
            {page.data && <><p className="faint">Matched {formatExactCount(page.data.matchedCount)} events; {page.data.events.length} on this page. Backend sort: {page.data.sort ?? 'sequence'} / {page.data.direction ?? 'asc'}. Unknown durations sort last; ties break by sequence.</p>
              {!page.data.events.length && <div className="notice">No retained events match the current filter. {s.recording ? 'Waiting for new method enter or exit events.' : 'Start a recording in a Live Session to capture events.'}</div>}
              {groups.map(g => <div className="recording-event-group" key={g.id}>
                {params.get('group') && params.get('group') !== 'none' && <button className="recording-group-toggle" aria-expanded={!collapsed.includes(g.id)} onClick={() => setParams(new URLSearchParams(href({ collapsed: JSON.stringify(collapsed.includes(g.id) ? collapsed.filter(id => id !== g.id) : [...collapsed, g.id]) }).split('?')[1]))}>{collapsed.includes(g.id) ? '▸' : '▾'} {g.label} · {g.events.length} on page</button>}
                {!collapsed.includes(g.id) && <div className="recording-table"><table className="tbl"><thead><tr><th>Seq / Event</th><th>Thread</th><th>Method</th><th>Relative Time</th><th>Status / Duration</th></tr></thead><tbody>{g.events.map((e: CallTracerEvent) => <tr key={e.sequence} data-event-id={e.sequence} className={e.sequence === selected ? 'selected' : ''}><td><Link to={href({ selected: e.sequence })}>{e.sequence} · {e.kind === 'enter' ? 'Enter' : 'Exit'}</Link>{e.threw ? ' · Threw' : ''}{e.synthetic ? ' · Synthetic' : ''}</td><td>{e.threadName ?? e.threadId}</td><td title={`${e.className}.${e.methodName}${e.descriptor}`}>{e.className}.{e.methodName}<code>{e.descriptor}</code></td><td><Time value={e.timeNanos} /></td><td>{PAIRS[e.pairState] ?? e.pairState} · <Time value={e.durationNanos} /></td></tr>)}</tbody></table></div>}
              </div>)}
              <nav className="recording-pagination" aria-label="Event Pagination"><Link to={href({ after: null, back: null, windowSequence: null })}>First Page</Link>{back.length > 0 && <Link to={href({ after: back[back.length - 1], back: back.slice(0, -1).join(',') })}>Previous Page</Link>}{page.data.hasMore ? <Link to={href({ after: page.data.next, windowSequence: page.data.windowSequence ?? null, back: [...back, params.get('after') ?? '0'].join(',') })}>Next Page</Link> : <span className="faint">End of retained window</span>}</nav>
            </>}
          </section>
          <section className="card recording-panel" aria-label="Invocation Details">{!selected && <div className="notice">Select an event to inspect its single-invocation stack, pairing, and adjacent events.</div>}{selected && detail.loading && <div className="notice">Loading event {selected}...</div>}{detail.error && <div className="notice error" role="alert">Details unavailable: {detail.error}</div>}{detail.data && <Detail d={detail.data} href={href} />}</section>
        </div>
      </>}
    </div>
  </div>
}
