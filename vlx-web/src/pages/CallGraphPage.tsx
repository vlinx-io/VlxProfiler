import { useState } from 'react'
import { api } from '../api/client'
import CallGraphView from '../components/CallGraphView'
import SamplingQualityBar from '../components/SamplingQualityBar'
import ViewFilterBar from '../components/ViewFilterBar'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useMethodFilters } from '../components/methodFilters'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatPercent, formatValue } from '../utils/format'
import { AGGREGATION_OPTIONS, THREAD_STATE_OPTIONS } from './CallTreePage'

const MIN_EDGE_OPTIONS = [
  { value: '0', label: 'Show all' },
  { value: '0.5', label: '0.5%' },
  { value: '1', label: '1%' },
  { value: '2', label: '2%' },
  { value: '5', label: '5%' },
  { value: '10', label: '10%' },
]

/**
 * Call Graph: one node per method with all incoming and outgoing edges aggregated.
 *
 * Complements the Call Tree. While a Call Tree preserves full paths, a method called from
 * ten sites is split into ten nodes; a Call Graph merges them into a single node so callers
 * and callees are visible at once, at the cost of losing path specificity (edges a->b and
 * b->c do not necessarily imply an a->b->c call chain).
 */
export default function CallGraphPage() {
  const s = useSession()
  const [threadState, setThreadState] = useQueryState('threadState', 'runnable')
  const [aggregation, setAggregation] = useQueryState('aggregation', 'method')
  const [minEdge, setMinEdge] = useQueryState('minEdge', '1')
  const [view] = useQueryState('view', '')
  const [viewMode] = useQueryState('viewMode', 'contains')
  const [filters] = useMethodFilters(s.id)
  const [selected, setSelected] = useState(-1)

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      api.cpuGraph(s.id, {
        threadState,
        aggregation,
        filters,
        view,
        viewMode,
        minEdge: Number(minEdge),
      }),
    [s.id, threadState, aggregation, filters, view, viewMode, minEdge],
  )

  const node = data && selected >= 0 ? data.nodes.find((n) => n.id === selected) : undefined

  return (
    <div className="page">
      <PageHead
        title="Call Graph"
        note={
          data
            ? `${formatCount(data.nodes.length)} methods, ${formatCount(data.edges.length)} edges · fetched in ${elapsedMs.toFixed(0)}ms`
            : undefined
        }
      />
      <SamplingQualityBar sessionId={s.id} />
      <div className="toolbar">
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Aggregation">
          <Select value={aggregation} onChange={setAggregation} options={AGGREGATION_OPTIONS} />
        </Field>
        <Field label="Hide Minor Edges">
          <Select value={minEdge} onChange={setMinEdge} options={MIN_EDGE_OPTIONS} />
        </Field>
        <ViewFilterBar sessionId={s.id} filters={filters} />
      </div>

      {data && (data.hiddenEdges > 0 || data.hiddenNodes > 0) && (
        <div className="quality">
          <div className="quality-line">
            <span className="chip">Partial Graph</span>
            <span className="quality-text">
              {formatCount(data.hiddenEdges)} edges below {data.minEdgePercent}% of total time ({formatValue(data.minEdgeWeight, 'nanos')}) are hidden, accounting for{' '}
              {formatPercent(data.hiddenEdgeWeight, data.totalWeight)}
              {data.hiddenNodes > 0 && `; ${formatCount(data.hiddenNodes)} additional methods were omitted because all their edges were filtered out and their own weight is below threshold`}.
              Set "Hide Minor Edges" to "Show all" to render the full graph.
            </span>
          </div>
        </div>
      )}

      <StateView loading={loading} error={error} />
      {data && (
        <div className="split" style={{ flex: 1, minHeight: 0 }}>
          <div className="left" style={{ display: 'flex', minHeight: 0 }}>
            <CallGraphView data={data} selected={selected} onSelect={setSelected} unit="nanos" />
          </div>
          <div className="right">
            <div className="section-title" style={{ marginTop: 0 }}>
              Selected Method
            </div>
            {node ? (
              <>
                <dl className="kv">
                  <dt>Method</dt>
                  <dd style={{ wordBreak: 'break-all' }}>{node.name}</dd>
                  <dt>Total</dt>
                  <dd>
                    {formatValue(node.total, 'nanos')} ({formatPercent(node.total, data.totalWeight)})
                  </dd>
                  <dt>Self</dt>
                  <dd>{formatValue(node.self, 'nanos')}</dd>
                  <dt>Incoming</dt>
                  <dd>{formatValue(node.in, 'nanos')}</dd>
                  <dt>Outgoing</dt>
                  <dd>{formatValue(node.out, 'nanos')}</dd>
                  <dt>Layer</dt>
                  <dd>Layer {node.layer + 1}</dd>
                </dl>
                <div className="section-title">Callers</div>
                <EdgeList data={data} nodeId={node.id} direction="in" onSelect={setSelected} />
                <div className="section-title">Callees</div>
                <EdgeList data={data} nodeId={node.id} direction="out" onSelect={setSelected} />
              </>
            ) : (
              <div className="faint">
                Click a node to inspect its callers and callees. Unrelated nodes are dimmed while a node is selected.
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}

function EdgeList({
  data,
  nodeId,
  direction,
  onSelect,
}: {
  data: import('../api/types').CallGraphData
  nodeId: number
  direction: 'in' | 'out'
  onSelect: (id: number) => void
}) {
  const edges = data.edges
    .filter((e) => (direction === 'in' ? e.to === nodeId : e.from === nodeId))
    .sort((a, b) => b.weight - a.weight)
  if (edges.length === 0) {
    return <div className="faint">None among visible edges (minor edges may be hidden)</div>
  }
  return (
    <div>
      {edges.map((e, i) => {
        const other = data.nodes.find((n) => n.id === (direction === 'in' ? e.from : e.to))
        if (!other) return null
        return (
          <div
            key={i}
            onClick={() => onSelect(other.id)}
            style={{ cursor: 'pointer', fontSize: 12, lineHeight: '20px' }}
            title={other.name}
          >
            <span className="dim">{formatPercent(e.weight, data.totalWeight)}</span>{' '}
            <span style={{ fontFamily: 'var(--mono)' }}>
              {other.id === nodeId ? '(recursive self-call)' : shorten(other.name)}
            </span>
          </div>
        )
      })}
    </div>
  )
}

function shorten(name: string): string {
  const parts = name.split('.')
  return parts.length <= 2 ? name : parts.slice(-2).join('.')
}
