import { useMemo } from 'react'
import { exactUnsigned, formatExactCount, formatExactNanos, plotFraction } from '../utils/exactInteger'
import type { DecimalInteger } from '../utils/exactInteger'

export interface NumericPoint {
  x: DecimalInteger
  y: DecimalInteger
  weight: DecimalInteger
  href?: string
}

export interface NumericSeries { id: string; label: string; points: NumericPoint[] }

const COLORS = ['#59a5e0', '#4caf6d', '#e0a33f', '#c38de0', '#ef7a9b', '#74c8c3']

/** Renders numeric points provided by the backend without frontend bucketing, fitting, or result derivation. */
export default function NumericScatter({ series, bubbles }: { series: NumericSeries[]; bubbles: boolean }) {
  const range = useMemo(() => {
    const points = series.flatMap(s => s.points)
    if (!points.length) return null
    const xs = points.map(p => exactUnsigned(p.x)), ys = points.map(p => exactUnsigned(p.y))
    const weights = points.map(p => exactUnsigned(p.weight))
    const min = (a: bigint[]) => a.reduce((x, y) => x < y ? x : y)
    const max = (a: bigint[]) => a.reduce((x, y) => x > y ? x : y)
    return { xmin: min(xs), xmax: max(xs), ymin: min(ys), ymax: max(ys), weight: max(weights) }
  }, [series])
  if (!range) return <div className="notice">No numeric samples available in the current range.</div>
  return <div className="numeric-scatter">
    <div className="plot-viewport" tabIndex={0} role="region" aria-label="Sample plot, horizontally scrollable">
    <svg viewBox="0 0 840 390" role="img" aria-label="Input size vs. duration distribution">
      <path d="M90 30V320H800" fill="none" stroke="var(--fg-faint)" />
      <text x="20" y="20">Duration</text><text x="800" y="375" textAnchor="end">Input size n</text>
      <text x="85" y="345">{String(range.xmin)}</text>
      <text x="800" y="345" textAnchor="end">{String(range.xmax)}</text>
      <text x="80" y="35" textAnchor="end">{formatExactNanos(range.ymax.toString())}</text>
      <text x="80" y="320" textAnchor="end">{formatExactNanos(range.ymin.toString())}</text>
      {series.map((s, i) => <g key={s.id} fill={COLORS[i % COLORS.length]}>
        {s.points.map((p, j) => {
          const cx = 100 + plotFraction(p.x, range.xmin.toString(), range.xmax.toString()) * 690
          const cy = 310 - plotFraction(p.y, range.ymin.toString(), range.ymax.toString()) * 270
          const r = bubbles ? 4 + Math.sqrt(plotFraction(p.weight, '0', range.weight.toString())) * 11 : 4
          const dot = <circle cx={cx} cy={cy} r={r} fillOpacity="0.65" tabIndex={p.href ? undefined : 0}>
            <title>{s.label} · n={p.x} · {p.y} ns · weight {formatExactCount(p.weight)}</title>
          </circle>
          return p.href ? <a key={j} href={p.href}>{dot}</a> : <g key={j}>{dot}</g>
        })}
      </g>)}
    </svg>
    </div>
    <div className="legend">{series.map((s, i) => <span key={s.id}><i style={{ background: COLORS[i % COLORS.length] }} />{s.label}</span>)}</div>
    <p className="faint">Coordinates are scaled for display; tooltips preserve exact raw integers.{bubbles ? ' Bubble size scales with the sample weight returned by the backend.' : ''}</p>
  </div>
}
