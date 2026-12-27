/**
 * Header banner showing which two snapshots are being compared, plus the diff bar legend.
 *
 * Displayed at the top of every comparison view so the direction of change ("Before -> After")
 * is always explicit and signed deltas cannot be misread.
 */
export default function CompareSides({ a, b }: { a: string; b: string }) {
  return (
    <div className="cmp-sides">
      <span className="cmp-side" title={a}>
        <span>Before</span>
        <b>{a}</b>
      </span>
      <span className="faint">→</span>
      <span className="cmp-side" title={b}>
        <span>After</span>
        <b>{b}</b>
      </span>
    </div>
  )
}

export function CompareLegend() {
  return (
    <span className="cmp-legend">
      <span>
        <i className="up" />
        Increased (right)
      </span>
      <span>
        <i className="down" />
        Decreased (left)
      </span>
    </span>
  )
}
