import { useMemo } from 'react'
import type { Deadlock, LockGraph as LockGraphData, LockGraphEdge } from '../api/types'
import { formatNanos } from '../utils/format'

const THREAD_R = 26
const MONITOR_W = 84
const MONITOR_H = 24
const PAD = 96

/** Distinct colors for the three edge types; Held is amber to highlight blocking owners first. */
const EDGE_STYLE: Record<EdgeKind, { color: string; label: string; dashed?: boolean }> = {
  blocked: { color: 'var(--danger)', label: 'Blocked' },
  waited: { color: 'var(--accent)', label: 'Waiting', dashed: true },
  held: { color: 'var(--warn)', label: 'Held' },
}

type EdgeKind = 'blocked' | 'waited' | 'held'

interface Node {
  key: string
  kind: 'thread' | 'monitor'
  label: string
  title: string
  x: number
  y: number
}

interface Link {
  kind: EdgeKind
  from: string
  to: string
  title: string
  /** Normalized 0..1 weight controlling stroke thickness based on blocking duration */
  weight: number
}

/**
 * Thread-to-monitor lock contention graph: threads as circles on the left, monitors as
 * rectangles on the right, connected by three edge kinds:
 *
 * - **Blocked** (solid red, thread -> monitor): waiting to enter a synchronized block held by another thread.
 * - **Waiting** (dashed blue, thread -> monitor): released the monitor via Object.wait().
 * - **Held** (solid amber, monitor -> thread): owned by this thread while blocking other threads.
 *
 * Uses a two-column bipartite layout that works for both general lock history graphs and
 * deadlock cycles (where following arrows left-to-right and back forms a closed loop).
 */
export default function LockGraph({ graph, deadlock }: { graph?: LockGraphData; deadlock?: Deadlock }) {
  const model = useMemo(
    () => (graph ? fromGraph(graph) : deadlock ? fromDeadlock(deadlock) : null),
    [graph, deadlock],
  )
  if (!model || model.nodes.length === 0) {
    return null
  }
  const { nodes, links, width, height } = model
  const byKey = new Map(nodes.map((n) => [n.key, n]))

  return (
    <svg width={width} height={height} viewBox={`0 0 ${width} ${height}`} role="img" aria-label="Lock Graph">
      <defs>
        {(Object.keys(EDGE_STYLE) as EdgeKind[]).map((kind) => (
          <marker
            key={kind}
            id={`lg-arrow-${kind}`}
            viewBox="0 0 10 10"
            refX="9"
            refY="5"
            markerWidth="7"
            markerHeight="7"
            orient="auto"
          >
            <path d="M 0 0 L 10 5 L 0 10 z" fill={EDGE_STYLE[kind].color} />
          </marker>
        ))}
      </defs>

      {links.map((link, i) => {
        const from = byKey.get(link.from)
        const to = byKey.get(link.to)
        if (!from || !to) return null
        const style = EDGE_STYLE[link.kind]
        const a = shrink(from, to, radiusOf(from))
        const b = shrink(to, from, radiusOf(to) + 6)
        return (
          <line
            key={i}
            x1={a.x}
            y1={a.y}
            x2={b.x}
            y2={b.y}
            stroke={style.color}
            strokeWidth={1 + link.weight * 3}
            strokeDasharray={style.dashed ? '5 3' : undefined}
            markerEnd={`url(#lg-arrow-${link.kind})`}
            opacity={0.85}
          >
            <title>{link.title}</title>
          </line>
        )
      })}

      {nodes.map((n) =>
        n.kind === 'monitor' ? (
          <g key={n.key}>
            <rect
              x={n.x - MONITOR_W / 2}
              y={n.y - MONITOR_H / 2}
              width={MONITOR_W}
              height={MONITOR_H}
              rx={4}
              fill="var(--bg-raise)"
              stroke="var(--warn)"
            />
            <text x={n.x} y={n.y + 4} textAnchor="middle" fontSize={11} fill="var(--fg-dim)">
              {n.label}
            </text>
            <title>{n.title}</title>
          </g>
        ) : (
          <g key={n.key}>
            <circle cx={n.x} cy={n.y} r={THREAD_R} fill="var(--accent-dim)" stroke="var(--danger)" strokeWidth={2} />
            <text x={n.x} y={n.y + 4} textAnchor="middle" fontSize={11} fill="#fff">
              {n.label}
            </text>
            <text x={n.x} y={n.y + THREAD_R + 14} textAnchor="middle" fontSize={11} fill="var(--fg)">
              {shorten(n.title, 18)}
            </text>
            <title>{n.title}</title>
          </g>
        ),
      )}
    </svg>
  )
}

/** Legend explaining edge types and stroke thickness. */
export function LockGraphLegend() {
  return (
    <div className="cmp-legend">
      {(Object.keys(EDGE_STYLE) as EdgeKind[]).map((kind) => (
        <span key={kind}>
          <svg width={22} height={8} style={{ verticalAlign: 'middle', marginRight: 4 }}>
            <line
              x1={0}
              y1={4}
              x2={22}
              y2={4}
              stroke={EDGE_STYLE[kind].color}
              strokeWidth={2}
              strokeDasharray={EDGE_STYLE[kind].dashed ? '4 3' : undefined}
            />
          </svg>
          {EDGE_STYLE[kind].label}
        </span>
      ))}
      <span className="faint">Thicker edges indicate longer blocking duration</span>
    </div>
  )
}

