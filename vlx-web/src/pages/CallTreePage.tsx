import { useEffect, useRef, useState } from 'react'
import { api } from '../api/client'
import SamplingQualityBar from '../components/SamplingQualityBar'
import ViewFilterBar from '../components/ViewFilterBar'
import VirtualTree from '../components/VirtualTree'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useMethodFilters } from '../components/methodFilters'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatValue } from '../utils/format'
import { childCount, expandHotPath, node } from '../utils/tree'
import { buildTreeIndexAsync } from '../workers'

export const THREAD_STATE_OPTIONS = [
  { value: 'runnable', label: 'Runnable' },
  { value: 'waiting', label: 'Waiting' },
  { value: 'blocked', label: 'Blocked' },
  { value: 'netio', label: 'Net I/O' },
  { value: 'fileio', label: 'File I/O' },
  { value: 'all', label: 'All States' },
]

export const AGGREGATION_OPTIONS = [
  { value: 'method', label: 'Method' },
  { value: 'class', label: 'Class' },
  { value: 'package', label: 'Package' },
]

const MEASURE_OPTIONS = [
  { value: 'total', label: 'Total' },
  { value: 'self', label: 'Self' },
]

/** CPU Call Tree and Allocation Call Tree share the same data shape with different weight units. */
export default function CallTreePage({ kind }: { kind: 'cpu' | 'alloc' }) {
  const s = useSession()
  const unit = kind === 'cpu' ? 'nanos' : 'bytes'
  const [threadState, setThreadState] = useQueryState('threadState', 'runnable')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [measure, setMeasure] = useQueryState('measure', 'total')
  const [view] = useQueryState('view', '')
  const [viewMode] = useQueryState('viewMode', 'contains')
  const [filters] = useMethodFilters(s.id)
  const q = { threadState, aggregation, measure, filters, view, viewMode }

  // Store fetch and index build timings in refs since they are display-only and should not trigger extra renders
  const fetchMs = useRef(0)
  const buildMs = useRef(0)
  const offMainThread = useRef(false)

  // Hand raw bytes directly to the Worker for decoding, parsing, and indexing off the main thread
  // so clicks and scrolling stay responsive.
  //
  // Pass a fetcher rather than pre-fetched bytes so binary decode failures can fall back to JSON
  // cleanly (transferred ArrayBuffers cannot be reused on the main thread).
  const { data: index, loading, error } = useAsync(
    async () => {
      const r = await buildTreeIndexAsync(() =>
        kind === 'cpu' ? api.cpuTreeRaw(s.id, q) : api.allocTreeRaw(s.id, q),
      )
      fetchMs.current = r.fetchMs
      buildMs.current = r.ms
      offMainThread.current = r.offMainThread
      return r.index
    },
    [s.id, kind, threadState, aggregation, measure, filters, view, viewMode],
  )

  const [expanded, setExpanded] = useState<Set<number>>(new Set())
  const [selected, setSelected] = useState(0)

  // Auto-expand the hottest path when new data arrives so the tree is immediately readable
  useEffect(() => {
    if (index) setExpanded(expandHotPath(index, new Set(), 12))
  }, [index])

  const picked = index ? node(index, selected) : null

  return (
    <div className="page">
      <PageHead
        title={kind === 'cpu' ? 'CPU Call Tree' : 'Allocation Call Tree'}
        note={
          index
            ? `${formatCount(index.count)} nodes, total ${formatValue(index.totalWeight, unit)} · `
              + `fetch ${fetchMs.current.toFixed(0)}ms, index ${buildMs.current.toFixed(1)}ms `
              + `(${offMainThread.current ? 'worker' : 'main thread'})`
            : undefined
        }
      />
      {kind === 'cpu' && <SamplingQualityBar sessionId={s.id} />}
      <div className="toolbar">
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Aggregation">
          <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
        </Field>
        <Field label="Measure">
          <Select value={measure} onChange={setMeasure} options={MEASURE_OPTIONS} />
        </Field>
        <ViewFilterBar sessionId={s.id} filters={filters} />
        <button className="btn" disabled={!index} onClick={() => index && setExpanded(expandHotPath(index, expanded, 30))}>
          Expand Hot Path
        </button>
        <button className="btn" onClick={() => setExpanded(new Set())}>
          Collapse All
        </button>
      </div>

      <StateView loading={loading} error={error} />
      {index && (
        <div className="split">
          <div className="left">
            <VirtualTree
              index={index}
              unit={unit}
              expanded={expanded}
              onExpandedChange={setExpanded}
              selected={selected}
              onSelect={setSelected}
              measure={measure === 'self' ? 'self' : 'total'}
            />
          </div>
          <div className="right">
            <div className="section-title" style={{ marginTop: 0 }}>
              Selected Node
            </div>
            {picked ? (
              <dl className="kv">
                <dt>Method</dt>
                <dd>{picked.name}</dd>
                <dt>Signature</dt>
                <dd>{picked.sig || '—'}</dd>
                <dt>Total</dt>
                <dd>{formatValue(picked.total, unit)}</dd>
                <dt>Self</dt>
                <dd>{formatValue(picked.self, unit)}</dd>
                <dt>Invocations</dt>
                <dd>{formatCount(picked.count)}</dd>
                <dt>Direct Children</dt>
                <dd>{childCount(index, selected)}</dd>
              </dl>
            ) : (
              <div className="faint">Select a row to view details</div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}
