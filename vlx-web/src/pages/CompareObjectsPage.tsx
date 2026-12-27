import { api } from '../api/client'
import DiffBar, { signed } from '../components/DiffBar'
import { NotEnough, useCompare } from '../components/CompareShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatBytes, formatCount } from '../utils/format'
import CompareSides, { CompareLegend } from '../components/CompareSides'

const SORT_OPTIONS = [
  { value: 'shallow', label: 'Shallow Size Delta' },
  { value: 'instances', label: 'Instance Count Delta' },
  { value: 'retained', label: 'Retained Size Delta' },
  { value: 'name', label: 'Class Name' },
]

/**
 * Class histogram comparison (analogous to JProfiler Objects comparison).
 *
 * Answers which classes grew in instance count or memory footprint. Classes are paired by name,
 * and classes present on only one side are marked as added or removed.
 */
export default function CompareObjectsPage() {
  const { ids, nameOf } = useCompare()
  const [sort, setSort] = useQueryState('sort', 'shallow')
  const enough = ids.length >= 2

  const { data, loading, error, elapsedMs } = useAsync(
    () => (enough ? api.compareObjects(ids[0], ids[1], { sort, limit: 500 }) : Promise.resolve(null)),
    [ids.join(','), sort],
  )

  if (!enough) {
    return (
      <div className="page">
        <PageHead title="Classes & Memory Comparison" />
        <div className="page-scroll">
          <NotEnough ids={ids} />
        </div>
      </div>
    )
  }

  const scaleOf = (row: NonNullable<typeof data>['classes'][number]) =>
    sort === 'instances' ? row.instanceDelta : sort === 'retained' ? row.retainedDelta : row.shallowDelta
  const scale = !data
    ? 0
    : sort === 'instances'
      ? data.maxAbsInstanceDelta
      : sort === 'retained'
        ? data.maxAbsRetainedDelta
        : data.maxAbsShallowDelta
  const unit = sort === 'instances' ? 'count' : 'bytes'

  return (
    <div className="page">
      <PageHead
        title="Classes & Memory Comparison"
        note={data ? `${data.total} classes differ · fetched in ${elapsedMs.toFixed(0)}ms` : undefined}
      >
        <CompareLegend />
      </PageHead>

      <div className="toolbar">
        <CompareSides a={nameOf(ids[0])} b={nameOf(ids[1])} />
        <Field label="Sort">
          <Select value={sort} onChange={setSort} options={SORT_OPTIONS} />
        </Field>
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />
        {data && (
          <>
            <div className="notice" style={{ padding: '2px 0 8px' }}>
              Total objects {formatCount(data.instancesBefore)} → {formatCount(data.instancesAfter)} (
              {signed(data.instancesAfter - data.instancesBefore, 'count')}), total Shallow Size{' '}
              {formatBytes(data.shallowBefore)} → {formatBytes(data.shallowAfter)} (
              {signed(data.shallowAfter - data.shallowBefore, 'bytes')})
            </div>
            <table className="tbl">
              <thead>
                <tr>
                  <th>Class</th>
                  <th className="num" style={{ width: 92 }}>
                    Baseline
                  </th>
                  <th className="num" style={{ width: 92 }}>
                    Current
                  </th>
                  <th className="num" style={{ width: 100 }}>
                    Shallow (Base)
                  </th>
                  <th className="num" style={{ width: 100 }}>
                    Shallow (Curr)
                  </th>
                  <th style={{ width: 260 }}>Delta</th>
                </tr>
              </thead>
              <tbody>
                {data.classes.map((c) => (
                  <tr key={c.name}>
                    <td title={c.name}>{c.name}</td>
                    <td className="num dim">{formatCount(c.instancesBefore)}</td>
                    <td className="num">{formatCount(c.instancesAfter)}</td>
                    <td className="num dim">{formatBytes(c.shallowBefore)}</td>
                    <td className="num">{formatBytes(c.shallowAfter)}</td>
                    <td>
                      <DiffBar
                        value={scaleOf(c)}
                        scale={scale}
                        unit={unit}
                        presence={c.presence}
                        width={150}
                      />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </>
        )}
      </div>
    </div>
  )
}
