import { api } from '../api/client'
import { NotEnough, useCompare } from '../components/CompareShell'
import CompareSides, { CompareLegend } from '../components/CompareSides'
import DiffBar, { signed } from '../components/DiffBar'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatValue, shortenMethod } from '../utils/format'
import { AGGREGATION_OPTIONS, THREAD_STATE_OPTIONS } from './CallTreePage'

/**
 * Hot Spots comparison (analogous to JProfiler HotSpots and AllocationHotSpots comparisons).
 *
 * Answers which methods regressed. Methods are paired by name, and methods present on only
 * one side are still listed. Because each side's list is truncated at an analysis limit,
 * "only on one side" can mean either absent or ranked outside the cutoff; the server analyzes
 * a larger window than displayed and flags truncation when hit.
 */
export default function CompareHotspotsPage({ kind }: { kind: 'cpu' | 'alloc' }) {
  const { ids, nameOf } = useCompare()
  const [threadState, setThreadState] = useQueryState('threadState', kind === 'cpu' ? 'runnable' : 'all')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const enough = ids.length >= 2

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      enough
        ? api.compareHotspots(ids[0], ids[1], { kind, threadState, aggregation, limit: 300 })
        : Promise.resolve(null),
    [ids.join(','), kind, threadState, aggregation],
  )

  const title = kind === 'cpu' ? 'Hot Spots Comparison' : 'Allocation Hot Spots Comparison'

  if (!enough) {
    return (
      <div className="page">
        <PageHead title={title} />
        <div className="page-scroll">
          <NotEnough ids={ids} />
        </div>
      </div>
    )
  }

  const unit = data?.unit === 'bytes' ? 'bytes' : 'nanos'

  return (
    <div className="page">
      <PageHead
        title={title}
        note={data ? `${data.total} methods differ · fetched in ${elapsedMs.toFixed(0)}ms` : undefined}
      >
        <CompareLegend />
      </PageHead>

      <div className="toolbar">
        <CompareSides a={nameOf(ids[0])} b={nameOf(ids[1])} />
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Aggregation">
          <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
        </Field>
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />
        {data && (
          <>
            <div className="notice" style={{ padding: '2px 0 8px' }}>
              Total {formatValue(data.totalBefore, unit)} → {formatValue(data.totalAfter, unit)} (
              {signed(data.totalAfter - data.totalBefore, unit)})
              {(data.truncatedBefore || data.truncatedAfter) && (
                <>
                  . The comparison hit the {data.analysisLimit}-entry limit; some methods marked as
                  added or removed may have simply ranked outside the cutoff
                </>
              )}
            </div>
            <div className="table-scroll" tabIndex={0} role="region" aria-label="Method comparison table">
            <table className="tbl">
              <thead>
                <tr>
                  <th>Method</th>
                  <th className="num" style={{ width: 100 }}>
                    Baseline
                  </th>
                  <th className="num" style={{ width: 100 }}>
                    Current
                  </th>
                  <th style={{ width: 260 }}>{kind === 'cpu' ? 'Self Time Delta' : 'Self Allocation Delta'}</th>
                  <th className="num" style={{ width: 100 }}>
                    Total Delta
                  </th>
                </tr>
              </thead>
              <tbody>
                {data.hotspots.map((h) => (
                  <tr key={h.name}>
                    <td title={h.name}>
                      {shortenMethod(h.name)}
                      {h.cls && <span className="mcls">{h.cls}</span>}
                    </td>
                    <td className="num dim">{formatValue(h.selfBefore, unit)}</td>
                    <td className="num">{formatValue(h.selfAfter, unit)}</td>
                    <td>
                      <DiffBar
                        value={h.selfDelta}
                        scale={data.maxAbsSelfDelta}
                        unit={unit}
                        presence={h.presence}
                        width={150}
                      />
                    </td>
                    <td className="num dim">{signed(h.totalDelta, unit)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            </div>
          </>
        )}
      </div>
    </div>
  )
}
