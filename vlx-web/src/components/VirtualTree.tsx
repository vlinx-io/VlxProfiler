import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { Unit } from '../utils/format'
import { formatCount, formatPercent, formatValue, shortenMethod } from '../utils/format'
import type { TreeIndex } from '../utils/tree'
import { flattenVisible, hasChildren } from '../utils/tree'

const ROW_H = 24
const OVERSCAN = 8

export interface VirtualTreeProps {
  index: TreeIndex
  unit: Unit
  expanded: Set<number>
  onExpandedChange: (next: Set<number>) => void
  selected: number
  onSelect: (id: number) => void
  /** Metric used to size the share bar. */
  measure?: 'total' | 'self'
  /** Reports flatten duration in milliseconds for performance diagnostics. */
  onFlattenMs?: (ms: number) => void
}

/**
 * Virtualized call tree table.
 *
 * Works in three stages:
 * 1. Build a CSR child index from the backend's flat node arrays (see utils/tree.ts);
 * 2. Depth-first flatten according to the current expanded set into a 1D visible-row array;
 * 3. Render only the rows inside the scroll viewport over a spacer div.
 *
 * Flattening is memoized on `index` and `expanded` so scrolling updates only `scrollTop`
 * without re-traversing tens of thousands of nodes on every frame.
 */
export default function VirtualTree({
  index,
  unit,
  expanded,
  onExpandedChange,
  selected,
  onSelect,
  measure = 'total',
  onFlattenMs,
}: VirtualTreeProps) {
  const bodyRef = useRef<HTMLDivElement>(null)
  const [scrollTop, setScrollTop] = useState(0)
  const [viewH, setViewH] = useState(600)

  const rows = useMemo(() => {
    const t0 = performance.now()
    const r = flattenVisible(index, expanded)
    const ms = performance.now() - t0
    onFlattenMs?.(ms)
    if (r.count > 20_000) {
      console.debug(`[tree] Flattened ${r.count} rows in ${ms.toFixed(2)}ms`)
    }
    return r
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [index, expanded])

  // Track container height with ResizeObserver so enlarging the window fills the space immediately.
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
  const total = index.totalWeight || 1

  const toggle = (id: number) => {
    const next = new Set(expanded)
    if (next.has(id)) next.delete(id)
    else next.add(id)
    onExpandedChange(next)
  }

  // Keep keyboard-selected rows scrolled into view.
  const scrollToRow = (rowIdx: number) => {
    const el = bodyRef.current
    if (!el) return
    const top = rowIdx * ROW_H
    if (top < el.scrollTop) el.scrollTop = top
    else if (top + ROW_H > el.scrollTop + el.clientHeight) el.scrollTop = top + ROW_H - el.clientHeight
  }

  const rowIndexOf = (id: number) => {
    for (let i = 0; i < rows.count; i++) if (rows.ids[i] === id) return i
    return -1
  }

  const onKeyDown = (e: React.KeyboardEvent) => {
    const cur = rowIndexOf(selected)
    if (e.key === 'ArrowDown') {
      e.preventDefault()
      const n = Math.min(rows.count - 1, cur + 1)
      onSelect(rows.ids[n])
      scrollToRow(n)
    } else if (e.key === 'ArrowUp') {
      e.preventDefault()
      const n = Math.max(0, cur - 1)
      onSelect(rows.ids[n])
      scrollToRow(n)
    } else if (e.key === 'ArrowRight') {
      e.preventDefault()
      if (!expanded.has(selected) && hasChildren(index, selected)) toggle(selected)
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault()
      if (expanded.has(selected)) toggle(selected)
      else {
        const p = selected >= 0 && selected < index.count ? index.parent[selected] : -1
        if (p >= 0) {
          onSelect(p)
          scrollToRow(rowIndexOf(p))
        }
      }
    }
  }

  useEffect(() => {
    // Reset scroll position when switching datasets so the viewport does not remain at an unrelated offset.
    if (bodyRef.current) bodyRef.current.scrollTop = 0
    setScrollTop(0)
  }, [index])

  const items = []
  for (let i = first; i < last; i++) {
    const id = rows.ids[i]
    if (id < 0 || id >= index.count) continue
    // Read fields only for the rows currently in the viewport; the tree stays in columnar arrays.
    const name = index.names[index.nameId[id]]
    const cls = index.clss[index.clsId[id]]
    const sig = index.sigs[index.sigId[id]]
    const nTotal = index.total[id]
    const nSelf = index.self[id]
    const nCount = index.calls[id]
    const depth = rows.depths[i]
    const hasChild = hasChildren(index, id)
    const open = expanded.has(id)
    const w = measure === 'self' ? nSelf : nTotal
    items.push(
      <div
        key={id}
        className={`tree-row${id === selected ? ' selected' : ''}`}
        style={{ top: i * ROW_H }}
        onMouseDown={() => onSelect(id)}
        onDoubleClick={() => hasChild && toggle(id)}
      >
        <div className="col name" style={{ paddingLeft: 8 + depth * 13 }}>
          <span
            className="twisty"
            onMouseDown={(e) => {
              e.stopPropagation()
              if (hasChild) toggle(id)
            }}
          >
            {hasChild ? (open ? '▼' : '▶') : ''}
          </span>
          <span className="mname" title={`${name}${sig ? ' ' + sig : ''}`}>
            {shortenMethod(name)}
          </span>
          {cls && <span className="mcls">{cls.slice(0, cls.lastIndexOf('.') + 1)}</span>}
        </div>
        <div className="col pct barcell">
          <span className="barfill" style={{ width: `${Math.min(100, (w / total) * 100)}%` }} />
          <span className="barlabel">{formatPercent(w, total)}</span>
        </div>
        <div className="col num">{formatValue(nTotal, unit)}</div>
        <div className="col num">{nSelf ? formatValue(nSelf, unit) : '—'}</div>
        <div className="col num dim">{formatCount(nCount)}</div>
      </div>,
    )
  }

  return (
    <div className="treewrap">
      <div className="tree-head">
        <div className="col name" style={{ paddingLeft: 8 }}>
          Method
        </div>
        <div className="col pct">Share</div>
        <div className="col num">Total Time</div>
        <div className="col num">Self</div>
        <div className="col num">Calls</div>
      </div>
      <div
        className="tree-body"
        ref={bodyRef}
        tabIndex={0}
        onKeyDown={onKeyDown}
        onScroll={(e) => setScrollTop((e.target as HTMLDivElement).scrollTop)}
      >
        <div style={{ height: rows.count * ROW_H, position: 'relative' }}>{items}</div>
      </div>
      <div className="legend">
        <span>
          Showing {formatCount(rows.count)} rows / {formatCount(index.count)} nodes
        </span>
        <span className="faint">
          Double-click a row or click the triangle to toggle; use arrow keys to navigate and expand/collapse
        </span>
      </div>
    </div>
  )
}

export { ROW_H }
