import { useMemo } from 'react'
import type { ProbeControlObject } from '../api/types'
import { formatCount, formatNanos, shortenMethod } from '../utils/format'

/** Closed objects are rendered in blue; unclosed objects remaining at recording end are red. */
const CLOSED_COLOR = '#59a5e0'
const LEAKED_COLOR = '#e05c5c'

/** Maximum rows drawn in the timeline view; beyond this, the table view is more readable. */
const MAX_ROWS = 400

interface Props {
  objects: ProbeControlObject[]
  durationNanos: number
  selected: string
  onSelect: (id: string) => void
}

/**
 * Control Object timeline: one horizontal bar per connection/resource, ordered by open time.
 *
 * Reveals pool usage patterns that a sorted duration table hides: dense sequential bars
 * indicate connection churn, while bars spanning the entire recording highlight leaked or
 * long-held resources. Unclosed objects extend to recording end with a dashed right edge.
 */
export default function ControlObjectTimeline({
  objects,
  durationNanos,
  selected,
  onSelect,
}: Props) {
  // Always sort by open time on the timeline so pool churn patterns remain visually coherent.
  const rows = useMemo(
    () => [...objects].sort((a, b) => a.openNanos - b.openNanos).slice(0, MAX_ROWS),
    [objects],
  )

  const span = Math.max(durationNanos, 1)

  if (rows.length === 0) {
    return null
  }

  return (
    <div className="cot">
      <div className="legend" style={{ paddingLeft: 0 }}>
        <span>
          <i style={{ background: CLOSED_COLOR }} />
          Closed
        </span>
        <span>
          <i style={{ background: LEAKED_COLOR }} />
          Unclosed at recording end
        </span>
        <span className="spacer" />
        <span className="faint">
          Sorted by open time, timeline 0 – {formatNanos(durationNanos)}
          {objects.length > rows.length &&
            ` (showing first ${formatCount(MAX_ROWS)} of ${formatCount(objects.length)})`}
        </span>
      </div>

      {rows.map((o) => {
        const left = (o.openNanos / span) * 100
        const width = Math.max((o.aliveNanos / span) * 100, 0.3)
        return (
          <div
            key={o.id}
            className={`cot-row${String(o.id) === selected ? ' selected' : ''}`}
            onClick={() => onSelect(String(o.id))}
            title={`${o.name} · opened at ${formatNanos(o.openNanos)}, alive ${formatNanos(o.aliveNanos)}`}
          >
            <div className="cot-name">
              {o.threadName || `#${o.threadId}`}
              <span className="dim">{' '}{shortenMethod(o.openStackTop)}</span>
            </div>
            <div className="cot-track">
              <span
                className={o.leaked ? 'cot-bar leaked' : 'cot-bar'}
                style={{
                  left: `${left}%`,
                  width: `${width}%`,
                  background: o.leaked ? LEAKED_COLOR : CLOSED_COLOR,
                }}
              />
            </div>
            <div className="cot-num">{formatNanos(o.aliveNanos)}</div>
          </div>
        )
      })}
    </div>
  )
}
