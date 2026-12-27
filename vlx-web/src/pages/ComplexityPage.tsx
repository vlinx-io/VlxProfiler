import { useEffect, useState } from 'react'
import type { FormEvent } from 'react'
import { Link, useLocation, useNavigate, useParams, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { ComplexityAnalysis, ComplexityCatalog, ComplexityConfig, ComplexityModel } from '../api/complexity'
import { useSession } from '../components/SessionShell'
import NumericScatter from '../components/NumericScatter'
import { useRemoteResource } from '../hooks/useRemoteResource'
import { formatExactCount, formatExactNanos } from '../utils/exactInteger'
import { recordingHref } from '../utils/recordingUrl'

const REASONS: Record<string, string> = { INSUFFICIENT_SAMPLES: 'Insufficient samples', ALL_N_EQUAL: 'All input sizes are identical', ALL_ZERO_DURATION: 'All durations are zero', OUTSIDE_MODEL_DOMAIN: 'Input size outside model domain', DEGENERATE_FEATURE: 'Degenerate model feature', NON_FINITE_RESULT: 'Non-finite result', CONSTANT_RESPONSE: 'Constant duration; R² is undefined', NO_COMPLEXITY_DATA: 'Snapshot contains no complexity data', NO_AGENT_CAPABILITY: 'Agent does not provide complexity capability', BRIDGE_UNAVAILABLE: 'Capture bridge unavailable' }
const reason = (value: string | null) => value ? `${REASONS[value] ?? value} (${value})` : 'None'
const configKey = (c: ComplexityConfig) => `${c.configId}:${c.configVersion}`
const methodName = (c: { className: string; methodName: string; descriptor: string }) => `${c.className}.${c.methodName}${c.descriptor}`
function Real({ value, unit = '' }: { value: number | null | undefined; unit?: string }) {
  return <>{value == null ? 'N/A' : `${value.toLocaleString('en-US', { maximumSignificantDigits: 8 })}${unit ? ` ${unit}` : ''}`}</>
}
function Metrics({ a, model }: { a: ComplexityAnalysis; model?: ComplexityModel }) {
  return <>
    <h2>Model & Fit Quality</h2><p>{a.status} · {reason(a.reason)}</p>
    <dl className="recording-metrics">
      <div><dt>Samples / Distinct n</dt><dd>{formatExactCount(a.sampleCount)} / {formatExactCount(a.distinctNCount)}</dd></div>
      <div><dt>Observed n Range</dt><dd>{a.minN ?? 'N/A'}-{a.maxN ?? 'N/A'}</dd></div>
      <div><dt>Excluded Exceptional / Rejected</dt><dd>{formatExactCount(a.excludedExceptional)} / {formatExactCount(a.rejectedSamples)}</dd></div>
    </dl>
    {model ? <><h3>{model.model}</h3><p>{model.status} · {reason(model.reason)}</p><dl className="recording-metrics">
      <div><dt>Intercept</dt><dd><Real value={model.interceptNanos} unit="ns" /></dd></div><div><dt>Coefficient</dt><dd><Real value={model.coefficient} unit={model.coefficientUnit} /></dd></div>
      <div><dt>Weighted R²</dt><dd><Real value={model.rSquared} /></dd></div><div><dt>RMSE</dt><dd><Real value={model.rmseNanos} unit="ns" /></dd></div><div><dt>Residual Sum of Squares</dt><dd><Real value={model.residualSumSquares} unit="ns²" /></dd></div>
      <div><dt>Applicable Observed Range</dt><dd>{model.minN ?? 'N/A'}-{model.maxN ?? 'N/A'}</dd></div>
    </dl></> : <div className="notice">No usable model was selected by the backend; see per-model failure reasons below.</div>}
    <p className="faint">{a.warning}</p>
  </>
}
function ConfigForm({ existing, catalog, writable, submit }: { existing: ComplexityConfig | null; catalog: ComplexityCatalog; writable: boolean; submit: (fields: { className: string; methodName: string; descriptor: string; scaleExpression: string }, expectedVersion?: string) => Promise<void> }) {
  const [fields, setFields] = useState(() => ({ className: existing?.className ?? '', methodName: existing?.methodName ?? '', descriptor: existing?.descriptor ?? '', scaleExpression: existing?.scaleExpression ?? '' }))
  const [baseVersion] = useState(existing?.configVersion)
  const [error, setError] = useState('')
  async function save(e: FormEvent) {
    e.preventDefault(); setError('')
    try { await submit(fields, baseVersion) } catch (e) { setError(e instanceof Error ? e.message : String(e)) }
  }
  return <form className="recording-form" onSubmit={save}>
    {([['className', 'Fully Qualified Class Name'], ['methodName', 'Method Name'], ['descriptor', 'JVM Descriptor'], ['scaleExpression', 'Input Size Expression']] as const).map(([key, label]) => <label className="field" key={key}>{label}<input name={key} required value={fields[key]} disabled={!writable} maxLength={key === 'scaleExpression' ? catalog.maxExpressionLength : undefined} onChange={e => setFields({ ...fields, [key]: e.target.value })} /></label>)}
    <p className="faint">Parameter indices exclude this; rule and method validation run on the backend. Supported syntax: {catalog.ruleSyntax}</p>
    {existing && <p>Draft based on version {baseVersion} · current backend version {existing.configVersion} · coverage {existing.coverage}. Saving sends the draft base version for backend conflict detection.</p>}{existing && existing.configVersion !== baseVersion && <div className="notice">Backend configuration has changed. Your draft is preserved; review the newer version before saving, as the backend checks for version conflicts.</div>}
    {error && <div className="notice error" role="alert">{error}. The configuration may have been saved without full instrumentation coverage; refresh status to verify.</div>}
    <button className="btn" type="submit" disabled={!writable}>Save Configuration</button>
  </form>
}

export default function ComplexityPage() {
  const session = useSession(), location = useLocation(), navigate = useNavigate()
  const route = useParams(), [params, setParams] = useSearchParams()
  const base = `/s/${encodeURIComponent(session.id)}/cpu/complexity`
  const editing = Boolean(route.configId), creating = location.pathname.endsWith('/configs/new'), formPage = editing || creating
  const [refresh, setRefresh] = useState(0), [busy, setBusy] = useState(false), [commandError, setCommandError] = useState('')
  const status = useRemoteResource(`complexity:${session.id}`, () => api.complexityStatus(session.id), refresh)
  const s = status.data, catalog = s?.catalog
  const configId = params.get('configId') ?? '', version = params.get('version') ?? ''
  const generation = params.get('generation') ?? s?.generation ?? ''
  const configs = s?.configs ?? []
  const focused = configs.find(c => String(c.configId) === configId && (version ? c.configVersion === version : c.active))
  const edit = useRemoteResource(`${session.id}:edit:${route.configId ?? ''}`, () => editing ? api.complexityConfig(session.id, route.configId!) : Promise.resolve(null), refresh)
  const filters: Record<string, string | undefined> = { configId: configId || undefined, version: version || undefined, generation: generation || undefined }
  for (const key of ['bucketWidth', 'includeExceptional', 'minN', 'maxN']) filters[key] = params.get(key) ?? undefined
  const analysis = useRemoteResource(`${session.id}:analysis:${JSON.stringify(filters)}:${Boolean(s?.available)}`, () => s?.available && configId ? api.complexityAnalysis(session.id, filters) : Promise.resolve(null), refresh)
  const sampleQuery = { ...filters, sort: params.get('sort') ?? undefined, order: params.get('order') ?? undefined, windowSequence: params.get('windowSequence') ?? undefined, after: params.get('after') ?? undefined, limit: params.get('limit') ?? undefined }
  const samples = useRemoteResource(`${session.id}:samples:${JSON.stringify(sampleQuery)}:${Boolean(s?.available)}`, () => s?.available && configId ? api.complexitySamples(session.id, sampleQuery) : Promise.resolve(null), refresh)
  const comparisons = (params.get('compare') ?? '').split(',').filter(Boolean)
  const chosen = configs.filter(c => comparisons.includes(configKey(c)) && configKey(c) !== (focused && configKey(focused)))
  const comparePage = Math.max(0, Number.parseInt(params.get('comparePage') ?? '0', 10) || 0)
  const visible = chosen.slice(comparePage * 7, comparePage * 7 + 7)
  const comparisonKey = visible.map(configKey).join(',')
  const compareData = useRemoteResource(`${session.id}:compare:${comparisonKey}:${JSON.stringify(sampleQuery)}`, async () => {
    if (!s?.available) return []
    return Promise.all(visible.map(async c => {
      try { return { config: c, data: await api.complexitySamples(session.id, { ...sampleQuery, after: undefined, windowSequence: undefined, configId: c.configId, version: c.configVersion }), error: null } }
      catch (e) { return { config: c, data: null, error: e instanceof Error ? e.message : String(e) } }
    }))
  }, refresh)
  useEffect(() => { if (session.kind !== 'live') return; const timer = window.setInterval(() => setRefresh(v => v + 1), 5000); return () => window.clearInterval(timer) }, [session.id, session.kind])
  const writable = Boolean(s?.available && s.controlAvailable && s.connected && !s.readOnly && !s.stale && !status.loading && !busy)
  const href = (changes: Record<string, string | null>, path = base) => recordingHref(path, params, { generation: generation || null, ...changes })
  async function control(command: 'start' | 'stop' | 'clear') {
    if (!writable) return
    setBusy(true); setCommandError('')
    try {
      const reply = await api.complexityCommand(session.id, command)
      if (!reply.confirmed) throw new Error('Target JVM did not confirm the command')
      const next = new URLSearchParams(params); for (const k of ['generation', 'windowSequence', 'after', 'back']) next.delete(k)
      setParams(next); setRefresh(v => v + 1)
    } catch (e) { setCommandError(e instanceof Error ? e.message : String(e)); setRefresh(v => v + 1) }
    finally { setBusy(false) }
  }
  async function save(fields: { className: string; methodName: string; descriptor: string; scaleExpression: string }, expectedVersion?: string) {
    if (!writable || editing && !edit.data) throw new Error('Backend configuration is unavailable or read-only')
    const versionForSave = editing ? expectedVersion : '0'
    if (!versionForSave) throw new Error('Draft is missing the backend configuration version and cannot be saved')
    setBusy(true)
    try {
      const result = await api.complexitySaveConfig(session.id, editing ? route.configId! : null, { ...fields, expectedVersion: versionForSave })
      if (!result.confirmed) throw new Error('Target JVM did not confirm the configuration')
      navigate(recordingHref(base, params, { configId: String(result.configId), version: result.configVersion, generation: null, windowSequence: null, after: null, back: null })); setRefresh(v => v + 1)
    } finally { setRefresh(v => v + 1); setBusy(false) }
  }
  async function remove() {
    if (!writable || !focused?.active) return
    setBusy(true); setCommandError('')
    try { await api.complexityDeleteConfig(session.id, String(focused.configId), focused.configVersion); setRefresh(v => v + 1) }
    catch (e) { setCommandError(e instanceof Error ? e.message : String(e)) }
    finally { setBusy(false) }
  }
  async function capacity(e: FormEvent<HTMLFormElement>) {
    e.preventDefault(); if (!writable) return
    const value = String(new FormData(e.currentTarget).get('capacity') ?? '')
    setBusy(true); setCommandError('')
    try { await api.complexityCapacity(session.id, value); setRefresh(v => v + 1) }
    catch (e) { setCommandError(e instanceof Error ? e.message : String(e)) }
    finally { setBusy(false) }
  }
  function filter(e: FormEvent<HTMLFormElement>) {
    e.preventDefault(); const values = new FormData(e.currentTarget), next = new URLSearchParams(params)
    for (const k of ['bucketWidth', 'includeExceptional', 'minN', 'maxN', 'limit', 'sort', 'order']) { const value = String(values.get(k) ?? ''); value ? next.set(k, value) : next.delete(k) }
    for (const k of ['after', 'back', 'windowSequence']) next.delete(k)
    setParams(next)
  }
  const selectedModel = params.get('model') ?? analysis.data?.selectedModel ?? ''
  const model = analysis.data?.models.find(m => m.model === selectedModel)
  const series = [samples.data && { id: configId, label: focused ? methodName(focused) : `Config ${configId}`, points: samples.data.samples.map(p => ({ x: p.n, y: p.durationNanos, weight: p.weight })) }, ...(compareData.data ?? []).filter(d => d.data).map(d => ({ id: configKey(d.config), label: methodName(d.config), points: d.data!.samples.map(p => ({ x: p.n, y: p.durationNanos, weight: p.weight })) }))].filter((s): s is NonNullable<typeof s> => Boolean(s))
  const back = (params.get('back') ?? '').split(',').filter(Boolean)
  const bucketPage = Math.max(0, Number.parseInt(params.get('bucketPage') ?? '0', 10) || 0)
  return <div className="page recording-page">
    <header className="page-head"><div><h1 className="page-title">Complexity Analysis</h1><p className="page-note">Empirical curve fitting of input size vs. wall-clock duration; does not prove algorithmic complexity.</p></div><nav className="recording-controls"><Link to={formPage ? href({}) : href({}, `${base}/configs/new`)}>{formPage ? 'Back to Analysis' : 'New Method Config'}</Link><button className="btn" onClick={() => setRefresh(v => v + 1)} disabled={busy}>Refresh</button></nav></header>
    <div className="page-scroll recording-content">
      {status.loading && <div className="notice">Loading Complexity Analysis status...</div>}{status.error && <div className="notice error" role="alert">Complexity Analysis unavailable: {status.error}. Controls are disabled.</div>}
      {s && <section className="card recording-panel"><div className="recording-controls"><strong>{s.available ? `${s.readOnly ? 'At snapshot save: ' : s.stale ? 'Before disconnect: ' : ''}${s.recording ? 'Recording' : 'Stopped'}` : reason(s.reason)}</strong><span>{s.readOnly ? 'Snapshot · Read-only' : s.stale ? 'Disconnected · Stale · Read-only' : 'Live Session'}</span><button className="btn" disabled={!writable || s.recording} onClick={() => control('start')}>Start</button><button className="btn" disabled={!writable || !s.recording} onClick={() => control('stop')}>Stop</button><button className="btn" disabled={!writable} onClick={() => control('clear')}>Clear</button></div>
        {s.available ? <><dl className="recording-metrics">{([['generation', 'Generation'], ['retained', 'Retained Samples'], ['capacity', 'Capacity'], ['dropped', 'Capacity Dropped'], ['extractionFailures', 'Scale Extraction Failures'], ['exceptionalCalls', 'Exceptional Calls'], ['discardedInFlight', 'Discarded In-Flight'], ['inFlight', 'In-Flight']] as const).map(([key, label]) => <div key={key}><dt>{label}</dt><dd>{s[key] == null ? 'Not recorded' : formatExactCount(s[key])}</dd></div>)}</dl>{s.truncated && <div className="notice">Capacity reached: earliest completed samples were retained and subsequent completions were dropped; results cover only the retained window.</div>}</> : <div className="notice">Complexity Analysis data is unavailable for this session. Results and controls require an active capability and capture bridge.{s.capabilityReason && <span> {s.capabilityReason}</span>}</div>}
        {catalog && <form className="recording-controls" onSubmit={capacity}><label>Sample Capacity <input key={`${session.id}:${s.capacity}`} name="capacity" inputMode="numeric" defaultValue={s.capacity ?? ''} disabled={!writable} placeholder={`Default ${catalog.defaultSampleCapacity}`} /></label><button className="btn" type="submit" disabled={!writable || s.recording || s.retained !== '0'}>Update Capacity</button><span className="faint">Stop and clear first; backend maximum {catalog.maxSampleCapacity}.</span></form>}
        {generation && s.generation && generation !== s.generation && <div className="notice error">The generation in the URL is stale. <Link to={href({ generation: s.generation, after: null, back: null })}>Load current generation</Link></div>}
      </section>}
      {commandError && <div className="notice error" role="alert">Operation failed: {commandError}</div>}
      {formPage && <section className="card recording-panel"><h2>{editing ? 'Edit Method Configuration' : 'New Method Configuration'}</h2>{edit.loading && editing && <div className="notice">Loading current configuration...</div>}{edit.error && <div className="notice error">Configuration unavailable: {edit.error}</div>}{catalog && (!editing || edit.data) && <ConfigForm key={route.configId ?? 'new'} existing={edit.data} catalog={catalog} writable={writable && !edit.loading} submit={save} />}{!catalog && <div className="notice">Catalog and defaults are not yet available from the backend; saving is disabled.</div>}</section>}
      {!formPage && s?.available && catalog && <>
        <section className="card recording-panel"><h2>Methods & Configuration Versions</h2>{!configs.length && <div className="notice">No method configurations yet. <Link to={href({}, `${base}/configs/new`)}>Create a configuration</Link> before starting a recording.</div>}
          <div className="recording-table"><table className="tbl"><thead><tr><th>Compare</th><th>Method / Version</th><th>Scale Expression</th><th>Coverage / Samples</th><th>Config</th></tr></thead><tbody>{configs.map(c => <tr key={configKey(c)}><td><input aria-label={`Compare ${methodName(c)} version ${c.configVersion}`} type="checkbox" checked={comparisons.includes(configKey(c))} onChange={e => setParams(new URLSearchParams(href({ compare: (e.target.checked ? [...comparisons, configKey(c)] : comparisons.filter(k => k !== configKey(c))).join(','), comparePage: null }).split('?')[1]))} /></td><td><Link to={href({ configId: String(c.configId), version: c.configVersion, model: null, after: null, back: null, windowSequence: null })}>{methodName(c)} · v{c.configVersion}{c.active ? '' : ' (historical)'}</Link></td><td>{c.scaleExpression}</td><td>{c.coverage} · {formatExactCount(c.sampleCount)}</td><td>{c.active ? <Link to={href({}, `${base}/configs/${c.configId}/edit`)}>Edit</Link> : 'Historical read-only'}</td></tr>)}</tbody></table></div>
        </section>
        <section className="card recording-panel"><h2>Analysis Scope</h2><form className="recording-filter" key={params.toString()} onSubmit={filter}>
          {([['bucketWidth', 'Display Bucket Width'], ['minN', 'Min n'], ['maxN', 'Max n'], ['limit', 'Samples per Page']] as const).map(([key, label]) => <label className="field" key={key}>{label}<input name={key} defaultValue={params.get(key) ?? ''} placeholder={key === 'bucketWidth' ? catalog.defaultBucketWidth : key === 'limit' ? String(catalog.defaultPageLimit) : undefined} /></label>)}
          <label className="field">Exceptional Samples<select name="includeExceptional" defaultValue={params.get('includeExceptional') ?? String(catalog.defaultIncludeExceptional)}><option value="false">Exclude</option><option value="true">Include</option></select></label>{catalog.sampleSorts && <label className="field">Sample Sort<select name="sort" defaultValue={params.get('sort') ?? catalog.defaultSampleSort}>{catalog.sampleSorts.map(o => <option key={o.id} value={o.id}>{o.label}</option>)}</select></label>}{catalog.sampleOrders && <label className="field">Order<select name="order" defaultValue={params.get('order') ?? catalog.defaultSampleOrder}>{catalog.sampleOrders.map(o => <option key={o.id} value={o.id}>{o.label}</option>)}</select></label>}<button className="btn" type="submit">Apply Scope</button>
        </form><p className="faint">Rules, bucketing, and curve fitting run on the backend; changing display bucket width does not alter the fit. {catalog.rSquaredExplanation}</p></section>
        {!configId && <div className="notice">Select a method version to inspect its analysis, or check other versions to compare their first bounded sample page.</div>}
        {configId && <><div className="recording-grid"><section className="card recording-panel"><div className="recording-controls"><h2>Method Samples</h2><label>Plot <select value={params.get('plot') ?? 'scatter'} onChange={e => setParams(new URLSearchParams(href({ plot: e.target.value }).split('?')[1]))}><option value="scatter">Scatter</option><option value="bubble">Bubble</option></select></label></div>
          {samples.loading && <div className="notice">Loading sample page...</div>}{samples.error && <div className="notice error">Samples unavailable: {samples.error}. If the cursor or window expired, <Link to={href({ generation: null, windowSequence: null, after: null, back: null })}>reload the first page</Link>.</div>}{compareData.loading && visible.length > 0 && <div className="notice">Loading comparison methods...</div>}{compareData.data?.filter(d => d.error).map(d => <div className="notice error" key={configKey(d.config)}>{methodName(d.config)}: {d.error}</div>)}
          {(samples.data || compareData.data?.some(d => d.data)) && <NumericScatter series={series} bubbles={params.get('plot') === 'bubble'} />}<p className="faint">Plots the current bounded sample page of the focused method alongside the first page of up to 7 comparison methods (8 total); paginate for more. Raw n, duration, and weight retain exact decimal integers.</p>
          {chosen.length > 7 && <nav className="recording-pagination">{comparePage > 0 && <Link to={href({ comparePage: String(comparePage - 1) })}>Previous Methods</Link>}{(comparePage + 1) * 7 < chosen.length && <Link to={href({ comparePage: String(comparePage + 1) })}>Next Methods</Link>}</nav>}
          {analysis.data?.chartPrecisionLimited && <div className="notice">Backend reported chart precision limits. Plotted coordinates are approximate while tooltips keep exact integers and fit parameters remain backend finite reals.</div>}
          {samples.data && <nav className="recording-pagination"><Link to={href({ after: null, back: null, windowSequence: null })}>First Page</Link>{back.length > 0 && <Link to={href({ after: back[back.length - 1], back: back.slice(0, -1).join(',') })}>Previous Page</Link>}{samples.data.hasMore && <Link to={href({ after: samples.data.nextAfter, windowSequence: samples.data.windowSequence ?? null, back: [...back, params.get('after') ?? '0'].join(',') })}>Next Page</Link>}<span>{samples.data.samples.length} samples on page</span></nav>}
        </section><section className="card recording-panel">{analysis.loading && <div className="notice">Loading backend analysis...</div>}{analysis.error && <div className="notice error">Analysis failed: {analysis.error}</div>}{analysis.data && <><label>Model <select value={selectedModel} onChange={e => setParams(new URLSearchParams(href({ model: e.target.value }).split('?')[1]))}>{!selectedModel && <option value="">No model selected</option>}{catalog.models.map(m => <option key={m.id} value={m.id}>{m.id} · {m.basis}</option>)}</select></label><Metrics a={analysis.data} model={model} /><p className="faint">{catalog.models.find(m => m.id === selectedModel)?.formula} · Parameter domain: {catalog.models.find(m => m.id === selectedModel)?.parameterDomain} · n≥{catalog.models.find(m => m.id === selectedModel)?.minimumN ?? 'N/A'}</p></>}
        </section></div>
          {analysis.data && <section className="card recording-panel"><h2>Model Comparison & Failure Reasons</h2><div className="recording-table"><table className="tbl"><thead><tr><th>Model</th><th>Status / Reason</th><th>R²</th><th>RMSE (ns)</th></tr></thead><tbody>{analysis.data.models.map(m => <tr key={m.model}><td><Link to={href({ model: m.model })}>{m.model}</Link></td><td>{m.status} · {reason(m.reason)}</td><td><Real value={m.rSquared} /></td><td><Real value={m.rmseNanos} /></td></tr>)}</tbody></table></div></section>}
          {analysis.data && <section className="card recording-panel"><h2>Backend Display Buckets</h2><p className="faint">Bucket width {analysis.data.bucketWidth}; {analysis.data.buckets.length} buckets total. Mean and standard deviation are backend weighted reals; ranges and counts remain exact integers.</p><div className="recording-table"><table className="tbl"><thead><tr><th>Bucket / Observed n Range</th><th>Weighted Count</th><th>Mean / Std Dev (ns)</th><th>Min / Max Duration</th></tr></thead><tbody>{analysis.data.buckets.slice(bucketPage * 100, (bucketPage + 1) * 100).map(b => <tr key={b.lowerN}><td>{b.lowerN}-{b.upperN} / {b.minN}-{b.maxN}</td><td>{b.count}</td><td><Real value={b.meanNanos} /> / <Real value={b.standardDeviationNanos} /></td><td>{formatExactNanos(b.minNanos)} / {formatExactNanos(b.maxNanos)}</td></tr>)}</tbody></table></div><nav className="recording-pagination">{bucketPage > 0 && <Link to={href({ bucketPage: String(bucketPage - 1) })}>Previous Buckets</Link>}{(bucketPage + 1) * 100 < analysis.data.buckets.length && <Link to={href({ bucketPage: String(bucketPage + 1) })}>Next Buckets</Link>}</nav></section>}
          {samples.data && <section className="card recording-panel"><h2>Raw Samples on Page</h2><div className="recording-table"><table className="tbl"><thead><tr><th>Seq / Gen</th><th>n</th><th>Duration</th><th>Weight</th><th>Thread / Outcome</th></tr></thead><tbody>{samples.data.samples.map(p => <tr key={p.sequence}><td>{p.sequence} / {p.generation}</td><td>{p.n}</td><td title={`${p.durationNanos} ns`}>{formatExactNanos(p.durationNanos)}</td><td>{p.weight}</td><td>{p.threadId} · {p.exceptional ? 'Exceptional' : 'Normal'}</td></tr>)}</tbody></table></div></section>}
          {focused?.active && <section className="card recording-panel"><h2>Active Configuration</h2><p className="recording-method">{methodName(focused)} · v{focused.configVersion} · {focused.coverage}</p><div className="recording-controls"><Link to={href({}, `${base}/configs/${focused.configId}/edit`)}>Edit Configuration</Link><button className="btn" disabled={!writable} onClick={remove}>Delete Active Configuration</button></div><p className="faint">Historical results are retained after deletion and remain accessible by explicit version.</p></section>}
        </>}
      </>}
    </div>
  </div>
}
