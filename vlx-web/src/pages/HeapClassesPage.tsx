import { useMemo } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import type { ClassHistogramRow } from '../api/types'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatBytes, formatCount, formatPercent } from '../utils/format'

export default function HeapClassesPage() {
  const s = useSession()
  const navigate = useNavigate()
  const { data, loading, error, elapsedMs } = useAsync(() => api.heapClasses(s.id), [s.id])
  const [sort, setSort] = useQueryState('sort', 'shallow')
  const [dir, setDir] = useQueryState('dir', 'desc')
  const [q, setQ] = useQueryState('q', '')
  // Filter to classes with new instances since the heap mark. Stored in the URL so reloads
  // and shared links preserve the filter. Only shown and active on snapshots captured with a mark.
  const [onlyNew, setOnlyNew] = useQueryState('new', '')
  const marked = data?.marked === true
  const showNew = marked && onlyNew === '1'

  const rows = useMemo(() => {
    if (!data) return []
    const kw = q.trim().toLowerCase()
    let filtered = kw ? data.classes.filter((c) => c.name.toLowerCase().includes(kw)) : data.classes.slice()
    if (showNew) filtered = filtered.filter((c) => (c.newCount ?? 0) > 0)
    const sign = dir === 'asc' ? 1 : -1
    filtered.sort((a, b) => {
      if (sort === 'name') return sign * a.name.localeCompare(b.name)
      const k = sort as 'count' | 'shallow' | 'retained' | 'newCount' | 'newShallow'
      return sign * ((a[k] ?? 0) - (b[k] ?? 0))
    })
    return filtered
  }, [data, sort, dir, q, showNew])

  const maxShallow = rows.length ? Math.max(...rows.slice(0, 200).map((r) => r.shallow)) : 1
  const totalShallow = data?.totalShallow ?? 1

  const columns: Column<ClassHistogramRow>[] = [
    { key: 'name', title: 'Class', sortable: true, render: (r) => <span title={r.name}>{r.name}</span> },
    {
      key: 'count',
      title: 'Instances',
      width: 110,
      align: 'right',
      sortable: true,
      render: (r) => formatCount(r.count),
    },
    {
      key: 'shallow',
      title: 'Shallow Size',
      width: 110,
      align: 'right',
      sortable: true,
      render: (r) => formatBytes(r.shallow),
    },
    {
      key: 'pct',
      title: 'Share',
      width: 140,
      render: (r) => formatPercent(r.shallow, totalShallow),
      bar: (r) => r.shallow / maxShallow,
    },
    {
      key: 'retained',
      title: 'Retained Size',
      width: 110,
      align: 'right',
      sortable: true,
      render: (r) => formatBytes(r.retained),
    },
  ]
  if (marked) {
    // Instances allocated since the heap mark. The bar shows the fraction of instances
    // that are new: a full bar with steady total count indicates complete turnover.
    columns.push(
      {
        key: 'newCount',
        title: 'New Since Mark',
        width: 130,
        align: 'right',
        sortable: true,
        render: (r) => formatCount(r.newCount ?? 0),
        bar: (r) => (r.count > 0 ? (r.newCount ?? 0) / r.count : 0),
      },
      {
        key: 'newShallow',
        title: 'New Shallow',
        width: 110,
        align: 'right',
        sortable: true,
        render: (r) => formatBytes(r.newShallow ?? 0),
      },
    )
  }
  columns.push({
    // Entry point into Heap Walker: select all instances of this class and inspect
    // incoming references. Marked snapshots also offer an entry for new instances only.
    key: 'walk',
    title: '',
    width: marked ? 180 : 100,
    render: (r) => (
      <>
        <span
          className="crumb"
          onClick={(e) => {
            e.stopPropagation()
            navigate(`/s/${s.id}/heap/walker?steps=class:${r.classId}&view=in`)
          }}
        >
          Walk Class
        </span>
        {marked && (r.newCount ?? 0) > 0 && (
          <span
            className="crumb"
            style={{ marginLeft: 8 }}
            onClick={(e) => {
              e.stopPropagation()
              navigate(`/s/${s.id}/heap/walker?steps=${encodeURIComponent(`new|ofclass:${r.classId}`)}&view=in`)
            }}
          >
            Walk New
          </span>
        )}
      </>
    ),
  })

  const onSort = (key: string) => {
    if (key === sort) setDir(dir === 'desc' ? 'asc' : 'desc')
    else {
      setSort(key)
      setDir(key === 'name' ? 'asc' : 'desc')
    }
  }

  const note = data
    ? `${formatCount(data.classes.length)} classes, ${formatCount(data.totalObjects)} objects, ${formatBytes(data.totalShallow)}` +
      (marked ? `, including ${formatCount(data.newObjects ?? 0)} new (${formatBytes(data.newShallow ?? 0)}) since mark` : '') +
      ` · fetch ${elapsedMs.toFixed(0)}ms`
    : undefined

  return (
    <div className="page">
      <PageHead title="Class Histogram" note={note} />
      <div className="toolbar">
        <Link className="btn ghost" to={`/s/${s.id}/heap/walker`}>
          Heap Walker
        </Link>
        <Field label="Filter by Class">
          <input type="search" value={q} onChange={(e) => setQ(e.target.value)} style={{ width: 260 }} placeholder="e.g. byte[] or com.demo" />
        </Field>
        {marked && (
          <label className="faint" style={{ display: 'flex', alignItems: 'center', gap: 6, fontSize: 13 }}>
            <input type="checkbox" checked={showNew} onChange={(e) => setOnlyNew(e.target.checked ? '1' : '')} />
            Show only classes with new instances since mark
          </label>
        )}
      </div>

      <StateView loading={loading} error={error} />
      {data && (
        <VirtualTable
          rows={rows}
          columns={columns}
          rowKey={(r) => r.classId}
          sortKey={sort}
          sortDesc={dir === 'desc'}
          onSort={onSort}
          onActivate={(r) => navigate(`/s/${s.id}/heap/walker?steps=class:${r.classId}&view=in`)}
          footer={<span>Showing {formatCount(rows.length)} rows · Click column headers to sort · Double-click a row to inspect in Heap Walker</span>}
        />
      )}
    </div>
  )
}
