import { useEffect, useMemo, useState } from 'react'
import { api } from '../api/client'
import { NotEnough, useCompare } from '../components/CompareShell'
import CompareSides, { CompareLegend } from '../components/CompareSides'
import DiffTree, { buildDiffIndex, expandBiggestChange } from '../components/DiffTree'
import { signed } from '../components/DiffBar'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatValue } from '../utils/format'
import { AGGREGATION_OPTIONS, THREAD_STATE_OPTIONS } from './CallTreePage'

/** Pruning threshold: branches below this total weight on both sides are omitted to filter noise. */
const MIN_WEIGHT_OPTIONS = [
  { value: '0', label: 'All' },
  { value: '1000000', label: '1 ms+' },
  { value: '10000000', label: '10 ms+' },
  { value: '100000000', label: '100 ms+' },
]

/**
 * Call Tree comparison (analogous to JProfiler CallTree and AllocationTree comparisons).
 *
 * Matches children under the same parent by display name while retaining branches that exist
 * only on one side (marking them as added or removed). Auto-expands along the child with the
 * largest delta on load.
 */
export default function CompareTreePage({ kind }: { kind: 'cpu' | 'alloc' }) {
  const { ids, nameOf } = useCompare()
  const [threadState, setThreadState] = useQueryState('threadState', kind === 'cpu' ? 'runnable' : 'all')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [minWeight, setMinWeight] = useQueryState('minWeight', kind === 'cpu' ? '1000000' : '0')
  const [expanded, setExpanded] = useState<Set<number>>(new Set())
  const enough = ids.length >= 2

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      enough
        ? api.compareTree(ids[0], ids[1], {
            kind,
            threadState,
            aggregation,
            minWeight: Number(minWeight) || 0,
          })
        : Promise.resolve(null),
    [ids.join(','), kind, threadState, aggregation, minWeight],
  )

  const index = useMemo(() => (data ? buildDiffIndex(data.nodes) : null), [data])

  // Re-expand when filters change because node indices are rebuilt for the new diff tree
  useEffect(() => {
    if (index) setExpanded(expandBiggestChange(index))
  }, [index])

  const title = kind === 'cpu' ? 'Call Tree Comparison' : 'Allocation Call Tree Comparison'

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
        note={data ? `${data.nodes.length} nodes · fetched in ${elapsedMs.toFixed(0)}ms` : undefined}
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
        <Field label="Min Weight">
          <Select value={minWeight} onChange={setMinWeight} options={MIN_WEIGHT_OPTIONS} />
        </Field>
      </div>

      {data && (
        <div className="notice" style={{ padding: '2px 12px 6px' }}>
          Total {formatValue(data.totalBefore, unit)} → {formatValue(data.totalAfter, unit)} (
          {signed(data.totalAfter - data.totalBefore, unit)})
          {data.truncated && '. Truncated to the largest changes'}
        </div>
      )}

      <div style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
        <StateView loading={loading} error={error} />
        {index && data && data.nodes.length === 0 && (
          <div className="notice">No branches meet the current threshold; lower "Min Weight" to view smaller changes</div>
        )}
        {index && data && data.nodes.length > 0 && (
          <DiffTree index={index} unit={unit} expanded={expanded} onExpandedChange={setExpanded} />
        )}
      </div>
    </div>
  )
}