// ---------------- Data adapters ----------------

function fromGraph(graph: LockGraphData) {
  const threads = graph.threads.map((t) => ({
    key: `t${t.threadId}`,
    label: String(t.threadId),
    title: t.name || `#${t.threadId}`,
  }))
  const monitors = graph.monitors.map((m) => ({
    key: `m${m.key}`,
    label: shortMonitor(m.label),
    title: `${m.label}\n${m.count} contentions, total ${formatNanos(m.totalDurationNanos)}`,
  }))
  const maxWeight = Math.max(1, ...graph.edges.map((e) => e.totalDurationNanos))
  const links: Link[] = graph.edges.map((e) => ({
    kind: e.kind,
    // Held edges point from monitor to owning thread; blocked/waited edges point thread -> monitor
    from: e.kind === 'held' ? `m${e.monitor}` : `t${e.threadId}`,
    to: e.kind === 'held' ? `t${e.threadId}` : `m${e.monitor}`,
    title: edgeTitle(e),
    weight: e.totalDurationNanos / maxWeight,
  }))
  return layout(threads, monitors, links)
}

function fromDeadlock(deadlock: Deadlock) {
  const threads = deadlock.links.map((l) => ({
    key: `t${l.threadId}`,
    label: String(l.threadId),
    title: l.threadName || `#${l.threadId}`,
  }))
  const monitorKeys = new Map<string, string>()
  for (const l of deadlock.links) {
    monitorKeys.set(l.monitor, `m${l.monitor}`)
  }
  const monitors = [...monitorKeys.entries()].map(([label, key]) => ({
    key,
    label: shortMonitor(label),
    title: label,
  }))
  const links: Link[] = []
  for (const l of deadlock.links) {
    links.push({
      kind: 'blocked',
      from: `t${l.threadId}`,
      to: `m${l.monitor}`,
      title: `${l.threadName} blocked on ${l.monitor} for ${formatNanos(l.durationNanos)}`,
      weight: 1,
    })
    links.push({
      kind: 'held',
      from: `m${l.monitor}`,
      to: `t${l.waitsForThreadId}`,
      title: `${l.monitor} held by ${l.waitsForThreadName}`,
      weight: 1,
    })
  }
  return layout(threads, monitors, links)
}

/** Two-column layout: threads on the left, monitors on the right, vertically centered. */
function layout(
  threads: { key: string; label: string; title: string }[],
  monitors: { key: string; label: string; title: string }[],
  links: Link[],
) {
  const rows = Math.max(threads.length, monitors.length, 1)
  const rowGap = 76
  const height = PAD + rows * rowGap
  const width = 460
  const leftX = 90
  const rightX = width - 110

  const place = (
    items: { key: string; label: string; title: string }[],
    x: number,
    kind: 'thread' | 'monitor',
  ): Node[] =>
    items.map((item, i) => ({
      ...item,
      kind,
      x,
      // Vertically center the shorter column when thread and monitor counts differ
      y: PAD / 2 + ((rows - items.length) / 2 + i + 0.5) * rowGap,
    }))

  return {
    nodes: [...place(threads, leftX, 'thread'), ...place(monitors, rightX, 'monitor')],
    links,
    width,
    height,
  }
}

function edgeTitle(e: LockGraphEdge): string {
  const who = e.threadName || `#${e.threadId}`
  const times = `${e.count}x, total ${formatNanos(e.totalDurationNanos)}, max ${formatNanos(e.maxDurationNanos)}`
  if (e.kind === 'held') return `${e.monitorLabel} held by ${who} while blocking others: ${times}`
  if (e.kind === 'waited') return `${who} waiting on ${e.monitorLabel}: ${times}`
  return `${who} blocked on ${e.monitorLabel}: ${times}`
}

function radiusOf(node: Node): number {
  return node.kind === 'thread' ? THREAD_R + 4 : MONITOR_W / 2 + 4
}

/** Shorten each end of a line segment so arrowheads stop cleanly outside node boundaries. */
function shrink(from: { x: number; y: number }, to: { x: number; y: number }, by: number) {
  const dx = to.x - from.x
  const dy = to.y - from.y
  const len = Math.hypot(dx, dy) || 1
  return { x: from.x + (dx / len) * by, y: from.y + (dy / len) * by }
}

/** Abbreviate a monitor name to its simple class name plus the last 4 digits of its identity. */
function shortMonitor(name: string): string {
  const hash = name.indexOf('#')
  const cls = hash < 0 ? name : name.slice(0, hash)
  const simple = cls.slice(cls.lastIndexOf('.') + 1)
  if (hash < 0) return shorten(simple, 12)
  const id = name.slice(hash + 1)
  return `${shorten(simple, 8)}#${id.slice(-4)}`
}

function shorten(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, max - 1)}…`
}
