import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { Bookmark, TelemetryChannel } from '../api/types'
import { formatNanos, formatValue } from '../utils/format'

const SERIES_COLORS = ['#59a5e0', '#e0a33f', '#4caf6d', '#c46be0', '#e05c5c', '#3fc2c2', '#9aa7b8']
const PAD_L = 8
const PAD_R = 8
const PAD_T = 10
const PAD_B = 22

/** Vertical time-axis marker (currently used for GC pauses). */
export interface TimeMarker {
  timeNanos: number
  durationNanos: number
  /** Full GC pauses are rendered more prominently since they stall application requests. */
  strong: boolean
  label: string
}

interface Props {
  channels: TelemetryChannel[]
  durationNanos: number
  height?: number
  markers?: TimeMarker[]
  /** Bookmark vertical lines drawn on top of series with labels, distinct from background GC markers. */
  bookmarks?: Bookmark[]
}

/**
 * Telemetry time-series chart. Each channel is normalized to its own maximum on a shared
 * canvas because units differ (bytes for heap, counts for threads, percentages for CPU);
 * exact values are read via the crosshair and legend.
 */
export default function TimeSeriesChart({
  channels,
  durationNanos,
  height = 340,
  markers,
  bookmarks,
}: Props) {
  const wrapRef = useRef<HTMLDivElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const [size, setSize] = useState({ w: 900, h: height })
  const [view, setView] = useState({ start: 0, end: durationNanos })
  const [cursor, setCursor] = useState<{ x: number; t: number } | null>(null)

  useEffect(() => setView({ start: 0, end: durationNanos }), [durationNanos])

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

    const plotW = cssW - PAD_L - PAD_R
    const plotH = cssH - PAD_T - PAD_B
    const span = view.end - view.start || 1
    const xOf = (t: number) => PAD_L + ((t - view.start) / span) * plotW

    // Background grid and time ticks
    ctx.strokeStyle = '#20242b'
    ctx.fillStyle = '#626b78'
    ctx.font = '10px ui-monospace, Menlo, monospace'
    ctx.textBaseline = 'top'
    const maxTickWidth = Math.max(...Array.from({ length: 9 }, (_, i) =>
      ctx.measureText(formatNanos(view.start + (span * i) / 8)).width,
    ))
    const ticks = Math.max(1, Math.min(8, Math.floor(plotW / (maxTickWidth * 1.5 + 12))))
    ctx.beginPath()
    for (let i = 0; i <= ticks; i++) {
      const t = view.start + (span * i) / ticks
      const x = Math.round(xOf(t)) + 0.5
      ctx.moveTo(x, PAD_T)
      ctx.lineTo(x, PAD_T + plotH)
      const label = formatNanos(t)
      const tw = ctx.measureText(label).width
      ctx.fillText(label, Math.min(Math.max(x - tw / 2, 2), cssW - tw - 2), PAD_T + plotH + 5)
    }
    for (let i = 0; i <= 4; i++) {
      const y = Math.round(PAD_T + (plotH * i) / 4) + 0.5
      ctx.moveTo(PAD_L, y)
      ctx.lineTo(PAD_L + plotW, y)
    }
    ctx.stroke()

    // Draw GC pauses behind the series so dense young-generation collections do not obscure the curves.
    if (markers && markers.length > 0) {
      for (const m of markers) {
        if (m.timeNanos < view.start || m.timeNanos > view.end) continue
        const x = Math.round(xOf(m.timeNanos)) + 0.5
        ctx.strokeStyle = m.strong ? 'rgba(224, 92, 92, 0.85)' : 'rgba(224, 163, 63, 0.35)'
        ctx.lineWidth = m.strong ? 1.6 : 1
        ctx.beginPath()
        ctx.moveTo(x, PAD_T)
        ctx.lineTo(x, PAD_T + plotH)
        ctx.stroke()
      }
      ctx.lineWidth = 1
    }

    channels.forEach((ch, ci) => {
      const pts = ch.points
      if (!pts.length) return
      let max = 0
      for (const [, v] of pts) if (v > max) max = v
      if (ch.unit === 'percent') max = Math.max(max, 100)
      // Permyriad full scale is 10000 (not 100); scaling against 100 would pin the series to the top.
      if (ch.unit === 'permyriad') max = Math.max(max, 10000)
      if (max <= 0) max = 1

      ctx.strokeStyle = SERIES_COLORS[ci % SERIES_COLORS.length]
      ctx.lineWidth = 1.4
      ctx.beginPath()
      // Decimate points when there are far more samples than pixels for smooth rendering.
      const step = Math.max(1, Math.floor(pts.length / (plotW * 2)))
      let started = false
      for (let i = 0; i < pts.length; i += step) {
        const [t, v] = pts[i]
        if (t < view.start - span * 0.02 || t > view.end + span * 0.02) continue
        const x = xOf(t)
        const y = PAD_T + plotH - (v / max) * plotH
        if (!started) {
          ctx.moveTo(x, y)
          started = true
        } else ctx.lineTo(x, y)
      }
      ctx.stroke()
    })

    // Draw bookmarks above the series with staggered labels so dense bookmarks remain readable.
    if (bookmarks && bookmarks.length > 0) {
      ctx.font = '10px ui-monospace, Menlo, monospace'
      ctx.textBaseline = 'top'
      let slot = 0
      for (const b of bookmarks) {
        if (b.timeNanos < view.start || b.timeNanos > view.end) continue
        const x = Math.round(xOf(b.timeNanos)) + 0.5
        ctx.strokeStyle = b.color
        ctx.lineWidth = 1.2
        ctx.setLineDash(b.dashed ? [4, 3] : [])
        ctx.beginPath()
        ctx.moveTo(x, PAD_T)
        ctx.lineTo(x, PAD_T + plotH)
        ctx.stroke()
        ctx.setLineDash([])

        const label = b.name || 'Bookmark'
        const tw = ctx.measureText(label).width
        // Flip label to the left of the line near the right edge to avoid clipping.
        const left = x + 4 + tw > PAD_L + plotW ? x - 4 - tw : x + 4
        const top = PAD_T + 2 + (slot % 3) * 12
        ctx.fillStyle = 'rgba(14, 16, 19, 0.82)'
        ctx.fillRect(left - 2, top - 1, tw + 4, 12)
        ctx.fillStyle = b.color
        ctx.fillText(label, left, top)
        slot++
      }
      ctx.lineWidth = 1
    }

    if (cursor) {
      const x = Math.round(xOf(cursor.t)) + 0.5
      ctx.strokeStyle = '#7f8b9a'
      ctx.setLineDash([3, 3])
      ctx.beginPath()
      ctx.moveTo(x, PAD_T)
      ctx.lineTo(x, PAD_T + plotH)
      ctx.stroke()
      ctx.setLineDash([])
    }
  }, [channels, size, view, cursor, markers, bookmarks])

  useEffect(() => {
    draw()
  }, [draw])

  useEffect(() => {
    const el = canvasRef.current
    if (!el) return
    const onWheel = (e: WheelEvent) => {
      e.preventDefault()
      const rect = el.getBoundingClientRect()
      const fx = (e.clientX - rect.left - PAD_L) / Math.max(1, rect.width - PAD_L - PAD_R)
      const anchor = view.start + fx * (view.end - view.start)
      const factor = e.deltaY > 0 ? 1.25 : 1 / 1.25
      let span = Math.min(durationNanos, Math.max(durationNanos / 5000, (view.end - view.start) * factor))
      let start = anchor - fx * span
      start = Math.max(0, Math.min(durationNanos - span, start))
      setView({ start, end: start + span })
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [view, durationNanos])

  const dragRef = useRef<number | null>(null)

  const onMove = (e: React.PointerEvent) => {
    const rect = canvasRef.current!.getBoundingClientRect()
    const plotW = rect.width - PAD_L - PAD_R
    const t = view.start + ((e.clientX - rect.left - PAD_L) / plotW) * (view.end - view.start)
    if (dragRef.current !== null) {
      const dx = e.clientX - dragRef.current
      dragRef.current = e.clientX
      const span = view.end - view.start
      let start = view.start - (dx / plotW) * span
      start = Math.max(0, Math.min(durationNanos - span, start))
      setView({ start, end: start + span })
      return
    }
    setCursor({ x: e.clientX - rect.left, t })
  }

  // Binary search for the nearest point on each channel at the crosshair timestamp.
  const readout = cursor
    ? channels.map((ch) => {
        const pts = ch.points
        let lo = 0
        let hi = pts.length - 1
        while (lo < hi) {
          const mid = (lo + hi) >> 1
          if (pts[mid][0] < cursor.t) lo = mid + 1
          else hi = mid
        }
        return { ch, v: pts[lo]?.[1] ?? 0 }
      })
    : channels.map((ch) => ({ ch, v: ch.points[ch.points.length - 1]?.[1] ?? 0 }))

  return (
    <div>
      <div
        className="canvaswrap"
        ref={wrapRef}
        style={{ height, border: '1px solid var(--line)', borderRadius: 4 }}
      >
        <canvas
          ref={canvasRef}
          style={{ cursor: 'crosshair' }}
          onPointerDown={(e) => {
            ;(e.target as HTMLElement).setPointerCapture(e.pointerId)
            dragRef.current = e.clientX
          }}
          onPointerUp={() => (dragRef.current = null)}
          onPointerMove={onMove}
          onPointerLeave={() => setCursor(null)}
        />
      </div>

      <div className="faint" style={{ marginTop: 8, fontSize: 12 }}>
        {formatNanos(view.start)} – {formatNanos(view.end)} · Scroll to zoom, drag to pan
      </div>

      <div className="legend" style={{ borderBottom: 'none', paddingLeft: 0 }}>
        {readout.map(({ ch, v }, i) => (
          <span key={ch.id}>
            <i style={{ background: SERIES_COLORS[i % SERIES_COLORS.length] }} />
            {ch.name}
            <span className="num" style={{ marginLeft: 6, color: 'var(--fg)' }}>
              {formatValue(v, ch.unit)}
            </span>
          </span>
        ))}
        {cursor && <span className="faint">Cursor {formatNanos(cursor.t)}</span>}
      </div>
    </div>
  )
}
