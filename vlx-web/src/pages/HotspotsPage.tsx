import { Fragment, useEffect, useMemo, useState } from 'react'
import { api } from '../api/client'
import type { Backtrace } from '../api/types'
import SamplingQualityBar from '../components/SamplingQualityBar'
import ViewFilterBar from '../components/ViewFilterBar'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useMethodFilters } from '../components/methodFilters'
import { useAsync } from '../hooks/useAsync'
import { useQueryPatch, useQueryState } from '../hooks/useQueryState'
import { formatCount, formatPercent, formatValue, shortenMethod } from '../utils/format'
import { buildTreeIndex, flattenVisible, node } from '../utils/tree'
import { AGGREGATION_OPTIONS, THREAD_STATE_OPTIONS } from './CallTreePage'

/**
 * Clickable table header. Clicking the active column flips its direction; clicking
 * another column switches the sort key.
 *
 * Sorting is performed server-side across the full dataset, so ascending order returns
 * the true smallest entries rather than reversing a truncated top-100 slice.
 */
function SortHead({
  label,
  active,
  desc,
  align = 'right',
  onClick,
  width,
}: {
  label: string
  active: boolean
  desc: boolean
  align?: 'left' | 'right'
  onClick: () => void
  width?: number
}) {
  return (
    <th
      className={align === 'right' ? 'num sortable' : 'sortable'}
      style={width ? { width } : undefined}
      aria-sort={active ? (desc ? 'descending' : 'ascending') : 'none'}
      onClick={onClick}
    >
      {label}
      {active && <span className="faint">{desc ? ' ↓' : ' ↑'}</span>}
    </th>
  )
}

// Default sort direction on first click: largest-first for numeric columns, A-Z for names
const FIRST_ORDER: Record<string, string> = { name: 'asc', self: 'desc', total: 'desc', count: 'desc' }

