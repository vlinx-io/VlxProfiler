import { useLayoutEffect, useRef, useState, type ReactNode } from 'react'

const ROW_H = 24
const OVERSCAN = 10

export interface Column<T> {
  key: string
  title: string
  width?: number
  align?: 'left' | 'right'
  render: (row: T, i: number) => ReactNode
  /** Enables click-to-sort on the column header when true. */
  sortable?: boolean
  /** Returns a 0..1 ratio to render a proportional background bar in the cell. */
  bar?: (row: T) => number
}

interface Props<T> {
  rows: T[]
  columns: Column<T>[]
  rowKey: (row: T, i: number) => string | number
  sortKey?: string
  sortDesc?: boolean
  onSort?: (key: string) => void
  selectedKey?: string | number
  onSelect?: (row: T) => void
  onActivate?: (row: T) => void
  footer?: ReactNode
}

/**
 * Fixed-row-height virtualized table. Class histograms and monitor event lists can hold
 * thousands of rows, so only rows within the scroll viewport (plus overscan) are rendered.
 */
export default function VirtualTable<T>({
  rows,
  columns,
  rowKey,
  sortKey,
  sortDesc,
  onSort,
  selectedKey,
  onSelect,
  onActivate,
  footer,
}: Props<T>) {
  const bodyRef = useRef<HTMLDivElement>(null)
  const [scrollTop, setScrollTop] = useState(0)
  const [viewH, setViewH] = useState(600)

  useLayoutEffect(() => {
    const el = bodyRef.current
    if (!el) return
    const ro = new ResizeObserver(() => setViewH(el.clientHeight))
    ro.observe(el)
    setViewH(el.clientHeight)
    return () => ro.disconnect()
  }, [])

  const first = Math.max(0, Math.floor(scrollTop / ROW_H) - OVERSCAN)
  const last = Math.min(rows.length, Math.ceil((scrollTop + viewH) / ROW_H) + OVERSCAN)

  const cellStyle = (c: Column<T>) =>
    c.width ? { width: c.width, flex: 'none' as const } : { flex: 1, minWidth: 0 }

  const items = []
  for (let i = first; i < last; i++) {
    const row = rows[i]
    const key = rowKey(row, i)
    items.push(
      <div
        key={key}
        className={`tree-row${key === selectedKey ? ' selected' : ''}`}
        style={{ top: i * ROW_H }}
        onMouseDown={() => onSelect?.(row)}
        onDoubleClick={() => onActivate?.(row)}
      >
        {columns.map((c) => {
          const pct = c.bar?.(row)
          return (
            <div
              key={c.key}
              className={`col${c.align === 'right' ? ' num' : ''}${pct !== undefined ? ' barcell' : ''}`}
              style={cellStyle(c)}
            >
              {pct !== undefined && <span className="barfill" style={{ width: `${Math.min(100, pct * 100)}%` }} />}
              <span className={pct !== undefined ? 'barlabel' : undefined}>{c.render(row, i)}</span>
            </div>
          )
        })}
      </div>,
    )
  }

  return (
    <div className="treewrap">
      <div className="tree-head">
        {columns.map((c) => (
          <div
            key={c.key}
            className={`col${c.align === 'right' ? ' num' : ''}${c.sortable ? ' sortable' : ''}`}
            style={{ ...cellStyle(c), cursor: c.sortable ? 'pointer' : 'default' }}
            onClick={() => c.sortable && onSort?.(c.key)}
          >
            {c.title}
            {sortKey === c.key && <span className="faint">{sortDesc ? ' ↓' : ' ↑'}</span>}
          </div>
        ))}
      </div>
      <div className="tree-body" ref={bodyRef} onScroll={(e) => setScrollTop((e.target as HTMLDivElement).scrollTop)}>
        <div style={{ height: rows.length * ROW_H, position: 'relative' }}>{items}</div>
      </div>
      {footer && <div className="legend">{footer}</div>}
    </div>
  )
}
