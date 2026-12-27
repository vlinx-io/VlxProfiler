import { Fragment, useMemo, useState } from 'react'
import { api } from '../api/client'
import type {
  ProbeControlObject,
  ProbeEvent,
  ProbeGroup,
  ProbeSplit,
  ProbeSplitChild,
  TelemetryChannel,
} from '../api/types'
import ControlObjectTimeline from '../components/ControlObjectTimeline'
import TimeSeriesChart from '../components/TimeSeriesChart'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryPatch, useQueryState } from '../hooks/useQueryState'
import { formatCount, formatNanos, formatPercent, shortenMethod } from '../utils/format'
import { buildTreeIndex, flattenVisible, node as treeNode } from '../utils/tree'

const VIEW_OPTIONS = [
  { value: 'splits', label: 'By Endpoint' },
  { value: 'tree', label: 'Endpoint Call Tree' },
  { value: 'hotspots', label: 'By Description' },
  { value: 'events', label: 'Events' },
  { value: 'telemetry', label: 'Telemetry' },
  { value: 'controls', label: 'Control Objects' },
]

/** Display mode for Control Objects: table or timeline. */
const CONTROL_SHAPE_OPTIONS = [
  { value: 'table', label: 'Table' },
  { value: 'timeline', label: 'Timeline' },
]

// Number of time-series buckets; 240 points resolves spikes cleanly without crowding the axis.
const TELEMETRY_BUCKETS = 240

const CONTROL_SORT_OPTIONS = [
  { value: 'alive', label: 'Longest Alive' },
  { value: 'open', label: 'Open Time' },
]

const SPLIT_SORT_OPTIONS = [
  { value: 'total', label: 'Total Time' },
  { value: 'count', label: 'Count' },
  { value: 'avg', label: 'Average Time' },
  { value: 'max', label: 'Max Single' },
]

const GROUP_SORT_OPTIONS = [
  { value: 'total', label: 'Total Time' },
  { value: 'count', label: 'Count' },
  { value: 'avg', label: 'Average Time' },
  { value: 'max', label: 'Max Single' },
]

const EVENT_SORT_OPTIONS = [
  { value: 'time', label: 'Time' },
  { value: 'duration', label: 'Duration' },
]

/**
 * Probes view.
 *
 * Probes answer "which SQL or I/O call took the time", whereas CPU views answer "which method
 * burned CPU". The two are complementary: a query waiting on the database barely appears in
 * CPU sampling because the thread is not burning CPU while waiting.
 */
