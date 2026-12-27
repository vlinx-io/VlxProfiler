import { Fragment } from 'react'
import { Link } from 'react-router-dom'
import type { AvailableKey } from '../api/types'
import { useSession } from '../components/SessionShell'
import { PageHead } from '../components/common'
import { formatCount, formatNanos, formatTimestamp } from '../utils/format'

const COUNT_LABELS: Record<string, string> = {
  cpuSamples: 'CPU Samples',
  allocSamples: 'Allocation Samples',
  heapObjects: 'Heap Objects',
  threads: 'Threads',
  monitorEvents: 'Monitor Events',
}

const ENTRIES: { to: string; title: string; desc: string; need: AvailableKey }[] = [
  { to: 'telemetry', title: 'Telemetries', desc: 'Heap usage, thread count, and CPU load over time', need: 'telemetry' },
  { to: 'cpu/tree', title: 'CPU Call Tree', desc: 'See where CPU time is spent along call paths', need: 'cpu' },
  { to: 'cpu/hotspots', title: 'Hot Spots', desc: 'Methods with the highest self time and their callers', need: 'cpu' },
  { to: 'cpu/flame', title: 'Flame Graph', desc: 'Spot the widest call paths at a glance', need: 'cpu' },
  { to: 'memory/tree', title: 'Allocation Call Tree', desc: 'Trace where memory allocations occur by call path', need: 'alloc' },
  { to: 'memory/hotspots', title: 'Allocation Hot Spots', desc: 'Methods allocating the most bytes', need: 'alloc' },
  { to: 'heap/classes', title: 'Class Histogram', desc: 'Instance counts and memory usage per class', need: 'heap' },
  { to: 'heap/dominators', title: 'Biggest Objects', desc: 'Dominator tree sorted by retained size', need: 'heap' },
  { to: 'inspections', title: 'Inspections', desc: 'Run built-in heap checks to highlight wasted memory', need: 'heap' },
  { to: 'threads', title: 'Threads', desc: 'Thread list and state timeline', need: 'threads' },
  { to: 'monitors', title: 'Monitors', desc: 'Lock contention events and statistics', need: 'monitors' },
]

export default function OverviewPage() {
  const s = useSession()
  const metaKeys = Object.keys(s.meta)

  return (
    <div className="page">
      <PageHead title="Session Overview" note={s.path} />
      <div className="page-scroll">
        <div className="cards">
          <div className="card">
            <div className="stat">{formatNanos(s.durationNanos)}</div>
            <div className="stat-label">Recording Duration</div>
          </div>
          {Object.entries(s.counts).map(([k, v]) => (
            <div className="card" key={k}>
              <div className="stat">{formatCount(v)}</div>
              <div className="stat-label">{COUNT_LABELS[k] ?? k}</div>
            </div>
          ))}
        </div>

        <div className="section-title">Views</div>
        <div className="cards">
          {ENTRIES.map((e) => {
            const ok = s.available[e.need]
            const card = (
              <div className={`card link${ok ? '' : ' disabled'}`} key={e.to}>
                <h3>{e.title}</h3>
                <div className="faint" style={{ fontSize: 12 }}>
                  {ok ? e.desc : 'Not available in this snapshot'}
                </div>
              </div>
            )
            return ok ? (
              <Link key={e.to} to={`/s/${s.id}/${e.to}`} style={{ color: 'inherit' }}>
                {card}
              </Link>
            ) : (
              card
            )
          })}
        </div>

        <div className="section-title">Snapshot Info</div>
        <div className="card">
          <dl className="kv">
            <dt>File</dt>
            <dd>{s.path}</dd>
            <dt>Created</dt>
            <dd>{formatTimestamp(s.createdAt)}</dd>
            {metaKeys.map((k) => (
              <Fragment key={k}>
                <dt>{k}</dt>
                <dd>{s.meta[k]}</dd>
              </Fragment>
            ))}
          </dl>
        </div>
      </div>
    </div>
  )
}