/** Hot Spots table. Expanding a row loads its backtrace (callers invoking that method). */
export default function HotspotsPage({ kind }: { kind: 'cpu' | 'alloc' }) {
  const s = useSession()
  const unit = kind === 'cpu' ? 'nanos' : 'bytes'
  const [threadState, setThreadState] = useQueryState('threadState', 'runnable')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [sort] = useQueryState('sort', 'self')
  const [order] = useQueryState('order', 'desc')
  // Patch sort key and direction together so a second setter call does not overwrite the
  // first with stale search params
  const patchSort = useQueryPatch()
  const [openMethod, setOpenMethod] = useQueryState('method', '')
  const [view] = useQueryState('view', '')
  const [viewMode] = useQueryState('viewMode', 'contains')
  const [filters] = useMethodFilters(s.id)

  const { data, loading, error, elapsedMs } = useAsync(
    () => {
      const q = { threadState, aggregation, sort, order, filters, view, viewMode }
      return kind === 'cpu' ? api.cpuHotspots(s.id, q) : api.allocHotspots(s.id, q)
    },
    [s.id, kind, threadState, aggregation, sort, order, filters, view, viewMode],
  )

  const [backtrace, setBacktrace] = useState<Backtrace | null>(null)
  const [btLoading, setBtLoading] = useState(false)

  useEffect(() => {
    if (openMethod === '') {
      setBacktrace(null)
      return
    }
    let alive = true
    setBtLoading(true)
    const id = Number(openMethod)
    // Apply the same method filters and metric basis (self vs. total) so the expanded
    // backtrace matches the hot spots table above
    const q = { threadState, aggregation, filters, measure: sort === 'self' ? 'self' : 'total' }
    const p = kind === 'cpu' ? api.cpuBacktrace(s.id, id, q) : api.allocBacktrace(s.id, id, q)
    p.then((bt) => alive && setBacktrace(bt)).finally(() => alive && setBtLoading(false))
    return () => {
      alive = false
    }
  }, [openMethod, s.id, kind, threadState, aggregation, filters, sort])

  // Backtraces are shallow enough to flatten eagerly without virtual scrolling
  const btRows = useMemo(() => {
    if (!backtrace) return null
    const idx = buildTreeIndex(backtrace)
    const all = new Set<number>()
    for (let i = 0; i < idx.count; i++) all.add(i)
    const rows = flattenVisible(idx, all)
    return { idx, rows }
  }, [backtrace])

  const total = data?.totalWeight ?? 1

  // Share is the percentage of self time, so both columns produce the same order.
  // Show the sort arrow only on whichever of the two columns was clicked.
  const [pctArrow, setPctArrow] = useState(false)

  const sortBy = (next: string) => {
    const dir = next === sort ? (order === 'desc' ? 'asc' : 'desc') : (FIRST_ORDER[next] ?? 'desc')
    // Omit default values from the query string to keep URLs clean
    patchSort({ sort: next === 'self' ? '' : next, order: dir === 'desc' ? '' : dir })
  }
  const head = (label: string, key: string, width?: number, align?: 'left' | 'right') => {
    const isPct = label === 'Share'
    return (
      <SortHead
        label={label}
        active={sort === key && (key !== 'self' || isPct === pctArrow)}
        desc={order === 'desc'}
        align={align}
        onClick={() => {
          if (key === 'self') setPctArrow(isPct)
          sortBy(key)
        }}
        width={width}
      />
    )
  }

  return (
    <div className="page">
      <PageHead
        title={kind === 'cpu' ? 'Hot Spots' : 'Allocation Hot Spots'}
        note={data ? `${data.hotspots.length} methods · fetch ${elapsedMs.toFixed(0)}ms` : undefined}
      />
      {kind === 'cpu' && <SamplingQualityBar sessionId={s.id} />}
      <div className="toolbar">
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Aggregation">
          <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
        </Field>
        <ViewFilterBar sessionId={s.id} filters={filters} />
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />
        {data && (
          <div className="table-scroll" tabIndex={0} role="region" aria-label="Hot Spots table">
          <table className="tbl">
            <thead>
              <tr>
                <th style={{ width: 24 }} />
                {head('Method', 'name', undefined, 'left')}
                {head(kind === 'cpu' ? 'Self Time' : 'Allocated Bytes', 'self', 120)}
                {head('Share', 'self', 160, 'left')}
                {head('Total', 'total', 110)}
                {head('Count', 'count', 90)}
              </tr>
            </thead>
            <tbody>
              {data.hotspots.map((h) => {
                const open = openMethod === String(h.methodId)
                return (
                  <Fragment key={h.methodId}>
                    <tr
                      className={open ? 'selected' : undefined}
                      onClick={() => setOpenMethod(open ? '' : String(h.methodId))}
                      style={{ cursor: 'pointer' }}
                    >
                      <td className="faint">{open ? '▼' : '▶'}</td>
                      <td title={h.name}>
                        {shortenMethod(h.name)}
                        <span className="mcls">{h.cls}</span>
                      </td>
                      <td className="num">{formatValue(h.self, unit)}</td>
                      <td className="barcell">
                        <span className="barfill" style={{ width: `${Math.min(100, (h.self / total) * 100)}%` }} />
                        <span className="barlabel">{formatPercent(h.self, total)}</span>
                      </td>
                      <td className="num dim">{formatValue(h.total, unit)}</td>
                      <td className="num dim">{formatCount(h.count)}</td>
                    </tr>
                    {open && (
                      <tr>
                        <td colSpan={6} style={{ background: 'var(--bg-panel)', whiteSpace: 'normal' }}>
                          {btLoading && <span className="faint">Loading backtrace…</span>}
                          {!btLoading && btRows && (
                            <div style={{ padding: '4px 0 8px' }}>
                              <div className="faint" style={{ marginBottom: 4 }}>
                                Callers (further down is closer to the call chain root)
                              </div>
                              {Array.from({ length: btRows.rows.count }).map((_, i) => {
                                const id = btRows.rows.ids[i]
                                const n = node(btRows.idx, id)
                                if (!n) return null
                                const d = btRows.rows.depths[i]
                                return (
                                  <div
                                    key={id}
                                    style={{
                                      paddingLeft: d * 16,
                                      fontFamily: 'var(--mono)',
                                      fontSize: 12,
                                      lineHeight: '19px',
                                    }}
                                    title={n.name}
                                  >
                                    <span className="dim">{formatPercent(n.total, btRows.idx.totalWeight)}</span>{' '}
                                    <span>{shortenMethod(n.name)}</span>{' '}
                                    <span className="faint">{formatValue(n.total, unit)}</span>
                                  </div>
                                )
                              })}
                            </div>
                          )}
                        </td>
                      </tr>
                    )}
                  </Fragment>
                )
              })}
            </tbody>
          </table>
          </div>
        )}
      </div>
    </div>
  )
}
