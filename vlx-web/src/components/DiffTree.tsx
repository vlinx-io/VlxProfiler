import { useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { CompareTreeNode } from '../api/types'
import type { Unit } from '../utils/format'
import { formatValue, shortenMethod } from '../utils/format'
import DiffBar, { signed } from './DiffBar'

const ROW_H = 24
const OVERSCAN = 8

export interface DiffTreeIndex {
  nodes: CompareTreeNode[]
  childStart: Int32Array
  childList: Int32Array
  roots: number[]
  /** Maximum absolute totalDelta across the tree, used as full scale for diff bars */
  maxAbsDelta: number
}

/**
 * Build a CSR (Compressed Sparse Row) child index from the backend's flat node array.
 *
 * Siblings are sorted descending by absolute delta (`|totalDelta|`) rather than total time,
 * so branches that changed the most surface first instead of unchanged slow branches.
 */
export function buildDiffIndex(nodes: CompareTreeNode[]): DiffTreeIndex {
  const n = nodes.length
  const counts = new Int32Array(n)
  const roots: number[] = []
  let maxAbsDelta = 0

  for (let i = 0; i < n; i++) {
    const p = nodes[i].parent
    if (p < 0) roots.push(i)
    else counts[p]++
    const d = Math.abs(nodes[i].totalDelta)
    if (d > maxAbsDelta) maxAbsDelta = d
  }

  const childStart = new Int32Array(n + 1)
  for (let i = 0; i < n; i++) childStart[i + 1] = childStart[i] + counts[i]

  const cursor = childStart.slice(0, n)
  const childList = new Int32Array(childStart[n])
  for (let i = 0; i < n; i++) {
    const p = nodes[i].parent
    if (p >= 0) childList[cursor[p]++] = i
  }

  const byDelta = (a: number, b: number) =>
    Math.abs(nodes[b].totalDelta) - Math.abs(nodes[a].totalDelta)
  for (let i = 0; i < n; i++) {
    const s = childStart[i]
    const e = childStart[i + 1]
    if (e - s > 1) {
      const seg = Array.from(childList.subarray(s, e))
      seg.sort(byDelta)
      for (let k = 0; k < seg.length; k++) childList[s + k] = seg[k]
    }
  }
  roots.sort(byDelta)

  return { nodes, childStart, childList, roots, maxAbsDelta }
}

/** Auto-expand along the child with the largest absolute delta to focus on the biggest change. */
export function expandBiggestChange(idx: DiffTreeIndex, maxDepth = 25): Set<number> {
  const open = new Set<number>()
  for (const root of idx.roots) {
    let cur = root
    for (let d = 0; d < maxDepth; d++) {
      const s = idx.childStart[cur]
      if (idx.childStart[cur + 1] <= s) break
      open.add(cur)
      cur = idx.childList[s] // Children are sorted by |delta|, so index s is the largest change
    }
  }
  return open
}

/**
 * Virtualized diff tree table.
 *
 * Renders only rows visible within the scroll viewport, memoizing the flattened row list
 * by `(index, expanded)` so scrolling stays smooth even on unpruned trees with tens of
 * thousands of nodes.
 */
export default function DiffTree({
  index,
  unit,
  expanded,
  onExpandedChange,
}: {
  index: DiffTreeIndex
  unit: Unit
  expanded: Set<number>
  onExpandedChange: (next: Set<number>) => void
}) {
  const bodyRef = useRef<HTMLDivElement>(null)
  const [scrollTop, setScrollTop] = useState(0)
  const [viewH, setViewH] = useState(600)

  const rows = useMemo(() => {
    const n = index.nodes.length
    const ids = new Int32Array(n)
    const depths = new Int32Array(n)
    let count = 0
    const stack: number[] = []
    const stackDepth: number[] = []
    for (let i = index.roots.length - 1; i >= 0; i--) {
      stack.push(index.roots[i])
      stackDepth.push(0)
    }
    while (stack.length) {
      const id = stack.pop()!
      const d = stackDepth.pop()!
      ids[count] = id
      depths[count] = d
      count++
      if (expanded.has(id)) {
        const s = index.childStart[id]
        const e = index.childStart[id + 1]
        // Push in reverse order so popping visits children in sorted order
        for (let k = e - 1; k >= s; k--) {
          stack.push(index.childList[k])
          stackDepth.push(d + 1)
        }
      }
    }
    return { ids, depths, count }
  }, [index, expanded])

  useLayoutEffect(() => {
    const el = bodyRef.current
    if (!el) return
    const ro = new ResizeObserver(() => setViewH(el.clientHeight))
    ro.observe(el)
    setViewH(el.clientHeight)
    return () => ro.disconnect()
  }, [])

  const first = Math.max(0, Math.floor(scrollTop / ROW_H) - OVERSCAN)
  const last = Math.min(rows.count, Math.ceil((scrollTop + viewH) / ROW_H) + OVERSCAN)

  const toggle = (id: number) => {
    const next = new Set(expanded)
    if (next.has(id)) next.delete(id)
    else next.add(id)
    onExpandedChange(next)
  }

  const visible = []
  for (let i = first; i < last; i++) {
    const id = rows.ids[i]
    const node = index.nodes[id]
    const depth = rows.depths[i]
    const hasChildren = index.childStart[id + 1] > index.childStart[id]
    const open = expanded.has(id)
    visible.push(
      <div
        key={id}
        className="cmp-tree-row"
        style={{ position: 'absolute', top: i * ROW_H, left: 0, right: 0, paddingLeft: 8 }}
        onClick={() => hasChildren && toggle(id)}
        title={`${node.name}\nBefore ${formatValue(node.totalBefore, unit)}, After ${formatValue(
          node.totalAfter,
          unit,
        )}, Self Delta ${signed(node.selfDelta, unit)}`}
      >
        <span style={{ width: depth * 14, flex: 'none' }} />
        <span className="cmp-twisty">{hasChildren ? (open ? '▾' : '▸') : ''}</span>
        <span className="cmp-tree-name" style={{ flex: 1, minWidth: 0 }}>
          {shortenMethod(node.name)}
        </span>
        <span className="num dim" style={{ width: 96, textAlign: 'right', flex: 'none' }}>
          {formatValue(node.totalBefore, unit)}
        </span>
        <span className="num" style={{ width: 96, textAlign: 'right', flex: 'none' }}>
          {formatValue(node.totalAfter, unit)}
        </span>
        <span style={{ width: 270, flex: 'none', paddingLeft: 10 }}>
          <DiffBar
            value={node.totalDelta}
            scale={index.maxAbsDelta}
            unit={unit}
            presence={node.presence}
            width={150}
          />
        </span>
      </div>,
    )
  }

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%', minHeight: 0 }}>
      <div className="cmp-tree-row" style={{ color: 'var(--fg-faint)', cursor: 'default', paddingLeft: 8 }}>
        <span className="cmp-twisty" />
        <span style={{ flex: 1, minWidth: 0 }}>Call Path</span>
        <span style={{ width: 96, textAlign: 'right', flex: 'none' }}>Before</span>
        <span style={{ width: 96, textAlign: 'right', flex: 'none' }}>After</span>
        <span style={{ width: 270, flex: 'none', paddingLeft: 10 }}>Delta</span>
      </div>
      <div
        ref={bodyRef}
        style={{ flex: 1, minHeight: 0, overflow: 'auto', position: 'relative' }}
        onScroll={(e) => setScrollTop((e.target as HTMLDivElement).scrollTop)}
      >
        <div style={{ height: rows.count * ROW_H, position: 'relative' }}>{visible}</div>
      </div>
    </div>
  )
}
