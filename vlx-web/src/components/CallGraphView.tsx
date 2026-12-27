import { useMemo } from 'react'
import type { CallGraphData } from '../api/types'
import { formatPercent, formatValue, shortenMethod } from '../utils/format'

const W = 208 // Node width
const H = 34 // Node height
const GAP_X = 26
const GAP_Y = 62
const PAD = 28

interface Props {
  data: CallGraphData
  /** Currently selected node ID, or -1 if none */
  selected: number
  onSelect: (id: number) => void
  unit: 'nanos' | 'bytes'
}

/**
 * Call Graph renderer.
 *
 * Layout is split into two steps: the backend computes layer indices via topological
 * sorting, and this component assigns coordinates so each layer is horizontally centered.
 *
 * Edges are drawn as cubic Bezier curves from the bottom of the caller to the top of the
 * callee, with stroke width scaled into five tiers by weight. Two special edge cases are
 * rendered distinctly:
 *
 * - **Back edges**: cycles from recursion route around the right side as dashed curves so
 *   they do not cut across the graph.
 * - **Self-loops**: direct recursion is drawn as a small loop on the right side of the node.
 *
 * Selecting a node dims unrelated nodes and edges to highlight direct callers and callees.
 */
export default function CallGraphView({ data, selected, onSelect, unit }: Props) {
  const layout = useMemo(() => {
    const perLayer = new Map<number, number>()
    for (const n of data.nodes) {
      perLayer.set(n.layer, Math.max(perLayer.get(n.layer) ?? 0, n.order + 1))
    }
    let widest = 1
    for (const count of perLayer.values()) widest = Math.max(widest, count)
    const contentWidth = widest * (W + GAP_X) - GAP_X

    const pos = new Map<number, { x: number; y: number }>()
    for (const n of data.nodes) {
      const count = perLayer.get(n.layer) ?? 1
      const rowWidth = count * (W + GAP_X) - GAP_X
      pos.set(n.id, {
        x: PAD + (contentWidth - rowWidth) / 2 + n.order * (W + GAP_X),
        y: PAD + n.layer * (H + GAP_Y),
      })
    }
    const layers = Math.max(1, data.layerCount)
    return {
      pos,
      width: contentWidth + PAD * 2,
      height: layers * (H + GAP_Y) - GAP_Y + PAD * 2,
    }
  }, [data])

  const maxEdge = useMemo(
    () => data.edges.reduce((m, e) => Math.max(m, e.weight), 1),
    [data.edges],
  )

  // Direct callers and callees of the selected node, used to dim unrelated nodes and edges
  const related = useMemo(() => {
    if (selected < 0) return null
    const set = new Set<number>([selected])
    for (const e of data.edges) {
      if (e.from === selected) set.add(e.to)
      if (e.to === selected) set.add(e.from)
    }
    return set
  }, [selected, data.edges])

  const nodeById = useMemo(() => new Map(data.nodes.map((n) => [n.id, n])), [data.nodes])

  if (data.nodes.length === 0) {
    return <div className="notice">No nodes match these filters. Try lowering the edge threshold or clearing the view filter.</div>
  }

  return (
    <div style={{ overflow: 'auto', flex: 1, background: 'var(--bg)' }}>
      <svg width={layout.width} height={layout.height} role="img" aria-label="Call Graph">
        <defs>
          <marker id="cg-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="var(--fg-faint)" />
          </marker>
          <marker id="cg-arrow-hot" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="var(--accent)" />
          </marker>
        </defs>

        {data.edges.map((e, i) => {
          const from = layout.pos.get(e.from)
          const to = layout.pos.get(e.to)
          if (!from || !to) return null
          const hot = related !== null && (e.from === selected || e.to === selected)
          const dim = related !== null && !hot
          const width = 1 + Math.round((e.weight / maxEdge) * 4)
          const fromNode = nodeById.get(e.from)
          const toNode = nodeById.get(e.to)
          const back = fromNode && toNode && toNode.layer <= fromNode.layer

          if (e.from === e.to) {
            // Self-loop on the right edge representing direct recursion
            const x = from.x + W
            const y = from.y + H / 2
            return (
              <path
                key={i}
                d={`M ${x} ${y - 8} C ${x + 34} ${y - 22}, ${x + 34} ${y + 22}, ${x} ${y + 8}`}
                fill="none"
                stroke={hot ? 'var(--accent)' : 'var(--fg-faint)'}
                strokeWidth={width}
                opacity={dim ? 0.15 : 0.85}
                markerEnd={hot ? 'url(#cg-arrow-hot)' : 'url(#cg-arrow)'}
              />
            )
          }

          const x1 = from.x + W / 2
          const y1 = back ? from.y + H / 2 : from.y + H
          const x2 = to.x + W / 2
          const y2 = back ? to.y + H / 2 : to.y
          const d = back
            ? `M ${x1} ${y1} C ${Math.max(x1, x2) + 90} ${y1}, ${Math.max(x1, x2) + 90} ${y2}, ${x2} ${y2}`
            : `M ${x1} ${y1} C ${x1} ${y1 + GAP_Y / 2}, ${x2} ${y2 - GAP_Y / 2}, ${x2} ${y2}`
          return (
            <path
              key={i}
              d={d}
              fill="none"
              stroke={hot ? 'var(--accent)' : 'var(--fg-faint)'}
              strokeWidth={width}
              strokeDasharray={back ? '5 4' : undefined}
              opacity={dim ? 0.12 : 0.7}
              markerEnd={hot ? 'url(#cg-arrow-hot)' : 'url(#cg-arrow)'}
            />
          )
        })}

        {data.nodes.map((n) => {
          const p = layout.pos.get(n.id)!
          const active = n.id === selected
          const dim = related !== null && !related.has(n.id)
          const share = data.totalWeight > 0 ? Math.min(1, n.total / data.totalWeight) : 0
          const selfShare = n.total > 0 ? Math.min(1, n.self / n.total) : 0
          return (
            <g
              key={n.id}
              transform={`translate(${p.x} ${p.y})`}
              onClick={() => onSelect(active ? -1 : n.id)}
              style={{ cursor: 'pointer', opacity: dim ? 0.3 : 1 }}
            >
              <title>
                {`${n.name}\nTotal ${formatValue(n.total, unit)} (${formatPercent(n.total, data.totalWeight)})\nSelf ${formatValue(n.self, unit)}\nIncoming ${formatValue(n.in, unit)}, Outgoing ${formatValue(n.out, unit)}`}
              </title>
              <rect
                width={W}
                height={H}
                rx={4}
                fill={active ? 'var(--bg-active)' : 'var(--bg-raise)'}
                stroke={active ? 'var(--accent)' : 'var(--line)'}
                strokeWidth={active ? 1.6 : 1}
              />
              {/* Bottom bar: total share of recording, with the self-time portion overlaid */}
              <rect x={1} y={H - 4} width={(W - 2) * share} height={3} fill="var(--bar)" />
              <rect x={1} y={H - 4} width={(W - 2) * share * selfShare} height={3} fill="var(--bar-self)" />
              <text x={8} y={14} fontSize={11} fill="var(--fg)" style={{ fontFamily: 'var(--mono)' }}>
                {clip(shortenMethod(n.name), 30)}
              </text>
              <text x={8} y={26} fontSize={10} fill="var(--fg-dim)">
                {formatValue(n.total, unit)} · {formatPercent(n.total, data.totalWeight)}
              </text>
            </g>
          )
        })}
      </svg>
    </div>
  )
}

function clip(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, max - 1)}…`
}
