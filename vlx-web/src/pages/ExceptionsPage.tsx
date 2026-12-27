import { api } from '../api/client'
import type { ExceptionSite } from '../api/types'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatNanos, shortenMethod } from '../utils/format'

const SORT_OPTIONS = [
  { value: 'count', label: 'Most Thrown' },
  { value: 'uncaught', label: 'Most Uncaught' },
]

/**
 * Exceptions: aggregated table keyed by (exception class, throw site).
 *
 * Unlike event-based views, individual throws are aggregated during collection so applications
 * that use exceptions for control flow do not blow up snapshot size. Rate-limiting and capacity
 * drops are surfaced in the header banner so sampled counts are not mistaken for complete totals.
 */
export default function ExceptionsPage() {
  const s = useSession()
  const [sort, setSort] = useQueryState('sort', 'count')
  const [keyword, setKeyword] = useQueryState('q', '')
  const [picked, setPicked] = useQueryState('site', '')

  const list = useAsync(() => api.exceptions(s.id, { sort, q: keyword, limit: 5000 }), [s.id, sort, keyword])
  const sites = list.data?.sites ?? []

  const columns: Column<ExceptionSite>[] = [
    {
      key: 'count',
      title: 'Count',
      width: 130,
      align: 'right',
      render: (e) => formatCount(e.count),
      bar: (e) => e.count / Math.max(1, sites[0]?.count ?? 1),
    },
    {
      key: 'uncaught',
      title: 'Uncaught',
      width: 90,
      align: 'right',
      // Render zero as a muted dot so non-zero rows stand out clearly
      render: (e) => (e.uncaughtCount > 0 ? formatCount(e.uncaughtCount) : <span className="dim">·</span>),
    },
    {
      key: 'class',
      title: 'Exception',
      width: 260,
      render: (e) => <span title={e.exceptionClass}>{shortenMethod(e.exceptionClass)}</span>,
    },
    {
      key: 'site',
      title: 'Throw Site',
      render: (e) => (
        <span title={`${e.throwSite}\n${e.sourceFile || 'Unknown source file'} · BCI ${e.location}`}>
          {shortenMethod(e.throwSite)}
        </span>
      ),
    },
    { key: 'first', title: 'First Seen', width: 100, align: 'right', render: (e) => formatNanos(e.firstNanos) },
    { key: 'last', title: 'Last Seen', width: 100, align: 'right', render: (e) => formatNanos(e.lastNanos) },
  ]

  const d = list.data
  const note = d
    ? `${formatCount(d.siteCount)} throw sites, ${formatCount(d.totalCount)} total throws (${formatCount(d.totalUncaught)} uncaught)`
    : undefined

  return (
    <div className="page">
      <PageHead title="Exceptions" note={note} />

      <div className="toolbar">
        <Field label="Sort">
          <Select value={sort} onChange={setSort} options={SORT_OPTIONS} />
        </Field>
        <Field label="Filter">
          <input
            type="search"
            value={keyword}
            placeholder="e.g. NumberFormat"
            style={{ width: 220 }}
            onChange={(e) => setKeyword(e.target.value)}
          />
        </Field>
      </div>

      <StateView loading={list.loading} error={list.error} />

      {d && !d.enabled && (
        <div className="notice">
          Exception recording was not enabled for this snapshot. Pass <code>exceptions=true</code> in
          agent options to enable it.
          <br />
          It is off by default because enabling JVM exception events adds overhead to every thrown
          exception (increasing throw latency from ~0.7 µs to ~3.3 µs), even when rate-limited.
        </div>
      )}

      {d && d.enabled && (d.dropped > 0 || d.overCapacity > 0) && (
        <div className="notice">
          Partial data: {formatCount(d.seen)} throws observed, {formatCount(d.dropped)} dropped by rate limit
          {d.overCapacity > 0 ? `, and ${formatCount(d.overCapacity)} dropped because the throw-site capacity limit was reached` : ''}.
          Current limit: {formatCount(d.maxPerSecond)}/s (configure via <code>maxexceptionspersecond=</code>).
        </div>
      )}

      {d && d.enabled && (
        <div className="split">
          <div className="left">
            <VirtualTable
              rows={sites}
              columns={columns}
              rowKey={(e) => e.index}
              selectedKey={picked === '' ? undefined : Number(picked)}
              onSelect={(e) => setPicked(String(e.index))}
            />
          </div>
          <div className="right">
            <div className="section-title" style={{ marginTop: 0 }}>
              Selected Throw Site
            </div>
            {picked === '' ? (
              <div className="faint">Select a row on the left to view the stack trace of its first throw.</div>
            ) : (
              <SiteDetail sessionId={s.id} index={Number(picked)} />
            )}
          </div>
        </div>
      )}
    </div>
  )
}

/** Detail pane for a throw site: metadata and stack trace of the first recorded throw. */
function SiteDetail({ sessionId, index }: { sessionId: string; index: number }) {
  const { data, loading, error } = useAsync(() => api.exceptionSite(sessionId, index), [sessionId, index])

  if (loading) return <div className="notice">Loading...</div>
  if (error) return <div className="notice error">Failed to load: {error}</div>
  if (!data) return null

  return (
    <>
      <dl className="kv">
        <dt>Exception</dt>
        <dd title={data.exceptionClass}>{data.exceptionClass}</dd>
        <dt>Throw Site</dt>
        <dd title={data.throwSite}>{data.throwSite}</dd>
        <dt>Source File</dt>
        <dd>{data.sourceFile || <span className="faint">Unavailable</span>}</dd>
        <dt>Count</dt>
        <dd>{formatCount(data.count)}</dd>
        <dt>Uncaught</dt>
        <dd>{formatCount(data.uncaughtCount)}</dd>
        <dt>First Seen</dt>
        <dd>{formatNanos(data.firstNanos)}</dd>
        <dt>Last Seen</dt>
        <dd>{formatNanos(data.lastNanos)}</dd>
      </dl>
      <div className="section-title">First Throw Stack Trace</div>
      {/* Only the first stack trace per throw site is kept so snapshot size stays bounded */}
      {data.stack.length === 0 ? (
        <div className="faint">No stack trace captured (disabled when probestack=0).</div>
      ) : (
        <ol className="stack">
          {data.stack.map((f, i) => (
            <li key={i} title={`${f.className}.${f.methodName}${f.signature}`}>
              {shortenMethod(`${f.className}.${f.methodName}`)}
              {f.sourceFile ? <span className="dim"> {f.sourceFile}</span> : null}
            </li>
          ))}
        </ol>
      )}
    </>
  )
}
