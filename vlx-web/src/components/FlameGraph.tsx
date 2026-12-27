import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { Unit } from '../utils/format'
import { formatPercent, formatValue, shortenMethod } from '../utils/format'
import type { FlameIndex } from '../utils/flame'
import { countMatches, frameAt } from '../utils/flame'
import { ROW_H, drawFlame } from '../utils/flameDraw'

export interface FlameStats {
  drawMs: number
  drawn: number
  scanned: number
  frames: number
}

/** One breadcrumb stop on the drill-down stack: slot index plus root bounds. */
interface Root {
  slot: number
  depth: number
  start: number
  width: number
}

interface Props {
  index: FlameIndex
  unit: Unit
  search: string
  onStats?: (s: FlameStats) => void
}

/**
 * Canvas-based Flame Graph renderer.
 *
 * Uses HTML5 Canvas instead of DOM nodes because flame graphs routinely contain hundreds of
 * thousands of frames. With the per-depth index built in a Worker, each frame binary-searches
 * the first visible rectangle on every depth row, scans only within the viewport, and skips
 * sub-half-pixel frames.
 */
export default function FlameGraph({ index, unit, search, onStats }: Props) {
  const wrapRef = useRef<HTMLDivElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const badgeRef = useRef<HTMLDivElement>(null)

  const rootFrame: Root = useMemo(() => {
    if (index.count > 0) {
      return { slot: 0, depth: index.depth[0], start: index.start[0], width: index.width[0] }
    }
    return { slot: -1, depth: 0, start: 0, width: index.totalWeight }
  }, [index])

  // Drill-down stack; the top element is the active root
  const [stack, setStack] = useState<Root[]>([])
  const root = stack.length ? stack[stack.length - 1] : rootFrame

  const [view, setView] = useState({ start: root.start, end: root.start + root.width })
  const [depthOffset, setDepthOffset] = useState(0)
  const [hover, setHover] = useState<{ slot: number; x: number; y: number } | null>(null)
  const [size, setSize] = useState({ w: 800, h: 400 })
  const [dragging, setDragging] = useState(false)

  useEffect(() => {
    setStack([])
  }, [index])

  // Reset viewport bounds whenever the active root changes
  useEffect(() => {
    setView({ start: root.start, end: root.start + root.width })
    setDepthOffset(0)
  }, [root])

  useLayoutEffect(() => {
    const el = wrapRef.current
    if (!el) return
    const measure = () => setSize({ w: el.clientWidth, h: el.clientHeight })
    const ro = new ResizeObserver(measure)
    ro.observe(el)
    measure()
    return () => ro.disconnect()
  }, [])

  const searchLower = search.trim().toLowerCase()

  const draw = useCallback(() => {
    const canvas = canvasRef.current
    if (!canvas) return
    const ctx = canvas.getContext('2d')
    if (!ctx) return
    // Cap DPR at 2 to keep canvas pixel count bounded on high-DPI displays
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    const w = Math.round(size.w * dpr)
    const h = Math.round(size.h * dpr)
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w
      canvas.height = h
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)

    const r = drawFlame(ctx, index, {
      cssW: size.w,
      cssH: size.h,
      view,
      baseDepth: root.depth,
      depthOffset,
      searchLower,
      hover: hover ? hover.slot : -1,
    })

    // Update the perf badge directly in the DOM to avoid triggering another render pass
    if (badgeRef.current) {
      badgeRef.current.textContent = `Draw ${r.ms.toFixed(1)}ms · ${r.drawn} drawn / ${r.scanned} scanned · ${index.count} frames`
    }
    onStats?.({ drawMs: r.ms, drawn: r.drawn, scanned: r.scanned, frames: index.count })
  }, [index, view, depthOffset, hover, size, root, searchLower, onStats])

  useEffect(() => {
    draw()
  }, [draw])

  // ---- Interactions: wheel zoom, drag pan, click drill-down

  const toWeight = (clientX: number) => {
    const rect = canvasRef.current!.getBoundingClientRect()
    return view.start + ((clientX - rect.left) / rect.width) * (view.end - view.start)
  }

  useEffect(() => {
    const el = canvasRef.current
    if (!el) return
    const onWheel = (e: WheelEvent) => {
      e.preventDefault()
      const rect = el.getBoundingClientRect()
      const fx = (e.clientX - rect.left) / rect.width
      const anchor = view.start + fx * (view.end - view.start)
      const factor = e.deltaY > 0 ? 1.25 : 1 / 1.25
      const rootEnd = root.start + root.width
      const minSpan = root.width / 1_000_000
      const span = Math.min(root.width, Math.max(minSpan, (view.end - view.start) * factor))
      let start = anchor - fx * span
      start = Math.max(root.start, Math.min(rootEnd - span, start))
      setView({ start, end: start + span })
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [view, root])

  const drag = useRef<{ x: number; y: number; moved: number } | null>(null)
  const pending = useRef<number | null>(null)

  const onPointerDown = (e: React.PointerEvent) => {
    ;(e.target as HTMLElement).setPointerCapture(e.pointerId)
    drag.current = { x: e.clientX, y: e.clientY, moved: 0 }
    setDragging(true)
  }

  const onPointerMove = (e: React.PointerEvent) => {
    if (drag.current) {
      const d = drag.current
      const dx = e.clientX - d.x
      const dy = e.clientY - d.y
      d.moved += Math.abs(dx) + Math.abs(dy)
      d.x = e.clientX
      d.y = e.clientY
      const rect = canvasRef.current!.getBoundingClientRect()
      const span = view.end - view.start
      const rootEnd = root.start + root.width
      let start = view.start - (dx / rect.width) * span
      start = Math.max(root.start, Math.min(rootEnd - span, start))
      setView({ start, end: start + span })
      setDepthOffset((o) => Math.max(0, Math.min(Math.max(0, index.maxDepth - root.depth), o - dy / ROW_H)))
      setHover(null)
      return
    }
    // Throttle hover hit-testing to once per animation frame
    if (pending.current !== null) return
    const { clientX, clientY } = e
    pending.current = requestAnimationFrame(() => {
      pending.current = null
      const canvas = canvasRef.current
      if (!canvas) return
      const rect = canvas.getBoundingClientRect()
      const depth = root.depth + Math.floor((clientY - rect.top) / ROW_H + depthOffset)
      const slot = depth >= 0 ? frameAt(index, depth, toWeight(clientX)) : -1
      setHover(slot >= 0 ? { slot, x: clientX, y: clientY } : null)
    })
  }

  const onPointerUp = (e: React.PointerEvent) => {
    const d = drag.current
    drag.current = null
    setDragging(false)
    if (!d || d.moved > 4) return // Ignore pointer-up after a drag gesture
    const rect = canvasRef.current!.getBoundingClientRect()
    const depth = root.depth + Math.floor((e.clientY - rect.top) / ROW_H + depthOffset)
    const slot = frameAt(index, depth, toWeight(e.clientX))
    if (slot >= 0 && index.width[slot] > 0) {
      setStack((s) => [
        ...s,
        { slot, depth: index.depth[slot], start: index.start[slot], width: index.width[slot] },
      ])
    }
  }

  const matchCount = useMemo(() => countMatches(index, searchLower), [index, searchLower])

  const crumbs = [rootFrame, ...stack]
  const nameOf = (r: Root) => (r.slot >= 0 ? index.names[index.nameId[r.slot]] : 'All')

  return (
    <>
      <div className="crumbs">
        {crumbs.map((f, i) => (
          <span key={i}>
            {i > 0 && <span className="crumb-sep"> › </span>}
            <span
              className={`crumb${i === crumbs.length - 1 ? ' current' : ''}`}
              title={nameOf(f)}
              onClick={() => i < crumbs.length - 1 && setStack(stack.slice(0, i))}
            >
              {i === 0 ? 'All' : shortenMethod(nameOf(f))}
            </span>
          </span>
        ))}
        <span className="spacer" />
        {searchLower && <span className="chip">{matchCount} matching frames</span>}
        <button className="btn ghost" onClick={() => setView({ start: root.start, end: root.start + root.width })}>
          Reset Zoom
        </button>
      </div>

      <div className="canvaswrap" ref={wrapRef}>
        <canvas
          ref={canvasRef}
          style={{ cursor: dragging ? 'grabbing' : 'pointer' }}
          onPointerDown={onPointerDown}
          onPointerMove={onPointerMove}
          onPointerUp={onPointerUp}
          onPointerLeave={() => setHover(null)}
          onContextMenu={(e) => {
            e.preventDefault()
            setStack((s) => s.slice(0, -1))
          }}
        />
        <div className="perf-badge" ref={badgeRef} />
        {hover && (
          <div
            className="tooltip"
            style={{ left: Math.min(hover.x + 14, window.innerWidth - 460), top: hover.y + 16 }}
          >
            <div className="t-name">{index.names[index.nameId[hover.slot]]}</div>
            <div className="t-row">
              {formatValue(index.width[hover.slot], unit)} ·{' '}
              {formatPercent(index.width[hover.slot], index.totalWeight)} of total ·{' '}
              {formatPercent(index.width[hover.slot], root.width)} of current root
            </div>
            <div className="t-row">
              Depth {index.depth[hover.slot]} · Left-click to zoom in, right-click to step out
            </div>
          </div>
        )}
      </div>
    </>
  )
}
