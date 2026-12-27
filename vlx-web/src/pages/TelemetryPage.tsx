import { useMemo } from 'react'
import { api } from '../api/client'
import { TELEMETRY_CHANNELS } from '../api/types'
import TimeSeriesChart, { type TimeMarker } from '../components/TimeSeriesChart'
import { useSession } from '../components/SessionShell'
import { PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount } from '../utils/format'

// Default selected channels: Heap Used (0), Threads (5), Loaded Classes (8), Process CPU Load (9).
const DEFAULT_CHANNELS = '0,5,8,9'

export default function TelemetryPage() {
  const s = useSession()
  const [channelsParam, setChannels] = useQueryState('channels', DEFAULT_CHANNELS)
  const ids = useMemo(
    () => channelsParam.split(',').map(Number).filter((n) => !Number.isNaN(n)),
    [channelsParam],
  )
  const { data, loading, error, elapsedMs } = useAsync(() => api.telemetry(s.id, ids), [s.id, channelsParam])

  // Overlay GC pauses as vertical markers so drops in heap usage correlate directly with GC events.
  const [showGc, setShowGc] = useQueryState('gc', s.available.gc ? '1' : '0')
  const gc = useAsync(
    () => (s.available.gc && showGc === '1' ? api.gc(s.id) : Promise.resolve(null)),
    [s.id, showGc],
  )
  // Overlay user- or trigger-created bookmarks as labeled vertical markers.
  const [showMarks, setShowMarks] = useQueryState('marks', s.available.bookmarks ? '1' : '0')
  const marks = useAsync(
    () => (s.available.bookmarks && showMarks === '1' ? api.bookmarks(s.id) : Promise.resolve(null)),
    [s.id, showMarks],
  )

  const markers: TimeMarker[] | undefined = useMemo(() => {
    if (!gc.data) return undefined
    return gc.data.events.map((e) => ({
      timeNanos: e.timeNanos,
      durationNanos: e.durationNanos,
      strong: e.full,
      label: e.collectorName,
    }))
  }, [gc.data])

  const toggle = (id: number) => {
    const next = ids.includes(id) ? ids.filter((x) => x !== id) : [...ids, id].sort((a, b) => a - b)
    setChannels(next.join(','))
  }

  const pointCount = data ? data.channels.reduce((n, c) => n + c.points.length, 0) : 0

  return (
    <div className="page">
      <PageHead
        title="Telemetries"
        note={data ? `${data.channels.length} channels, ${formatCount(pointCount)} points · loaded in ${elapsedMs.toFixed(0)}ms` : undefined}
      />
      <div className="toolbar">
        {TELEMETRY_CHANNELS.map((c) => (
          <label key={c.id} className="field">
            <input type="checkbox" checked={ids.includes(c.id)} onChange={() => toggle(c.id)} />
            <span>{c.name}</span>
          </label>
        ))}
        {s.available.gc && (
          <label className="field">
            <input
              type="checkbox"
              checked={showGc === '1'}
              onChange={() => setShowGc(showGc === '1' ? '0' : '1')}
            />
            <span>GC Pauses</span>
          </label>
        )}
        {s.available.bookmarks && (
          <label className="field">
            <input
              type="checkbox"
              checked={showMarks === '1'}
              onChange={() => setShowMarks(showMarks === '1' ? '0' : '1')}
            />
            <span>Bookmarks ({s.counts.bookmarks ?? 0})</span>
          </label>
        )}
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} empty={!!data && data.channels.length === 0} emptyText="Select at least one telemetry channel" />
        {data && data.channels.length > 0 && (
          <TimeSeriesChart
            channels={data.channels}
            durationNanos={s.durationNanos}
            height={420}
            markers={markers}
            bookmarks={marks.data?.bookmarks}
          />
        )}
      </div>
    </div>
  )
}
