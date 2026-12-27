import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { ThreadTimeline } from '../api/types'
import { THREAD_STATE_COLORS, THREAD_STATE_NAMES } from '../api/types'
import { formatNanos } from '../utils/format'

const ROW_H = 22
const GUTTER = 190 // Left gutter width reserved for thread names

interface Props {
  timeline: ThreadTimeline
  onPickThread?: (threadId: number) => void
}

/**
 * Thread state timeline: one row per thread with color-coded state segments.
 *
 * State transitions can number in the tens of thousands, so the chart is rendered
 * on a Canvas and draws only the segments within the current viewport.
 */
export default function ThreadTimelineChart({ timeline, onPickThread }: Props) {
  const wrapRef = useRef<HTMLDivElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const [size, setSize] = useState({ w: 900, h: 420 })
  const [view, setView] = useState({ start: 0, end: timeline.durationNanos })
  const [scrollRow, setScrollRow] = useState(0)
  const [hover, setHover] = useState<{ x: number; y: number; text: string } | null>(null)

  useEffect(() => setView({ start: 0, end: timeline.durationNanos }), [timeline])

  useLayoutEffect(() => {
    const el = wrapRef.current
    if (!el) return
    const measure = () => setSize({ w: el.clientWidth, h: el.clientHeight })
    const ro = new ResizeObserver(measure)
    ro.observe(el)
    measure()
    return () => ro.disconnect()
  }, [])

  const draw = useCallback(() => {
    const canvas = canvasRef.current
    if (!canvas) return
    const ctx = canvas.getContext('2d')
    if (!ctx) return
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    const { w: cssW, h: cssH } = size
    canvas.width = Math.round(cssW * dpr)
    canvas.height = Math.round(cssH * dpr)
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
    ctx.fillStyle = '#0e1013'
    ctx.fillRect(0, 0, cssW, cssH)
    ctx.font = '11px system-ui, sans-serif'
    ctx.textBaseline = 'middle'

    const plotW = cssW - GUTTER - 10
    const span = view.end - view.start || 1
    const scale = plotW / span
    const rows = timeline.threads
    const firstRow = Math.floor(scrollRow)
    const dur = timeline.durationNanos

    for (let r = firstRow; r < rows.length; r++) {
      const y = (r - scrollRow) * ROW_H
      if (y >= cssH) break
      const t = rows[r]

      ctx.fillStyle = r % 2 === 0 ? '#13161a' : '#0e1013'
      ctx.fillRect(0, y, cssW, ROW_H)

      ctx.fillStyle = '#aab3bf'
      // Virtual threads are often unnamed; fall back to thread ID rather than leaving the row blank.
      const label = t.name || `#${t.threadId}`
      const name = label.length > 24 ? label.slice(0, 23) + '…' : label
      ctx.fillText(name, 8, y + ROW_H / 2)
      if (t.virtual) {
        ctx.fillStyle = '#626b78'
        ctx.fillText('virt', GUTTER - 28, y + ROW_H / 2)
      }

      const segs = t.segments
      for (let i = 0; i < segs.length; i++) {
        const [s, state] = segs[i]
        // State -1 means no samples were observed in this interval; leave it blank rather than guessing.
        if (state < 0) continue
        const e = i + 1 < segs.length ? segs[i + 1][0] : dur
        if (e < view.start || s > view.end) continue
        const x0 = GUTTER + (Math.max(s, view.start) - view.start) * scale
        const x1 = GUTTER + (Math.min(e, view.end) - view.start) * scale
        const w = x1 - x0
        if (w < 0.4) continue
        ctx.fillStyle = THREAD_STATE_COLORS[state] ?? '#555'
        ctx.fillRect(x0, y + 4, Math.max(w, 0.5), ROW_H - 9)
      }
    }

    // Gutter divider
    ctx.strokeStyle = '#272c34'
    ctx.beginPath()
    ctx.moveTo(GUTTER - 0.5, 0)
    ctx.lineTo(GUTTER - 0.5, cssH)
    ctx.stroke()
  }, [timeline, size, view, scrollRow])

  useEffect(() => {
    draw()
  }, [draw])

  useEffect(() => {
    const el = canvasRef.current
    if (!el) return
    const onWheel = (e: WheelEvent) => {
      const rect = el.getBoundingClientRect()
      if (e.shiftKey || e.ctrlKey || e.metaKey) {
        // Hold Shift/Ctrl/Meta + wheel to zoom the timeline, matching other views.
        e.preventDefault()
        const fx = (e.clientX - rect.left - GUTTER) / Math.max(1, rect.width - GUTTER - 10)
        const anchor = view.start + fx * (view.end - view.start)
        const factor = e.deltaY > 0 ? 1.25 : 1 / 1.25
        const span = Math.min(timeline.durationNanos, Math.max(timeline.durationNanos / 5000, (view.end - view.start) * factor))
        let start = anchor - fx * span
        start = Math.max(0, Math.min(timeline.durationNanos - span, start))
        setView({ start, end: start + span })
      } else {
        const maxRow = Math.max(0, timeline.threads.length - Math.floor(rect.height / ROW_H))
        const next = Math.max(0, Math.min(maxRow, scrollRow + e.deltaY / ROW_H))
        if (next !== scrollRow) e.preventDefault()
        setScrollRow(next)
      }
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [view, scrollRow, timeline])

  const onMove = (e: React.PointerEvent) => {
    const rect = canvasRef.current!.getBoundingClientRect()
    const x = e.clientX - rect.left
    const row = Math.floor((e.clientY - rect.top) / ROW_H + scrollRow)
    const t = timeline.threads[row]
    if (!t || x < GUTTER) {
      setHover(null)
      return
    }
    const plotW = rect.width - GUTTER - 10
    const time = view.start + ((x - GUTTER) / plotW) * (view.end - view.start)
    let state = -2 // -2: pointer outside any segment; -1: interval present with no sample evidence
    let segStart = 0
    let segEnd = timeline.durationNanos
    for (let i = 0; i < t.segments.length; i++) {
      const [s, st] = t.segments[i]
      const e2 = i + 1 < t.segments.length ? t.segments[i + 1][0] : timeline.durationNanos
      if (time >= s && time < e2) {
        state = st
        segStart = s
        segEnd = e2
        break
      }
    }
    if (state < -1) {
      setHover(null)
      return
    }
    const stateText = state < 0 ? 'No samples in this interval' : THREAD_STATE_NAMES[state]
    setHover({
      x: e.clientX,
      y: e.clientY,
      text: `${t.name || `#${t.threadId}`}  ${stateText}  ${formatNanos(segStart)} → ${formatNanos(segEnd)} (${formatNanos(segEnd - segStart)})`,
    })
  }

  return (
    <>
      <div className="legend">
        {THREAD_STATE_NAMES.map((n, i) => (
          <span key={n}>
            <i style={{ background: THREAD_STATE_COLORS[i] }} />
            {n}
          </span>
        ))}
        <span className="spacer" />
        <span className="faint">
          Scroll to browse threads, Shift + scroll to zoom timeline ({formatNanos(view.start)} – {formatNanos(view.end)})
        </span>
      </div>
      <div className="canvaswrap" ref={wrapRef}>
        <canvas
          ref={canvasRef}
          onPointerMove={onMove}
          onPointerLeave={() => setHover(null)}
          onClick={(e) => {
            const rect = canvasRef.current!.getBoundingClientRect()
            const row = Math.floor((e.clientY - rect.top) / ROW_H + scrollRow)
            const t = timeline.threads[row]
            if (t) onPickThread?.(t.threadId)
          }}
        />
        {hover && (
          <div className="tooltip" style={{ left: Math.min(hover.x + 14, window.innerWidth - 460), top: hover.y + 16 }}>
            <div className="t-row" style={{ color: 'var(--fg)' }}>
              {hover.text}
            </div>
          </div>
        )}
      </div>
    </>
  )
}
