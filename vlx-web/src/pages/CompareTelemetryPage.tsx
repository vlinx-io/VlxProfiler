import { api } from '../api/client'
import type { CompareTelemetryChannel, CompareTelemetryMeasure } from '../api/types'
import { NotEnough, useCompare } from '../components/CompareShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import type { Unit } from '../utils/format'
import { formatValue } from '../utils/format'

const MEASURE_OPTIONS = [
  { value: 'last', label: 'Last Value' },
  { value: 'max', label: 'Maximum' },
  { value: 'avg', label: 'Average' },
  { value: 'min', label: 'Minimum' },
  { value: 'first', label: 'First Value' },
]

/**
 * Telemetries comparison (analogous to JProfiler telemetry comparisons).
 *
 * The only comparison view supporting more than two snapshots at once: each channel series is
 * reduced to a single summary value per snapshot and plotted by snapshot index rather than wall
 * time, since snapshot recording windows rarely align.
 */
export default function CompareTelemetryPage() {
  const { ids, nameOf } = useCompare()
  const [measure, setMeasure] = useQueryState('measure', 'last')
  const enough = ids.length >= 2

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      enough
        ? api.compareTelemetry(ids, measure as CompareTelemetryMeasure)
        : Promise.resolve(null),
    [ids.join(','), measure],
  )

  if (!enough) {
    return (
      <div className="page">
        <PageHead title="Telemetries Comparison" />
        <div className="page-scroll">
          <NotEnough ids={ids} />
        </div>
      </div>
    )
  }

  return (
    <div className="page">
      <PageHead
        title="Telemetries Comparison"
        note={
          data
            ? `${data.snapshots.length} snapshots, ${data.channels.length} channels · fetched in ${elapsedMs.toFixed(0)}ms`
            : undefined
        }
      />

      <div className="toolbar">
        <Field label="Aggregate">
          <Select value={measure} onChange={setMeasure} options={MEASURE_OPTIONS} />
        </Field>
        <span className="faint">X-axis shows snapshot order, not wall time</span>
      </div>

      <div className="page-scroll">
        <StateView
          loading={loading}
          error={error}
          empty={!!data && data.channels.length === 0}
          emptyText="None of these snapshots contain telemetry data"
        />
        {data && data.channels.length > 0 && (
          <>
            <div className="notice" style={{ padding: '2px 0 10px' }}>
              {data.snapshots.map((s, i) => (
                <span key={s.id} style={{ marginRight: 16 }}>
                  <b>#{i + 1}</b> {s.name || nameOf(s.id)}
                </span>
              ))}
            </div>
            <div
              style={{
                display: 'grid',
                gridTemplateColumns: 'repeat(auto-fill, minmax(min(100%, 320px), 1fr))',
                gap: 'var(--space-panel)',
              }}
            >
              {data.channels.map((c) => (
                <ChannelCard
                  key={c.id}
                  channel={c}
                  measure={measure as CompareTelemetryMeasure}
                  labels={data.snapshots.map((_, i) => `#${i + 1}`)}
                />
              ))}
            </div>
          </>
        )}
      </div>
    </div>
  )
}

/**
 * Bar chart for a single telemetry channel, one bar per snapshot.
 *
 * Snapshots missing this channel render a hatched empty bar rather than zero so missing
 * measurements are clearly distinguished from actual zero values.
 */
function ChannelCard({
  channel,
  measure,
  labels,
}: {
  channel: CompareTelemetryChannel
  measure: CompareTelemetryMeasure
  labels: string[]
}) {
  const unit: Unit =
    channel.unit === 'bytes' ? 'bytes' : channel.unit === 'nanos' ? 'nanos' : 'count'
  const values = channel.stats.map((s) => (s.present ? (s[measure] ?? 0) : null))
  const present = values.filter((v): v is number => v !== null)
  const max = present.length ? Math.max(...present) : 0
  const first = present.length ? present[0] : 0
  const last = present.length ? present[present.length - 1] : 0

  return (
    <div className="telemetry-channel-card" style={{ background: 'var(--bg-panel)', border: '1px solid var(--line)', borderRadius: 4, padding: 10 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'baseline', gap: 8 }}>
        <span style={{ fontSize: 13 }}>{channel.name}</span>
        {unitText(channel.unit) && (
          <span className="faint" style={{ fontSize: 11 }}>
            {unitText(channel.unit)}
          </span>
        )}
        <span className="spacer" style={{ flex: 1 }} />
        {present.length >= 2 && (
          <span
            className="num"
            style={{ fontSize: 12, color: last > first ? 'var(--danger)' : last < first ? 'var(--ok)' : 'var(--fg-dim)' }}
          >
            {signedShort(last - first, channel.unit, unit)}
          </span>
        )}
      </div>
      <div className="cmp-bars">
        {values.map((v, i) => (
          <div className="col" key={i}>
            <span className="v">{v === null ? 'N/A' : formatShort(v, channel.unit, unit)}</span>
            <span
              className={v === null ? 'b absent' : 'b'}
              style={{ height: v === null ? 8 : Math.max(2, max > 0 ? (v / max) * 104 : 2) }}
            />
            <span className="n">{labels[i]}</span>
          </div>
        ))}
      </div>
    </div>
  )
}

/** Omit unit suffix for channels whose name already implies a count (e.g. Threads, Loaded Classes). */
function unitText(unit: CompareTelemetryChannel['unit']): string {
  switch (unit) {
    case 'bytes':
      return 'bytes'
    case 'nanos':
      return 'ns'
    case 'permyriad':
      // Stored as integer basis points (1/100 of a percent) in snapshots; displayed as percentages
      return '%'
    default:
      return ''
  }
}

/** Convert integer basis points (permyriad) stored by the agent back to percentage display. */
function formatShort(v: number, raw: CompareTelemetryChannel['unit'], unit: Unit): string {
  if (raw === 'permyriad') return `${(v / 100).toFixed(1)}%`
  return formatValue(v, unit)
}

/** Delta between first and last present snapshots, formatted in the same display units as the bars. */
function signedShort(v: number, raw: CompareTelemetryChannel['unit'], unit: Unit): string {
  if (v === 0) return formatShort(0, raw, unit)
  return (v > 0 ? '+' : '-') + formatShort(Math.abs(v), raw, unit)
}
