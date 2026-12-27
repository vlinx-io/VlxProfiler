import type { ComparePresence } from '../api/types'
import type { Unit } from '../utils/format'
import { formatValue } from '../utils/format'

/**
 * Bidirectional diff bar centered on zero: increases extend right in red, decreases extend
 * left in green (matching standard profiler conventions where higher cost is a regression).
 *
 * `scale` should be the maximum absolute delta across the entire comparison result rather
 * than the current page, keeping bar lengths stable across pagination and filtering.
 */
export default function DiffBar({
  value,
  scale,
  unit,
  presence,
  width = 150,
}: {
  value: number
  /** Maximum absolute delta corresponding to a full half-bar */
  scale: number
  unit: Unit
  presence?: ComparePresence
  width?: number
}) {
  const half = width / 2
  const ratio = scale > 0 ? Math.min(1, Math.abs(value) / scale) : 0
  // Draw at least 1px for any non-zero delta so small changes are not rendered as zero
  const len = value === 0 ? 0 : Math.max(1, Math.round(ratio * half))
  const up = value > 0

  return (
    <span className="diffbar-wrap" title={signed(value, unit)}>
      <span className="diffbar" style={{ width }}>
        <span className="diffbar-axis" />
        {len > 0 && (
          <span
            className={up ? 'diffbar-fill up' : 'diffbar-fill down'}
            style={up ? { left: half, width: len } : { left: half - len, width: len }}
          />
        )}
      </span>
      {/* Place the numeric label outside the bar so full-width bars never clip the largest deltas */}
      <span className="diffbar-text">
        {value === 0 ? '' : signed(value, unit)}
        {presence && presence !== 'both' && (
          <span className="diffbar-tag">{presence === 'afterOnly' ? 'New' : 'Removed'}</span>
        )}
      </span>
    </span>
  )
}

/** Format a signed delta; zero omits a sign so it is not misread as a tiny increase. */
export function signed(value: number, unit: Unit): string {
  if (value === 0) return formatValue(0, unit)
  const text = formatValue(Math.abs(value), unit)
  return (value > 0 ? '+' : '-') + text
}

/**
 * Shared styles for snapshot comparison pages, colocated with the comparison components.
 */
export function CompareStyles() {
  return (
    <style
      // Deduplicate by ID when multiple comparison views mount
      id="vlx-compare-styles"
      dangerouslySetInnerHTML={{
        __html: `
.diffbar-wrap { display: inline-flex; align-items: center; gap: 8px; vertical-align: middle; }
.diffbar { position: relative; display: inline-block; height: 16px; flex: none; }
.diffbar-axis { position: absolute; left: 50%; top: 0; bottom: 0; width: 1px; background: var(--line); }
.diffbar-fill { position: absolute; top: 3px; height: 10px; border-radius: 1px; }
.diffbar-fill.up { background: var(--danger); }
.diffbar-fill.down { background: var(--ok); }
.diffbar-text { line-height: 16px; font-size: 11px; color: var(--fg-dim);
  white-space: nowrap; font-family: var(--mono); }
.diffbar-tag { margin-left: 5px; color: var(--warn); font-family: inherit; }

.cmp-legend { display: flex; align-items: center; gap: 14px; font-size: 11px; color: var(--fg-faint); }
.cmp-legend i { display: inline-block; width: 18px; height: 8px; border-radius: 1px;
  vertical-align: middle; margin-right: 4px; }
.cmp-legend i.up { background: var(--danger); }
.cmp-legend i.down { background: var(--ok); }

.cmp-sides { display: flex; align-items: center; gap: 8px; font-size: 12px; }
.cmp-side { background: var(--bg-raise); border: 1px solid var(--line);
  border-radius: 3px; padding: 2px 8px; }
.cmp-side b { font-weight: 600; color: var(--fg); }
.cmp-side span { color: var(--fg-faint); margin-right: 5px; }

.cmp-pick { display: flex; flex-direction: column; gap: 2px; padding: 4px 10px 10px; }
.cmp-pick button { display: flex; align-items: center; gap: 6px; text-align: left;
  background: none; border: 1px solid transparent; color: var(--fg-dim);
  font: inherit; font-size: 12px; padding: 4px 6px; border-radius: 3px; cursor: pointer; }
.cmp-pick button:hover { background: var(--bg-hover); color: var(--fg); }
.cmp-pick button.on { background: var(--bg-raise); color: var(--fg); border-color: var(--accent-dim); }
.cmp-pick .ord { flex: none; width: 20px; height: 18px; line-height: 18px; text-align: center;
  border-radius: 3px; font-size: 11px; font-family: var(--mono);
  background: var(--bg); color: var(--fg-faint); border: 1px solid var(--line); }
.cmp-pick button.on .ord { background: var(--accent-dim); color: #fff; border-color: transparent; }
.cmp-pick .fname { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.cmp-tree-row { display: flex; align-items: center; height: 24px; font-size: 12px;
  white-space: nowrap; cursor: pointer; }
.cmp-tree-row:hover { background: var(--bg-hover); }
.cmp-tree-row.selected { background: var(--bg-active); }
.cmp-tree-name { font-family: var(--mono); overflow: hidden; text-overflow: ellipsis; }
.cmp-twisty { display: inline-block; width: 14px; flex: none; color: var(--fg-faint); }

.cmp-bars { display: flex; align-items: flex-end; gap: 10px; height: 150px;
  padding: 10px 4px 0; }
.cmp-bars .col { flex: 1; display: flex; flex-direction: column; align-items: center;
  justify-content: flex-end; gap: 4px; min-width: 0; }
.cmp-bars .col .v { font-size: 11px; font-family: var(--mono); color: var(--fg-dim);
  white-space: nowrap; }
.cmp-bars .col .b { width: 100%; max-width: 64px; background: var(--bar); border-radius: 2px 2px 0 0; }
.cmp-bars .col .b.absent { background: repeating-linear-gradient(45deg,
  var(--line) 0 4px, transparent 4px 8px); }
.cmp-bars .col .n { font-size: 11px; color: var(--fg-faint); }
`,
      }}
    />
  )
}
