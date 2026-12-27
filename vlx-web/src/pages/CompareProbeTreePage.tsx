import { useMemo } from 'react'
import { api } from '../api/client'
import type { CompareProbeTreeNode } from '../api/types'
import { NotEnough, useCompare } from '../components/CompareShell'
import CompareSides, { CompareLegend } from '../components/CompareSides'
import DiffBar, { signed } from '../components/DiffBar'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatValue } from '../utils/format'

/** Pruning threshold: branches lighter than this on both sides are omitted to filter out microsecond noise. */
const MIN_WEIGHT_OPTIONS = [
  { value: '0', label: 'All' },
  { value: '1000000', label: '1 ms+' },
  { value: '10000000', label: '10 ms+' },
  { value: '100000000', label: '100 ms+' },
]

/**
 * Two-level comparison of endpoints and their nested SQL/probe calls.
 *
 * Shows which endpoints regressed and whether the slowdown came from nested SQL calls.
 * Because the tree is strictly two levels deep, both levels are shown expanded directly.
 * Endpoint duration reflects the request itself rather than the sum of child SQL calls,
 * while nested call delta is shown in its own column to distinguish DB regressions from
 * serialization, rendering, or lock contention.
 */
export default function CompareProbeTreePage() {
  const { ids, nameOf } = useCompare()
  const [minWeight, setMinWeight] = useQueryState('minWeight', '1000000')
  const enough = ids.length >= 2

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      enough
        ? api.compareProbeTree(ids[0], ids[1], { minWeight: Number(minWeight) || 0 })
        : Promise.resolve(null),
    [ids.join(','), minWeight],
  )

  // The backend returns a pre-order flat array (parents before children), so render in order
  // and distinguish root vs. nested rows by parent index.
  const rows = useMemo(() => {
    const nodes = data?.nodes ?? []
    return nodes.map((node) => ({ node, depth: node.parent < 0 ? 0 : 1 }))
  }, [data])

  const scale = useMemo(() => {
    let max = 0
    for (const { node } of rows) max = Math.max(max, Math.abs(node.totalDelta))
    return max
  }, [rows])

  if (!enough) {
    return (
      <div className="page">
        <PageHead title="Endpoint & SQL Comparison" />
        <div className="page-scroll">
          <NotEnough ids={ids} />
        </div>
      </div>
    )
  }

  const noSplits = data && !data.hasSplitsBefore && !data.hasSplitsAfter

  return (
    <div className="page">
      <PageHead
        title="Endpoint & SQL Comparison"
        note={data ? `${data.nodes.length} rows · fetched in ${elapsedMs.toFixed(0)}ms` : undefined}
      >
        <CompareLegend />
      </PageHead>

      <div className="toolbar">
        <CompareSides a={nameOf(ids[0])} b={nameOf(ids[1])} />
        <Field label="Min Weight">
          <Select value={minWeight} onChange={setMinWeight} options={MIN_WEIGHT_OPTIONS} />
        </Field>
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />
        {noSplits && rows.length > 0 && (
          <div className="notice" style={{ padding: '2px 0 8px' }}>
            Neither snapshot had HTTP probe splits enabled, so all calls appear under a single
            fallback group. Capture with <code>probes=jdbc:http</code> to group by endpoint.
          </div>
        )}
        {data && rows.length === 0 && (
          <div className="notice">
            No branches meet the current threshold. Lower "Min Weight" to see smaller changes, or
            verify that the snapshots contain probe data.
          </div>
        )}
        {data && rows.length > 0 && (
          <>
            <div className="notice" style={{ padding: '2px 0 8px' }}>
              Total endpoint time {formatValue(data.totalBefore, 'nanos')} →{' '}
              {formatValue(data.totalAfter, 'nanos')} (
              {signed(data.totalAfter - data.totalBefore, 'nanos')})
              {data.truncated && '. Truncated to the largest changes'}
            </div>
            <div className="table-scroll" tabIndex={0} role="region" aria-label="Endpoint and SQL comparison table">
            <table className="tbl">
              <thead>
                <tr>
                  <th>Endpoint / Nested Call</th>
                  <th className="num" style={{ width: 110 }}>
                    Count
                  </th>
                  <th style={{ width: 260 }}>Self Duration Delta</th>
                  <th className="num" style={{ width: 110 }}>
                    Nested Delta
                  </th>
                </tr>
              </thead>
              <tbody>
                {rows.map(({ node, depth }) => (
                  <tr key={node.id}>
                    <td title={node.name} style={{ paddingLeft: 8 + depth * 20 }}>
                      {node.name}
                    </td>
                    <td className="num">
                      {node.countBefore.toLocaleString('en-US')} → {node.countAfter.toLocaleString('en-US')}
                    </td>
                    <td>
                      <DiffBar
                        value={node.totalDelta}
                        scale={scale}
                        unit="nanos"
                        presence={node.presence}
                        width={150}
                      />
                    </td>
                    <td className="num dim">{nestedText(node)}</td>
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

/** Leaf rows have no nested calls; leave the cell blank instead of displaying a misleading zero. */
function nestedText(node: CompareProbeTreeNode): string {
  if (node.nestedCountBefore === 0 && node.nestedCountAfter === 0) {
    return ''
  }
  return signed(node.nestedNanosAfter - node.nestedNanosBefore, 'nanos')
}
