import { useState } from 'react'
import { api } from '../api/client'
import type { ThreadDumpDiff, ThreadDumpEntry, ThreadDumpGroup, ThreadDumpSummary } from '../api/types'
import { THREAD_STATE_COLORS, THREAD_STATE_NAMES } from '../api/types'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatCount, formatNanos, shortenMethod } from '../utils/format'

/**
 * Thread Dumps: where every thread was parked or executing at a specific point in time.
 *
 * Unlike the thread timeline (which tracks a thread's state over time), a dump shows a
 * cross-section of all platform threads at once—essential when a process is completely stalled
 * and CPU sampling has nothing runnable to sample.
 *
 * Threads are grouped by identical stack trace by default so dozens of pooled workers collapse
 * into a concise set of distinct call stacks.
 */
export default function ThreadDumpsPage() {
  const s = useSession()
  const [view, setView] = useQueryState('view', 'one')
  const [index, setIndex] = useQueryState('n', '0')
  const [diffA, setDiffA] = useQueryState('a', '0')
  const [diffB, setDiffB] = useQueryState('b', '1')

  const list = useAsync(() => api.threadDumps(s.id), [s.id])
  const dumps = list.data?.dumps ?? []

  return (
    <div className="page">
      <DumpStyles />
      <PageHead
        title="Thread Dumps"
        note={list.data ? `${list.data.count} dump${list.data.count === 1 ? '' : 's'}` : undefined}
      />
      <div className="toolbar">
        <Field label="View">
          <Select
            value={view}
            onChange={setView}
            options={[
              { value: 'one', label: 'Single Dump' },
              { value: 'diff', label: 'Compare Two' },
            ]}
          />
        </Field>
        {view === 'one' && dumps.length > 0 && (
          <Field label="Dump">
            <Select value={index} onChange={setIndex} options={dumps.map(dumpOption)} />
          </Field>
        )}
        {view === 'diff' && dumps.length > 1 && (
          <>
            <Field label="Before">
              <Select value={diffA} onChange={setDiffA} options={dumps.map(dumpOption)} />
            </Field>
            <Field label="After">
              <Select value={diffB} onChange={setDiffB} options={dumps.map(dumpOption)} />
            </Field>
          </>
        )}
      </div>

      <StateView
        loading={list.loading}
        error={list.error}
        empty={!list.loading && dumps.length === 0}
        emptyText="No thread dumps in this snapshot. Capture dumps with a trigger, e.g. trigger=on=timer;interval=10s;do=threadDump"
      />

      {dumps.length > 0 && view === 'one' && <OneDump sessionId={s.id} index={Number(index) || 0} />}
      {dumps.length > 1 && view === 'diff' && (
        <DiffDumps sessionId={s.id} a={Number(diffA) || 0} b={Number(diffB) || 1} />
      )}
      {dumps.length === 1 && view === 'diff' && (
        <div className="notice">Only one thread dump was captured. Capture at least two dumps (e.g. increase the trigger max count) to compare.</div>
      )}
    </div>
  )
}

function dumpOption(d: ThreadDumpSummary) {
  return {
    value: String(d.index),
    label: `#${d.index + 1} · ${formatNanos(d.timeNanos)}${d.label ? ` · ${d.label}` : ''}`,
  }
}

// ---------------- Single Dump ----------------

function OneDump({ sessionId, index }: { sessionId: string; index: number }) {
  const { data, loading, error } = useAsync(() => api.threadDump(sessionId, index), [sessionId, index])
  const [openStack, setOpenStack] = useState<number | null>(null)

  if (loading || error) return <StateView loading={loading} error={error} />
  if (!data) return null

  return (
    <div className="page-scroll">
      <div className="dump-head">
        <span>
          Captured at <b>{formatNanos(data.timeNanos)}</b>
        </span>
        <span>
          {formatCount(data.threadCount)} threads across <b>{data.groupCount}</b> distinct stacks
        </span>
      </div>
      <Coverage liveVirtualThreads={data.liveVirtualThreads} hasLocks={data.hasLocks} />

      {data.groups.map((g) => (
        <GroupCard
          key={g.stackId}
          group={g}
          total={data.threadCount}
          open={openStack === g.stackId}
          onToggle={() => setOpenStack(openStack === g.stackId ? null : g.stackId)}
        />
      ))}
    </div>
  )
}

function GroupCard({
  group,
  total,
  open,
  onToggle,
}: {
  group: ThreadDumpGroup
  total: number
  open: boolean
  onToggle: () => void
}) {
  const share = total > 0 ? Math.round((group.count / total) * 100) : 0
  return (
    <div className="dump-group">
      <button className="dump-group-head" onClick={onToggle}>
        <span className="dump-twisty">{open ? '▾' : '▸'}</span>
        <span className="dump-count">{group.count}</span>
        <span className="dump-top" title={group.stackTop}>
          {group.stackTop ? shortenMethod(group.stackTop) : 'No Java frames'}
        </span>
        <span className="dump-share">{share}%</span>
      </button>
      {open && (
        <div className="dump-body">
          <div className="dump-threads">
            {group.threads.map((t) => (
              <ThreadChip key={t.threadId} entry={t} />
            ))}
            {group.threadsTruncated && <span className="faint">…and more (showing first entries only)</span>}
          </div>
          {group.frames.length > 0 ? (
            <pre className="dump-frames">{group.frames.map((f) => `    at ${f}`).join('\n')}</pre>
          ) : (
            <div className="faint" style={{ padding: '4px 0' }}>
              These threads had no Java frames (typically internal JVM native threads).
            </div>
          )}
        </div>
      )}
    </div>
  )
}

