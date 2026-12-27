import type { ReactNode } from 'react'

export function PageHead({ title, note, children }: { title: string; note?: ReactNode; children?: ReactNode }) {
  return (
    <div className="page-head">
      <span className="page-title">{title}</span>
      {note && <span className="page-note">{note}</span>}
      <span className="spacer" />
      {children}
    </div>
  )
}

export function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <label className="field">
      <span>{label}</span>
      {children}
    </label>
  )
}

export function Select({
  value,
  onChange,
  options,
}: {
  value: string
  onChange: (v: string) => void
  options: { value: string; label: string }[]
}) {
  return (
    <select value={value} onChange={(e) => onChange(e.target.value)}>
      {options.map((o) => (
        <option key={o.value} value={o.value}>
          {o.label}
        </option>
      ))}
    </select>
  )
}

/** Shared loading, error, and empty state view used across pages. */
export function StateView({
  loading,
  error,
  empty,
  emptyText = 'This snapshot does not contain data of this type.',
}: {
  loading: boolean
  error: string | null
  empty?: boolean
  emptyText?: string
}) {
  if (loading) return <div className="notice">Loading…</div>
  if (error) return <div className="notice error">Failed to load: {error}</div>
  if (empty) return <div className="notice">{emptyText}</div>
  return null
}

export function LoadingBar({ show }: { show: boolean }) {
  return <div style={{ height: 2, flex: 'none' }}>{show && <div className="loading-bar" />}</div>
}
