import { useMemo } from 'react'
import { api } from '../api/client'
import type { ThreadInfo, ThreadList, ThreadTimeline } from '../api/types'
import { THREAD_STATE_NAMES } from '../api/types'
import ThreadTimelineChart from '../components/ThreadTimelineChart'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatBytes, formatCount, formatNanos } from '../utils/format'

const VIEW_OPTIONS = [
  { value: 'timeline', label: 'State Timeline' },
  { value: 'list', label: 'Thread List' },
]

const KIND_OPTIONS = [
  { value: 'all', label: 'All Threads' },
  { value: 'platform', label: 'Platform Threads' },
  { value: 'virtual', label: 'Virtual Threads' },
]

const SORT_OPTIONS = [
  { value: 'cpu', label: 'CPU Time' },
  { value: 'blocked', label: 'Monitor Events' },
  { value: 'alloc', label: 'Allocations' },
  { value: 'start', label: 'Start Time' },
  { value: 'name', label: 'Name' },
]

/** Concise explanation of how the thread timeline was reconstructed. */
const SOURCE_TEXT: Record<ThreadTimeline['source'], string> = {
  stateChanges: 'derived from recorded thread state changes',
  cpuSamples: 'reconstructed from CPU samples (resolution is one sampling interval; unsampled intervals are blank)',
  none: 'unavailable (this snapshot has neither state change records nor CPU samples)',
}

export default function ThreadsPage() {
  const s = useSession()
  const [view, setView] = useQueryState('view', 'timeline')
  const [kind, setKind] = useQueryState('kind', 'all')
  const [sort, setSort] = useQueryState('sort', 'cpu')
  const [keyword, setKeyword] = useQueryState('q', '')
  const [selected, setSelected] = useQueryState('thread', '')

  const list = useAsync(() => api.threads(s.id, { kind, sort, q: keyword }), [s.id, kind, sort, keyword])
  const timeline = useAsync(() => api.threadTimeline(s.id, { q: keyword }), [s.id, keyword])

  const columns: Column<ThreadInfo>[] = useMemo(
    () => [
      { key: 'name', title: 'Name', render: (t) => <ThreadName thread={t} /> },
      { key: 'group', title: 'Group', width: 110, render: (t) => <span className="dim">{t.group}</span> },
      {
        key: 'kind',
        title: 'Type',
        width: 96,
        render: (t) => (t.virtualBucket ? 'Aggregated' : t.virtual ? 'Virtual' : t.daemon ? 'Daemon' : 'Regular'),
      },
      {
        key: 'state',
        title: 'State',
        width: 92,
        render: (t) => (t.state < 0 ? <span className="faint">Not recorded</span> : THREAD_STATE_NAMES[t.state]),
      },
      { key: 'cpu', title: 'CPU Time', width: 104, align: 'right', render: (t) => formatNanos(t.cpuTimeNanos) },
      { key: 'alloc', title: 'Allocated', width: 92, align: 'right', render: (t) => formatBytes(t.allocBytes) },
      {
        key: 'blocked',
        title: 'Monitor Events',
        width: 92,
        align: 'right',
        render: (t) => (t.blockedCount + t.waitedCount === 0 ? <span className="faint">0</span> : formatCount(t.blockedCount + t.waitedCount)),
      },
      {
        key: 'start',
        title: 'Start Time',
        width: 104,
        align: 'right',
        // The overflow bucket's timestamp reflects bucket creation, not any individual thread's start time.
        render: (t) => (t.virtualBucket ? <span className="faint">—</span> : formatNanos(t.startTimeNanos)),
      },
    ],
    [],
  )

  const shown = list.data?.threads.length ?? 0
  const total = list.data?.total ?? 0
  const segCount = timeline.data?.threads.reduce((n, t) => n + t.segments.length, 0) ?? 0

  return (
    <div className="page">
      <PageHead
        title="Threads"
        note={
          view === 'timeline'
            ? timeline.data
              ? `${formatCount(timeline.data.threads.length)} threads, ${formatCount(segCount)} segments`
              : undefined
            : list.data
              ? shown < total
                ? `Showing top ${formatCount(shown)} of ${formatCount(total)} threads`
                : `${formatCount(total)} threads`
              : undefined
        }
      />
      <div className="toolbar">
        <Field label="View">
          <Select value={view} onChange={setView} options={VIEW_OPTIONS} />
        </Field>
        {view === 'list' && (
          <>
            <Field label="Scope">
              <Select value={kind} onChange={setKind} options={KIND_OPTIONS} />
            </Field>
            <Field label="Sort">
              <Select value={sort} onChange={setSort} options={SORT_OPTIONS} />
            </Field>
          </>
        )}
        <Field label="Name">
          <input
            value={keyword}
            placeholder="Filter by name"
            onChange={(e) => setKeyword(e.target.value)}
            style={{ width: 160 }}
          />
        </Field>
        {selected && <span className="chip">Selected thread {selected}</span>}
      </div>

      <VirtualOverflowNote data={list.data ?? timeline.data} />

      {view === 'timeline' ? (
        <>
          <StateView loading={timeline.loading} error={timeline.error} />
          {timeline.data && (
            <>
              <div className="legend">
                <span className="faint">Timeline {SOURCE_TEXT[timeline.data.source]}</span>
                {timeline.data.truncated && (
                  <span className="faint">
                    {' '}· {formatCount(timeline.data.total)} threads have activity; showing the top{' '}
                    {formatCount(timeline.data.threads.length)} most active
                  </span>
                )}
              </div>
              {timeline.data.threads.length > 0 ? (
                <ThreadTimelineChart timeline={timeline.data} onPickThread={(id) => setSelected(String(id))} />
              ) : (
                <div className="notice">No timeline segments to display. Switch to Thread List to inspect thread names, types, and totals.</div>
              )}
            </>
          )}
        </>
      ) : (
        <>
          <StateView loading={list.loading} error={list.error} />
          {list.data && (
            <VirtualTable
              rows={list.data.threads}
              columns={columns}
              rowKey={(t) => t.threadId}
              selectedKey={selected === '' ? undefined : Number(selected)}
              onSelect={(t) => setSelected(String(t.threadId))}
            />
          )}
        </>
      )}
    </div>
  )
}

/** Unnamed virtual threads are common, so fall back to #threadId; badge overflow and pre-existing entries. */
function ThreadName({ thread }: { thread: ThreadInfo }) {
  return (
    <>
      {thread.name || <span className="faint">#{thread.threadId}</span>}
      {thread.virtualBucket && <span className="chip warn" style={{ marginLeft: 6 }}>Aggregated</span>}
      {thread.preExisting && <span className="chip" style={{ marginLeft: 6 }}>Pre-existing</span>}
    </>
  )
}

/**
 * Notice shown when virtual thread registration hits the configured cap and excess virtual
 * threads are folded into an aggregated overflow bucket.
 */
function VirtualOverflowNote({ data }: { data?: ThreadList | ThreadTimeline | null }) {
  if (!data || data.virtualOverflowCount <= 0) return null
  return (
    <div className="notice">
      {formatCount(data.virtualOverflowCount)} additional virtual threads exceeded the individual tracking limit
      ({formatCount(data.maxVirtualThreads)}) and were aggregated into a single overflow bucket.
    </div>
  )
}