function ThreadChip({ entry }: { entry: ThreadDumpEntry }) {
  const held = entry.held ?? []
  const tip = [
    entry.name || `#${entry.threadId}`,
    `State: ${stateName(entry.state)}`,
    entry.waitMonitor ? `Waiting on ${entry.waitMonitor} (held by ${entry.waitOwnerThreadName || 'unknown'})` : '',
    held.length > 0 ? `Holding ${held.map((h) => h.monitor).join(', ')}` : '',
  ]
    .filter(Boolean)
    .join('\n')

  return (
    <span className="dump-chip" title={tip}>
      <i style={{ background: stateColor(entry.state) }} />
      {entry.name || `#${entry.threadId}`}
      {entry.waitMonitor && <b className="dump-lock wait">Waiting</b>}
      {held.length > 0 && <b className="dump-lock hold">Holds {held.length}</b>}
    </span>
  )
}

/**
 * Coverage disclaimer shown unconditionally (never collapsed).
 *
 * JVMTI GetAllStackTraces only enumerates platform threads, not virtual threads.
 * Disclosing live virtual thread counts avoids misleading users into thinking only
 * platform threads existed.
 */
function Coverage({ liveVirtualThreads, hasLocks }: { liveVirtualThreads: number; hasLocks: boolean }) {
  return (
    <div className="notice faint">
      This dump covers platform threads only.{' '}
      {liveVirtualThreads > 0 ? (
        <>
          <b>{formatCount(liveVirtualThreads)}</b> virtual threads were live at capture time,
          but their stacks are not included because JVMTI does not provide an API to enumerate virtual threads.
        </>
      ) : (
        'No virtual threads were live at capture time.'
      )}
      {!hasLocks && ' Lock ownership capabilities were unavailable in this JVM, so held and waited monitors are not shown.'}
    </div>
  )
}

// ---------------- Compare Two ----------------

function DiffDumps({ sessionId, a, b }: { sessionId: string; a: number; b: number }) {
  const { data, loading, error } = useAsync(
    () => api.threadDumpDiff(sessionId, a, b),
    [sessionId, a, b],
  )
  if (loading || error) return <StateView loading={loading} error={error} />
  if (!data) return null
  if (a === b) {
    return <div className="notice">The same dump is selected on both sides. Choose a different dump to compare.</div>
  }
  return (
    <div className="page-scroll">
      <DiffSummary diff={data} />
      <DiffSection
        title="Added Threads"
        hint="Present in the later dump only (e.g. thread pool expansion or newly started workers)."
        rows={data.added.map((e) => ({
          key: e.threadId,
          name: e.name || `#${e.threadId}`,
          state: e.state,
          detail: '',
        }))}
      />
      <DiffSection
        title="Removed Threads"
        hint="Present in the earlier dump only; these threads exited between captures."
        rows={data.removed.map((e) => ({
          key: e.threadId,
          name: e.name || `#${e.threadId}`,
          state: e.state,
          detail: '',
        }))}
      />
      <DiffSection
        title="Changed Threads"
        hint="Present in both dumps, with a different stack top or state (e.g. moved from processing to blocked on a monitor)."
        rows={data.changed.map((c) => ({
          key: c.threadId,
          name: c.name || `#${c.threadId}`,
          state: c.toState,
          detail: `${shortenMethod(c.fromStackTop) || 'no stack'} → ${shortenMethod(c.toStackTop) || 'no stack'}`,
          fromState: c.fromState,
        }))}
      />
    </div>
  )
}

function DiffSummary({ diff }: { diff: ThreadDumpDiff }) {
  const cells = [
    { label: 'Added', value: diff.counts.added, cls: 'up' },
    { label: 'Removed', value: diff.counts.removed, cls: 'down' },
    { label: 'Changed', value: diff.counts.changed, cls: 'warn' },
    { label: 'Unchanged', value: diff.counts.same, cls: '' },
  ]
  return (
    <>
      <div className="dump-head">
        <span>
          Before: <b>{formatNanos(diff.a.timeNanos)}</b> {diff.a.label} · {diff.a.threadCount} threads
        </span>
        <span>
          After: <b>{formatNanos(diff.b.timeNanos)}</b> {diff.b.label} · {diff.b.threadCount} threads
        </span>
      </div>
      <div className="dump-tiles">
        {cells.map((c) => (
          <div key={c.label} className={`dump-tile ${c.cls}`}>
            <span className="v">{c.value}</span>
            <span className="n">{c.label}</span>
          </div>
        ))}
      </div>
      {(diff.virtualThreads.liveAtA > 0 || diff.virtualThreads.liveAtB > 0) && (
        <div className="notice faint">
          Virtual threads are excluded from this diff: {formatCount(diff.virtualThreads.liveAtA)} were live
          at the earlier dump and {formatCount(diff.virtualThreads.liveAtB)} at the later dump.
        </div>
      )}
    </>
  )
}