export default function ProbesPage() {
  const s = useSession()
  const [view, setView] = useQueryState('view', 'splits')
  // Selected endpoint split filter (empty means all). Kept in URL for refresh and sharing.
  const [split, setSplit] = useQueryState('split', '')
  // Double-clicking updates two query params atomically; see useQueryPatch.
  const patchQuery = useQueryPatch()
  const [probe, setProbe] = useQueryState('probe', 'all')
  const [sort, setSort] = useQueryState('sort', 'total')
  const [keyword, setKeyword] = useQueryState('q', '')
  // Selected event ID in URL so the detail pane persists across refreshes.
  const [selected, setSelected] = useQueryState('event', '')
  // Filter to unclosed control objects by default so leaks are not buried under normal traffic.
  const [leakedOnly, setLeakedOnly] = useQueryState('leaked', 'true')
  // Control Objects display mode (table or timeline), persisted in URL.
  const [controlShape, setControlShape] = useQueryState('shape', 'table')
  // Expanded endpoints in the Endpoint Call Tree view.
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set())

  const probeId = probe === 'all' ? undefined : Number(probe)

  const probes = useAsync(() => api.probes(s.id), [s.id])
  const splits = useAsync(
    () =>
      view === 'splits' || view === 'tree'
        ? api.probeSplits(s.id, { sort, children: view === 'tree' })
        : Promise.resolve(null),
    [s.id, view, sort],
  )
  const groups = useAsync(
    () =>
      view === 'hotspots'
        ? api.probeHotspots(s.id, { probe: probeId, sort, split })
        : Promise.resolve(null),
    [s.id, view, probe, sort, split],
  )
  const events = useAsync(
    () =>
      view === 'events'
        ? api.probeEvents(s.id, { probe: probeId, sort, q: keyword, split, limit: 5000 })
        : Promise.resolve(null),
    [s.id, view, probe, sort, keyword, split],
  )
  const controls = useAsync(
    () =>
      view === 'controls'
        ? api.probeControls(s.id, { leaked: leakedOnly === 'true', sort })
        : Promise.resolve(null),
    [s.id, view, leakedOnly, sort],
  )
  const detail = useAsync(
    () => (selected === '' ? Promise.resolve(null) : api.probeEvent(s.id, Number(selected))),
    [s.id, selected],
  )
  const telemetry = useAsync(
    () =>
      view === 'telemetry'
        ? api.probeTelemetry(s.id, { probe: probeId, split, buckets: TELEMETRY_BUCKETS })
        : Promise.resolve(null),
    [s.id, view, probe, split],
  )
  // Aggregate all events in the selected group into an inverted backtrace tree so all call sites
  // issuing a statement are visible, not just the single slowest invocation.
  const backtrace = useAsync(
    () =>
      view === 'hotspots' && detail.data
        ? api.probeBacktrace(s.id, detail.data.payload, { probe: probeId, split })
        : Promise.resolve(null),
    [s.id, view, detail.data?.payload, probe, split],
  )

  /**
   * Two time-series channels: events/sec and average duration.
   *
   * Converts equal-width backend buckets into [timestamp, value] pairs for TimeSeriesChart,
   * anchored at each bucket's left edge so the first point starts at t = 0.
   */
  const telemetryChannels = useMemo((): TelemetryChannel[] => {
    const t = telemetry.data
    if (!t) return []
    const at = (values: number[]): [number, number][] =>
      values.map((v, i) => [i * t.bucketNanos, v])
    return [
      { id: 0, name: 'Events / sec', unit: 'count', points: at(t.eventsPerSecond) },
      { id: 1, name: 'Average Duration', unit: 'nanos', points: at(t.avgNanos) },
    ]
  }, [telemetry.data])

  // Backtrace trees are shallow enough to expand and flatten eagerly without virtualization.
  const backtraceRows = useMemo(() => {
    if (!backtrace.data || backtrace.data.nodes.length === 0) return null
    const idx = buildTreeIndex(backtrace.data)
    const all = new Set<number>()
    for (let i = 0; i < idx.count; i++) all.add(i)
    return { idx, rows: flattenVisible(idx, all) }
  }, [backtrace.data])

  /**
   * Rows for the Endpoint Call Tree: endpoints first, followed by the "outside any endpoint"
   * fallback bucket at the bottom so it does not skew the endpoint count or sort order.
   */
  const treeRows = useMemo(() => {
    const data = splits.data
    if (!data) return []
    const out: { key: string; name: string; depth: number; row: ProbeSplit | ProbeSplitChild }[] = []
    const push = (name: string, row: ProbeSplit | ProbeSplitChild, children?: ProbeSplitChild[]) => {
      out.push({ key: name, name, depth: 0, row })
      if (expanded.has(name)) {
        for (const child of children ?? []) {
          out.push({ key: `${name}\u0000${child.name}`, name: child.name, depth: 1, row: child })
        }
      }
    }
    for (const split of data.splits) push(split.name, split, split.children)
    if (data.outside.name && data.outside.count > 0) {
      // The fallback node has no request duration of its own; its metrics are the sum of its child calls.
      push(data.outside.name, {
        name: data.outside.name,
        probeId: -1,
        probeName: '',
        count: data.outside.count,
        totalNanos: data.outside.totalNanos,
        avgNanos: Math.round(data.outside.totalNanos / Math.max(1, data.outside.count)),
        maxNanos: 0,
        threwCount: 0,
        nestedCount: data.outside.count,
        nestedNanos: data.outside.totalNanos,
      } as ProbeSplit, data.outside.children)
    }
    return out
  }, [splits.data, expanded])

  const probeOptions = useMemo(
    () => [
      { value: 'all', label: 'All Probes' },
      ...(probes.data?.probes ?? []).map((p) => ({ value: String(p.id), label: p.displayName })),
    ],
    [probes.data],
  )

  const splitRows = splits.data?.splits ?? []
  const maxSplitTotal = useMemo(
    () => splitRows.reduce((m, x) => Math.max(m, x.totalNanos), 1),
    [splitRows],
  )
  const groupRows = groups.data?.groups ?? []
  const eventRows = events.data?.events ?? []
  const maxGroupTotal = useMemo(
    () => groupRows.reduce((m, g) => Math.max(m, g.totalNanos), 1),
    [groupRows],
  )
  const maxEventDur = useMemo(
    () => eventRows.reduce((m, e) => Math.max(m, e.durationNanos), 1),
    [eventRows],
  )

  const controlRows = controls.data?.objects ?? []
  const maxAlive = useMemo(
    () => controlRows.reduce((m, x) => Math.max(m, x.aliveNanos), 1),
    [controlRows],
  )

  const controlColumns: Column<ProbeControlObject>[] = useMemo(
    () => [
      {
        key: 'alive',
        title: 'Lifetime',
        width: 150,
        align: 'right',
        render: (x) => formatNanos(x.aliveNanos),
        bar: (x) => x.aliveNanos / maxAlive,
      },
      { key: 'open', title: 'Opened At', width: 100, align: 'right', render: (x) => formatNanos(x.openNanos) },
      {
        key: 'state',
        title: 'State',
        width: 90,
        render: (x) =>
          x.leaked ? <span className="chip danger">Unclosed</span> : <span className="dim">Closed</span>,
      },
      { key: 'thread', title: 'Thread', width: 150, render: (x) => x.threadName || `#${x.threadId}` },
      {
        key: 'openat',
        title: 'Opened At Method',
        width: 220,
        render: (x) => <span title={x.openStackTop}>{shortenMethod(x.openStackTop)}</span>,
      },
      { key: 'name', title: 'Connection', render: (x) => <span title={x.name}>{x.name}</span> },
    ],
    [maxAlive],
  )

  const splitColumns: Column<ProbeSplit>[] = useMemo(
    () => [
      {
        key: 'total',
        title: 'Total Time',
        width: 150,
        align: 'right',
        render: (x) => formatNanos(x.totalNanos),
        bar: (x) => x.totalNanos / maxSplitTotal,
      },
      { key: 'count', title: 'Count', width: 80, align: 'right', render: (x) => formatCount(x.count) },
      { key: 'avg', title: 'Avg', width: 90, align: 'right', render: (x) => formatNanos(x.avgNanos) },
      { key: 'max', title: 'Max', width: 90, align: 'right', render: (x) => formatNanos(x.maxNanos) },
      {
        key: 'nested',
        title: 'Nested Time',
        width: 130,
        align: 'right',
        // Shows how much of the endpoint duration was spent in downstream probe calls vs other work.
        render: (x) =>
          x.nestedCount > 0 ? (
            <span title={`${formatCount(x.nestedCount)} nested calls`}>
              {formatNanos(x.nestedNanos)}
              <span className="dim">
                {' '}
                {Math.round((x.nestedNanos / Math.max(1, x.totalNanos)) * 100)}%
              </span>
            </span>
          ) : (
            ''
          ),
      },
      {
        key: 'threw',
        title: 'Exceptions',
        width: 76,
        align: 'right',
        render: (x) => (x.threwCount > 0 ? formatCount(x.threwCount) : ''),
      },
      { key: 'name', title: 'Endpoint', render: (x) => <span title={x.name}>{x.name}</span> },
    ],
    [maxSplitTotal],
  )

  const groupColumns: Column<ProbeGroup>[] = useMemo(
    () => [
      {
        key: 'total',
        title: 'Total Time',
        width: 150,
        align: 'right',
        render: (g) => formatNanos(g.totalNanos),
        bar: (g) => g.totalNanos / maxGroupTotal,
      },
      { key: 'count', title: 'Count', width: 80, align: 'right', render: (g) => formatCount(g.count) },
      { key: 'avg', title: 'Avg', width: 90, align: 'right', render: (g) => formatNanos(g.avgNanos) },
      { key: 'max', title: 'Max', width: 90, align: 'right', render: (g) => formatNanos(g.maxNanos) },
      {
        key: 'threw',
        title: 'Exceptions',
        width: 76,
        align: 'right',
        // Leave blank when zero so rows with actual exceptions stand out visually.
        render: (g) => (g.threwCount > 0 ? formatCount(g.threwCount) : ''),
      },
      {
        key: 'payload',
        title: 'Description',
        render: (g) => <span title={g.payload}>{g.payload}</span>,
      },
    ],
    [maxGroupTotal],
  )

  const eventColumns: Column<ProbeEvent>[] = useMemo(
    () => [
      { key: 'time', title: 'Time', width: 92, align: 'right', render: (e) => formatNanos(e.timeNanos) },
      {
        key: 'dur',
        title: 'Duration',
        width: 150,
        align: 'right',
        render: (e) => formatNanos(e.durationNanos),
        bar: (e) => e.durationNanos / maxEventDur,
      },
      { key: 'kind', title: 'Type', width: 72, render: (e) => e.eventTypeName },
      { key: 'thread', title: 'Thread', width: 150, render: (e) => e.threadName || `#${e.threadId}` },
      {
        key: 'threw',
        title: 'Result',
        width: 72,
        render: (e) => (e.threw ? <span className="chip danger">Threw</span> : ''),
      },
      { key: 'payload', title: 'Description', render: (e) => <span title={e.payload}>{e.payload}</span> },
    ],
    [maxEventDur],
  )

  const sortOptions =
    view === 'splits' || view === 'tree'
      ? SPLIT_SORT_OPTIONS
      : view === 'hotspots'
        ? GROUP_SORT_OPTIONS
        : view === 'controls'
          ? CONTROL_SORT_OPTIONS
          : EVENT_SORT_OPTIONS
  const effectiveSort = sortOptions.some((o) => o.value === sort) ? sort : sortOptions[0].value

  const stackDepth = probes.data?.stackDepth ?? 0
  const selectedControl = useMemo(
    () => (selected === '' ? undefined : controlRows.find((x) => x.id === Number(selected))),
    [controlRows, selected],
  )

  return (
    <div className="page">
      <PageHead
        title="Probes"
        note={
          (view === 'splits' || view === 'tree') && splits.data
            ? `${formatCount(splits.data.splitCount)} endpoints`
            : view === 'telemetry' && telemetry.data
              ? `Bucket width ${formatNanos(telemetry.data.bucketNanos)}`
            : view === 'controls' && controls.data
              ? `${formatCount(controls.data.total)} control objects, ${formatCount(controls.data.leakedCount)} unclosed`
            : view === 'hotspots' && groups.data
              ? `${formatCount(groups.data.groupCount)} groups, total ${formatNanos(groups.data.totalNanos)}`
              : events.data
                ? `${formatCount(events.data.total)} events`
                : undefined
        }
      />

      <div className="toolbar">
        <Field label="View">
          <Select value={view} onChange={setView} options={VIEW_OPTIONS} />
        </Field>
        <Field label="Probe">
          <Select value={probe} onChange={setProbe} options={probeOptions} />
        </Field>
        {/* Telemetry is plotted strictly by time, so hide the sort selector there. */}
        {view !== 'telemetry' && (
          <Field label="Sort">
            <Select value={effectiveSort} onChange={setSort} options={sortOptions} />
          </Field>
        )}
        {split !== '' && view !== 'splits' && view !== 'tree' && (
          // Show the active endpoint filter prominently so narrowed totals are not mistaken for missing data.
          <Field label="Endpoint">
            <span className="chip">
              {split}
              <button className="btn ghost" style={{ marginLeft: 6 }} onClick={() => setSplit('')}>
                ×
              </button>
            </span>
          </Field>
        )}
        {view === 'controls' && (
          <>
            <Field label="Unclosed Only">
              <Select
                value={leakedOnly}
                onChange={setLeakedOnly}
                options={[
                  { value: 'true', label: 'Yes' },
                  { value: 'false', label: 'All' },
                ]}
              />
            </Field>
            <Field label="Display">
              <Select
                value={controlShape}
                onChange={setControlShape}
                options={CONTROL_SHAPE_OPTIONS}
              />
            </Field>
          </>
        )}
        {view === 'tree' && (
          <Field label="Expand">
            <button
              className="btn ghost"
              onClick={() =>
                setExpanded(
                  expanded.size > 0
                    ? new Set()
                    : new Set((splits.data?.splits ?? []).map((x) => x.name).concat(
                        splits.data?.outside.name ? [splits.data.outside.name] : [],
                      )),
                )
              }
            >
              {expanded.size > 0 ? 'Collapse All' : 'Expand All'}
            </button>
          </Field>
        )}
        {view === 'events' && (
          <Field label="Description Contains">
            <input
              type="search"
              value={keyword}
              placeholder="e.g. select"
              style={{ width: 220 }}
              onChange={(e) => setKeyword(e.target.value)}
            />
          </Field>
        )}
      </div>

      <StateView loading={probes.loading} error={probes.error} />
      {probes.data && probes.data.total === 0 && view !== 'controls' && (
        <div className="notice">
          No probe events in this snapshot. To record probe data, pass{' '}
          <code>-javaagent:vlx-agent.jar=probes=jdbc</code> alongside <code>-agentpath</code>.
        </div>
      )}

      {probes.data && (probes.data.total > 0 || view === 'controls') && (
        <div className="split probe-panels">
          <div className="left">
            {view === 'controls' ? (
              <>
                <StateView loading={controls.loading} error={controls.error} />
                {controls.data && controls.data.total === 0 ? (
                  <div className="notice">
                    No control objects in this snapshot. The JDBC probe tracks connection open/close lifecycles;
                    enable it with <code>-javaagent:vlx-agent.jar=probes=jdbc</code>.
                  </div>
                ) : controls.data && controls.data.leakedCount === 0 && leakedOnly === 'true' ? (
                  <div className="notice">
                    All {formatCount(controls.data.total)} connections were closed before recording ended; no leaks detected.
                  </div>
                ) : controlShape === 'timeline' ? (
                  // Timeline makes concurrency patterns obvious (repeated pool churn vs a single connection held open).
                  <ControlObjectTimeline
                    objects={controlRows}
                    durationNanos={s.durationNanos}
                    selected={selected}
                    onSelect={setSelected}
                  />
                ) : (
                  <VirtualTable
                    rows={controlRows}
                    columns={controlColumns}
                    rowKey={(x) => x.id}
                    selectedKey={selected === '' ? undefined : Number(selected)}
                    onSelect={(x) => setSelected(String(x.id))}
                  />
                )}
              </>
            ) : view === 'splits' ? (
              <>
                <StateView loading={splits.loading} error={splits.error} />
                {splits.data && !splits.data.hasSplits ? (
                  <div className="notice">
                    This snapshot has no endpoint split data. Enable the HTTP probe as well to group by endpoint:{' '}
                    <code>-javaagent:vlx-agent.jar=probes=jdbc:http</code>.
                  </div>
                ) : (
                  <VirtualTable
                    rows={splitRows}
                    columns={splitColumns}
                    rowKey={(x) => x.name}
                    selectedKey={split === '' ? undefined : split}
                    onSelect={(x) => setSplit(x.name)}
                    onActivate={(x) => patchQuery({ split: x.name, view: 'hotspots' })}
                    footer={
                      splits.data && splits.data.outside.count > 0 ? (
                        <span className="faint">
                          {formatCount(splits.data.outside.count)} additional calls occurred outside any endpoint, totaling{' '}
                          {formatNanos(splits.data.outside.totalNanos)} (e.g. startup, migrations, or scheduled jobs)
                        </span>
                      ) : undefined
                    }
                  />
                )}
              </>
            ) : view === 'tree' ? (
              <>
                <StateView loading={splits.loading} error={splits.error} />
                {splits.data && !splits.data.hasSplits ? (
                  <div className="notice">
                    This snapshot has no endpoint split data, so all calls appear under one fallback group.
                    Enable the HTTP probe to group by endpoint:{' '}
                    <code>-javaagent:vlx-agent.jar=probes=jdbc:http</code>.
                  </div>
                ) : null}
                {splits.data && (
                  <div className="ptree-scroll">
                  <table className="tbl ptree">
                    <thead>
                      <tr>
                        <th>Endpoint / Nested Calls</th>
                        <th className="num" style={{ width: 110 }}>
                          Count
                        </th>
                        <th className="num" style={{ width: 110 }}>
                          Time
                        </th>
                        <th className="num" style={{ width: 100 }}>
                          Avg
                        </th>
                        <th className="num" style={{ width: 130 }}>
                          Nested Time
                        </th>
                      </tr>
                    </thead>
                    <tbody>
                      {treeRows.map((r) => {
                        const isSplit = r.depth === 0
                        const split = r.row as ProbeSplit
                        const open = expanded.has(r.name)
                        const hasChildren = isSplit && (split.children?.length ?? 0) > 0
                        return (
                          <Fragment key={r.key}>
                            <tr
                              className={isSplit ? undefined : 'ptree-child'}
                              style={{ cursor: hasChildren ? 'pointer' : undefined }}
                              onClick={() => {
                                if (!hasChildren) return
                                const next = new Set(expanded)
                                if (open) next.delete(r.name)
                                else next.add(r.name)
                                setExpanded(next)
                              }}
                            >
                              <td
                                title={r.name}
                                style={{ paddingLeft: 8 + r.depth * 20 }}
                              >
                                {isSplit && (
                                  <span className="faint">{hasChildren ? (open ? '▼ ' : '▶ ') : '  '}</span>
                                )}
                                {r.name}
                              </td>
                              <td className="num">{formatCount(r.row.count)}</td>
                              <td className="num">{formatNanos(r.row.totalNanos)}</td>
                              <td className="num dim">{formatNanos(r.row.avgNanos)}</td>
                              <td className="num dim">
                                {/* Leave blank for child rows rather than showing a misleading zero. */}
                                {isSplit && split.nestedCount > 0
                                  ? `${formatNanos(split.nestedNanos)} ${Math.round(
                                      (split.nestedNanos / Math.max(1, split.totalNanos)) * 100,
                                    )}%`
                                  : ''}
                              </td>
                            </tr>
                            {isSplit && open && split.childrenTruncated && (
                              <tr className="ptree-child">
                                <td colSpan={5} className="faint" style={{ paddingLeft: 28 }}>
                                  Too many nested calls under this endpoint; only the slowest groups are shown,
                                  so their sum is less than the endpoint's total nested time.
                                </td>
                              </tr>
                            )}
                          </Fragment>
                        )
                      })}
                    </tbody>
                  </table>
                  </div>
                )}
                {splits.data && (
                  <div className="faint" style={{ marginTop: 6 }}>
                    An endpoint row's Time is the <b>request's own duration</b>, not the sum of its child calls—requests
                    also spend time in serialization, rendering, and locking. Compare Time and Nested Time to see
                    whether database calls dominate.
                  </div>
                )}
              </>
            ) : view === 'telemetry' ? (
              <>
                <StateView loading={telemetry.loading} error={telemetry.error} />
                {/* Grouped averages smooth over spikes; the time-series chart reveals whether latency is constant or bursty. */}
                <div className="faint" style={{ marginBottom: 6 }}>
                  {split === '' ? 'All endpoints' : `Endpoint: ${split}`} ·{' '}
                  {probe === 'all' ? 'All probes' : probeOptions.find((o) => o.value === probe)?.label}.
                  Events/sec is normalized per second rather than raw count per bucket, since bucket width scales with recording duration.
                </div>
                {telemetry.data && (
                  <TimeSeriesChart
                    channels={telemetryChannels}
                    durationNanos={s.durationNanos}
                    height={420}
                  />
                )}
              </>
            ) : view === 'hotspots' ? (
              <>
                <StateView loading={groups.loading} error={groups.error} />
                <VirtualTable
                  rows={groupRows}
                  columns={groupColumns}
                  rowKey={(g) => g.payload}
                  selectedKey={detail.data ? detail.data.payload : undefined}
                  onSelect={(g) => setSelected(String(g.sampleEventId))}
                />
              </>
            ) : (
              <>
                <StateView loading={events.loading} error={events.error} />
                <VirtualTable
                  rows={eventRows}
                  columns={eventColumns}
                  rowKey={(e) => e.id}
                  selectedKey={selected === '' ? undefined : Number(selected)}
                  onSelect={(e) => setSelected(String(e.id))}
                />
              </>
            )}
          </div>

          <div className="right">
            <div className="section-title" style={{ marginTop: 0 }}>
              Probes
            </div>
            <table className="tbl">
              <tbody>
                {(probes.data?.probes ?? []).map((p) => (
                  <tr
                    key={p.id}
                    className={probe === String(p.id) ? 'selected' : undefined}
                    style={{ cursor: 'pointer' }}
                    onClick={() => setProbe(probe === String(p.id) ? 'all' : String(p.id))}
                  >
                    <td>
                      {p.displayName}
                      {/* Mark custom probes clearly so user-defined extractors are distinguished from built-in ones. */}
                      {p.custom && (
                        <span className="faint" title="User-defined custom probe">
                          {' '}Custom
                        </span>
                      )}
                    </td>
                    <td style={{ textAlign: 'right' }}>{formatCount(p.eventCount)}</td>
                    <td style={{ textAlign: 'right' }}>{formatNanos(p.totalNanos)}</td>
                  </tr>
                ))}
              </tbody>
            </table>

            {/* Self-check for custom probes: report measured overhead of resolving payload descriptions. */}
            {(probes.data?.probes ?? []).some((p) => p.custom && p.resolveCalls > 0) && (
              <>
                <div className="section-title">Custom Probe Payload Resolution Overhead</div>
                <table className="tbl">
                  <tbody>
                    {(probes.data?.probes ?? [])
                      .filter((p) => p.custom && p.resolveCalls > 0)
                      .map((p) => (
                        <tr key={p.id}>
                          <td>{p.displayName}</td>
                          <td style={{ textAlign: 'right' }}>
                            avg {formatNanos(Math.round(p.resolveNanos / p.resolveCalls))}
                          </td>
                          <td style={{ textAlign: 'right' }}>
                            {((p.resolveNanos / Math.max(1, p.totalNanos)) * 100).toFixed(1)}%
                          </td>
                        </tr>
                      ))}
                  </tbody>
                </table>
                {(probes.data?.probes ?? []).some((p) => p.resolveFailures > 0) && (
                  <div className="notice">
                    Some descriptions could not be resolved:{' '}
                    {(probes.data?.probes ?? [])
                      .filter((p) => p.resolveFailures > 0)
                      .map((p) => `${p.displayName} (${formatCount(p.resolveFailures)})`)
                      .join(', ')}
                    . Those events have empty descriptions; check the agent log from recording time for which getter step failed.
                  </div>
                )}
              </>
            )}

            {view === 'controls' && selectedControl && (
              <>
                <div className="section-title">Selected Connection</div>
                <dl className="kv">
                  <dt>Connection</dt>
                  <dd>{selectedControl.name}</dd>
                  <dt>State</dt>
                  <dd>{selectedControl.leaked ? 'Still open at end of recording' : 'Closed'}</dd>
                  <dt>Lifetime</dt>
                  <dd>{formatNanos(selectedControl.aliveNanos)}</dd>
                  <dt>Thread</dt>
                  <dd>{selectedControl.threadName || `#${selectedControl.threadId}`}</dd>
                </dl>
                <div className="section-title">Opened Stack</div>
                <ol className="stack">
                  {selectedControl.openStack.map((f, i) => (
                    <li key={i} title={`${f.className}.${f.methodName}${f.signature}`}>
                      {shortenMethod(`${f.className}.${f.methodName}`)}
                      {f.sourceFile ? <span className="dim"> {f.sourceFile}</span> : null}
                    </li>
                  ))}
                </ol>
              </>
            )}
            {view !== 'controls' && <div className="section-title">Selected Call</div>}
            {view === 'controls' ? null : selected === '' ? (
              <div className="faint">
                {view === 'hotspots' ? 'Select a row to inspect the stack trace of its slowest call' : 'Select a row to inspect its stack trace'}
              </div>
            ) : detail.loading ? (
              <div className="faint">Loading stack trace…</div>
            ) : detail.error ? (
              <div className="notice">{detail.error}</div>
            ) : detail.data ? (
              <>
                <dl className="kv">
                  <dt>Probe</dt>
                  <dd>
                    {detail.data.probeName} · {detail.data.eventTypeName}
                  </dd>
                  <dt>Duration</dt>
                  <dd>{formatNanos(detail.data.durationNanos)}</dd>
                  <dt>Time</dt>
                  <dd>{formatNanos(detail.data.timeNanos)}</dd>
                  <dt>Thread</dt>
                  <dd>{detail.data.threadName || `#${detail.data.threadId}`}</dd>
                  <dt>Result</dt>
                  <dd>{detail.data.threw ? 'Threw exception' : 'Returned normally'}</dd>
                </dl>
                <div className="section-title">Statement Template</div>
                <pre className="payload">{detail.data.payload || '(No description)'}</pre>
                {detail.data.sampleText && detail.data.sampleText !== detail.data.payload && (
                  <>
                    {/* The template shows which statement shape is slow; the sample shows a concrete example with actual values. */}
                    <div className="section-title">Sample Instance</div>
                    <pre className="payload sample">{detail.data.sampleText}</pre>
                  </>
                )}
                <div className="section-title">Stack Trace</div>
                {detail.data.hasStack ? (
                  <ol className="stack">
                    {detail.data.stack.map((f, i) => (
                      <li key={i} title={`${f.className}.${f.methodName}${f.signature}`}>
                        {shortenMethod(`${f.className}.${f.methodName}`)}
                        {f.sourceFile ? <span className="dim"> {f.sourceFile}</span> : null}
                      </li>
                    ))}
                  </ol>
                ) : (
                  <div className="faint">
                    No stack trace recorded for this event.{' '}
                    {stackDepth === 0
                      ? 'Recording ran with probestack=0, so no frames were captured.'
                      : 'Stack capture did not succeed at this point.'}
                  </div>
                )}

                {/* Merge all events in this group by call stack to reveal every caller issuing the statement. */}
                {view === 'hotspots' && (
                  <>
                    <div className="section-title">Callers</div>
                    {backtrace.loading ? (
                      <div className="faint">Aggregating backtraces…</div>
                    ) : backtrace.error ? (
                      <div className="notice">{backtrace.error}</div>
                    ) : backtraceRows && backtrace.data ? (
                      <>
                        <div className="faint" style={{ marginBottom: 4 }}>
                          {formatCount(backtrace.data.eventCount)} calls in this group merged by call stack
                          (deeper rows are closer to the call origin)
                        </div>
                        {Array.from({ length: backtraceRows.rows.count }).map((_, i) => {
                          const id = backtraceRows.rows.ids[i]
                          const n = treeNode(backtraceRows.idx, id)
                          if (!n) return null
                          const depth = backtraceRows.rows.depths[i]
                          return (
                            <div
                              key={id}
                              style={{
                                paddingLeft: depth * 14,
                                fontFamily: 'var(--mono)',
                                fontSize: 12,
                                lineHeight: '19px',
                              }}
                              title={n.name}
                            >
                              <span className="dim">
                                {formatPercent(n.total, backtraceRows.idx.totalWeight)}
                              </span>{' '}
                              <span>{shortenMethod(n.name)}</span>{' '}
                              <span className="faint">
                                {formatNanos(n.total)} · {formatCount(n.count)} calls
                              </span>
                            </div>
                          )
                        })}
                        {backtrace.data.noStackCount > 0 && (
                          // Note omitted calls so users do not wonder why tree totals are lower than the table count.
                          <div className="faint" style={{ marginTop: 4 }}>
                            {formatCount(backtrace.data.noStackCount)} additional calls had no recorded stack
                            and are omitted from this tree.
                          </div>
                        )}
                      </>
                    ) : (
                      <div className="faint">
                        None of the events in this group have a recorded stack trace.
                        {backtrace.data && backtrace.data.stackDepth === 0
                          ? ' Recording ran with probestack=0, so no frames were captured.'
                          : ''}
                      </div>
                    )}
                  </>
                )}
              </>
            ) : null}
          </div>
        </div>
      )}
    </div>
  )
}
