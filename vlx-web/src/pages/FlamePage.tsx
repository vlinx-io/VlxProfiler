import { useRef } from 'react'
import { api } from '../api/client'
import FlameGraph from '../components/FlameGraph'
import SamplingQualityBar from '../components/SamplingQualityBar'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatValue } from '../utils/format'
import { buildFlameIndexAsync } from '../workers'
import { THREAD_STATE_OPTIONS } from './CallTreePage'

export default function FlamePage() {
  const s = useSession()
  const [threadState, setThreadState] = useQueryState('threadState', 'runnable')
  const [search, setSearch] = useQueryState('q', '')

  const fetchMs = useRef(0)
  const buildMs = useRef(0)
  const offMainThread = useRef(false)

  // Same as Call Tree: transfer raw bytes to the Worker so decoding, parsing, and level layout run off the main thread
  const { data: index, loading, error } = useAsync(
    async () => {
      const r = await buildFlameIndexAsync(() => api.cpuFlameRaw(s.id, { threadState }))
      fetchMs.current = r.fetchMs
      buildMs.current = r.ms
      offMainThread.current = r.offMainThread
      return r.index
    },
    [s.id, threadState],
  )

  return (
    <div className="page">
      <PageHead
        title="Flame Graph"
        note={
          index
            ? `${formatCount(index.count)} frames, max depth ${index.levels}, `
              + `total ${formatValue(index.totalWeight, 'nanos')} · `
              + `fetch ${fetchMs.current.toFixed(0)}ms, index ${buildMs.current.toFixed(1)}ms `
              + `(${offMainThread.current ? 'worker thread' : 'main thread'})`
            : undefined
        }
      />
      <SamplingQualityBar sessionId={s.id} />
      <div className="toolbar">
        <Field label="Thread State">
          <Select value={threadState} onChange={setThreadState} options={THREAD_STATE_OPTIONS} />
        </Field>
        <Field label="Search">
          <input
            type="search"
            value={search}
            placeholder="Method or package name"
            style={{ width: 240 }}
            onChange={(e) => setSearch(e.target.value)}
          />
        </Field>
        <span className="spacer" />
        <span className="faint" style={{ fontSize: 12 }}>
          Left-click to zoom in, right-click to step up, scroll to zoom, drag to pan
        </span>
      </div>

      <StateView loading={loading} error={error} />
      {index && <FlameGraph index={index} unit="nanos" search={search} />}
    </div>
  )
}