function DiffSection({
  title,
  hint,
  rows,
}: {
  title: string
  hint: string
  rows: { key: number; name: string; state: number; detail: string; fromState?: number }[]
}) {
  if (rows.length === 0) {
    return (
      <div className="dump-section">
        <div className="section-title">
          {title}
          <span className="faint"> · None</span>
        </div>
      </div>
    )
  }
  return (
    <div className="dump-section">
      <div className="section-title">
        {title}
        <span className="faint"> · {rows.length}</span>
      </div>
      <div className="faint" style={{ marginBottom: 6 }}>
        {hint}
      </div>
      <table className="tbl">
        <thead>
          <tr>
            <th>Thread</th>
            <th style={{ width: 140 }}>State</th>
            <th>Top Frame</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => (
            <tr key={r.key}>
              <td>{r.name}</td>
              <td>
                <i className="dump-dot" style={{ background: stateColor(r.state) }} />
                {r.fromState !== undefined && r.fromState !== r.state
                  ? `${stateName(r.fromState)} → ${stateName(r.state)}`
                  : stateName(r.state)}
              </td>
              <td title={r.detail}>{r.detail || <span className="faint">—</span>}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

// ---------------- Helpers ----------------

function stateName(state: number): string {
  return THREAD_STATE_NAMES[state] ?? 'Unknown'
}

function stateColor(state: number): string {
  return THREAD_STATE_COLORS[state] ?? 'var(--line)'
}

/** Page-local styles kept scoped to ThreadDumpsPage rather than cluttering the global stylesheet. */
function DumpStyles() {
  return (
    <style
      id="vlx-threaddump-styles"
      dangerouslySetInnerHTML={{
        __html: `
.dump-head { display: flex; gap: 24px; font-size: 12px; color: var(--fg-dim); padding: 4px 0 10px; }
.dump-head b { color: var(--fg); font-family: var(--mono); }

.dump-group { border: 1px solid var(--line); border-radius: 4px; margin-bottom: 6px;
  background: var(--bg-raise); overflow: hidden; }
.dump-group-head { display: flex; align-items: center; gap: 10px; width: 100%;
  background: none; border: none; color: var(--fg); font: inherit; font-size: 12px;
  padding: 7px 10px; cursor: pointer; text-align: left; }
.dump-group-head:hover { background: var(--bg-hover); }
.dump-twisty { flex: none; width: 12px; color: var(--fg-faint); }
.dump-count { flex: none; min-width: 30px; text-align: center; font-family: var(--mono);
  background: var(--accent-dim); color: #fff; border-radius: 3px; padding: 1px 6px; }
.dump-top { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis;
  white-space: nowrap; font-family: var(--mono); }
.dump-share { flex: none; color: var(--fg-faint); font-family: var(--mono); }

.dump-body { padding: 2px 12px 10px 34px; border-top: 1px solid var(--line); }
.dump-threads { display: flex; flex-wrap: wrap; gap: 6px; padding: 8px 0; }
.dump-chip { display: inline-flex; align-items: center; gap: 5px; font-size: 11px;
  background: var(--bg); border: 1px solid var(--line); border-radius: 10px; padding: 1px 8px; }
.dump-chip i { display: inline-block; width: 7px; height: 7px; border-radius: 50%; flex: none; }
.dump-lock { font-weight: 400; font-size: 10px; border-radius: 2px; padding: 0 4px; }
.dump-lock.wait { background: var(--danger); color: #fff; }
.dump-lock.hold { background: var(--warn); color: #000; }

.dump-frames { margin: 0; padding: 8px 10px; background: var(--bg); border-radius: 3px;
  font-family: var(--mono); font-size: 11px; line-height: 1.6; color: var(--fg-dim);
  overflow-x: auto; white-space: pre; }

.dump-section { margin-bottom: 20px; }
.dump-dot { display: inline-block; width: 7px; height: 7px; border-radius: 50%;
  margin-right: 6px; vertical-align: middle; }

.dump-tiles { display: flex; gap: 10px; margin: 4px 0 12px; }
.dump-tile { flex: 1; border: 1px solid var(--line); border-radius: 4px;
  background: var(--bg-raise); padding: 8px 12px; }
.dump-tile .v { display: block; font-size: 20px; font-family: var(--mono); color: var(--fg); }
.dump-tile .n { display: block; font-size: 11px; color: var(--fg-faint); margin-top: 2px; }
.dump-tile.up .v { color: var(--danger); }
.dump-tile.down .v { color: var(--ok); }
.dump-tile.warn .v { color: var(--warn); }
`,
      }}
    />
  )
}
