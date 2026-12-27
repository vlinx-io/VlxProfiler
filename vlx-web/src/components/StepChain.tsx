import type { CSSProperties } from 'react'
import type { WalkerStep } from '../api/types'
import { formatBytes, formatCount } from '../utils/format'

/**
 * Heap Walker selection step chain: a horizontal path of every step taken so far,
 * allowing users to click any earlier step to backtrack.
 *
 * Each step displays object count, shallow size, and retained size so users can see
 * whether they are moving toward the true retaining owner (retained size rising) or
 * have taken a side branch (retained size dropping).
 *
 * Inline styles are used intentionally because this layout is local to this component.
 */

const bar: CSSProperties = {
  display: 'flex',
  alignItems: 'stretch',
  gap: 6,
  flexWrap: 'wrap',
  padding: '8px 20px',
  borderBottom: '1px solid var(--line)',
  background: 'var(--bg-panel)',
  flex: 'none',
}

const base: CSSProperties = {
  border: '1px solid var(--line)',
  borderRadius: 3,
  padding: '5px 10px',
  background: 'var(--bg-raise)',
  minWidth: 150,
  maxWidth: 320,
  textAlign: 'left',
  font: 'inherit',
  color: 'var(--fg)',
  display: 'flex',
  flexDirection: 'column',
  gap: 2,
}

const arrow: CSSProperties = {
  alignSelf: 'center',
  color: 'var(--fg-faint)',
  fontSize: 12,
}

const titleStyle: CSSProperties = {
  fontSize: 12,
  whiteSpace: 'nowrap',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
}

const statStyle: CSSProperties = {
  fontSize: 11,
  color: 'var(--fg-dim)',
  fontFamily: 'var(--mono)',
  whiteSpace: 'nowrap',
}

export default function StepChain({
  chain,
  onRetreat,
  onClear,
}: {
  chain: WalkerStep[]
  /** Backtrack to a clicked step by discarding all subsequent steps. */
  onRetreat: (spec: string) => void
  onClear: () => void
}) {
  if (chain.length === 0) return null

  return (
    <div style={bar}>
      <button className="btn ghost" onClick={onClear} title="Reset to the starting selection">
        Clear
      </button>
      <span style={arrow}>│</span>
      {chain.map((step, i) => {
        const current = i === chain.length - 1
        const style: CSSProperties = {
          ...base,
          cursor: current ? 'default' : 'pointer',
          borderColor: current ? 'var(--accent-dim)' : 'var(--line)',
          background: current ? 'var(--bg-active)' : 'var(--bg-raise)',
        }
        return (
          <span key={step.spec} style={{ display: 'contents' }}>
            {i > 0 && <span style={arrow}>→</span>}
            <button
              style={style}
              disabled={current}
              onClick={() => onRetreat(step.spec)}
              title={current ? step.title : `Return to this step: ${step.title}`}
            >
              <span style={titleStyle}>
                <span style={{ color: 'var(--fg-faint)', marginRight: 6 }}>{i + 1}</span>
                {step.title}
              </span>
              <span style={statStyle}>
                {formatCount(step.objects)} objs · Shallow {formatBytes(step.shallow)} · Retained{' '}
                {formatBytes(step.retained)}
              </span>
            </button>
          </span>
        )
      })}
    </div>
  )
}
