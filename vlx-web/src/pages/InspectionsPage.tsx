import { useMemo } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import type { InspectionFinding, InspectionReport } from '../api/types'
import { PageHead, StateView } from '../components/common'
import { useSession } from '../components/SessionShell'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatBytes, formatCount } from '../utils/format'

/**
 * Inspections: run a predefined suite of heap checks that surface likely waste directly.
 *
 * Complements Heap Walker. Heap Walker answers "who retains instances of class X" once
 * you already have a suspect class; Inspections proactively finds candidates without
 * guessing. Each finding includes a "Walk Objects" button that opens that exact object
 * set in Heap Walker.
 *
 * The left list ranks checks by potential savings; the right pane shows findings for the
 * selected check. The active check is persisted in `?check=` for reload and sharing.
 */
export default function InspectionsPage() {
  const s = useSession()
  const [check, setCheck] = useQueryState('check', '')
  const { data, loading, error, elapsedMs } = useAsync(() => api.inspections(s.id), [s.id])

  const reports = data?.inspections ?? []
  // Fall back to the first report if the URL check ID is absent (e.g. after switching snapshots)
  const current = useMemo(
    () => reports.find((r) => r.id === check) ?? reports[0],
    [reports, check],
  )

  const note = data
    ? `${reports.length} inspections, potential savings ${formatBytes(data.totalSavings)} · fetch ${elapsedMs.toFixed(0)}ms`
    : undefined

  return (
    <div className="page">
      <PageHead title="Inspections" note={note}>
        <Link className="btn ghost" to={`/s/${s.id}/heap/classes`}>
          Class Histogram
        </Link>
        <Link className="btn ghost" to={`/s/${s.id}/heap/walker`}>
          Heap Walker
        </Link>
      </PageHead>

      <StateView loading={loading} error={error} />

      {data && !data.heapPrimitives && (
        <div className="notice">
          Primitive field values were not captured in this snapshot, so Duplicate Strings and Empty
          Collections inspections cannot run. Re-capture with <code>heap.primitives=true</code> in
          the agent options.
        </div>
      )}

      {data && (
        <div className="insp-split">
          <CheckList reports={reports} current={current?.id} onPick={setCheck} />
          {current ? <Findings report={current} sessionId={s.id} /> : null}
        </div>
      )}
    </div>
  )
}

/** Left pane: inspection list with potential memory savings. */
function CheckList({
  reports,
  current,
  onPick,
}: {
  reports: InspectionReport[]
  current?: string
  onPick: (id: string) => void
}) {
  const max = Math.max(1, ...reports.map((r) => r.savings))
  return (
    <div className="insp-list">
      {reports.map((r) => (
        <button
          key={r.id}
          className={`insp-item${r.id === current ? ' active' : ''}${r.available ? '' : ' disabled'}`}
          title={r.available ? r.summary : r.unavailableReason}
          onClick={() => onPick(r.id)}
        >
          <span className="insp-name">{r.title}</span>
          {r.available ? (
            <>
              <span className="insp-savings">{formatBytes(r.savings)}</span>
              <span className="insp-bar">
                <span className="insp-barfill" style={{ width: `${(r.savings / max) * 100}%` }} />
              </span>
              <span className="insp-count dim">
                {r.findingCount > 0
                  ? `${formatCount(r.findingCount)} ${r.findingCount === 1 ? 'finding' : 'findings'}`
                  : 'No issues found'}
              </span>
            </>
          ) : (
            <span className="insp-count dim">Unavailable</span>
          )}
        </button>
      ))}
    </div>
  )
}

/** Right pane: finding details for the selected inspection. */
function Findings({ report, sessionId }: { report: InspectionReport; sessionId: string }) {
  const navigate = useNavigate()

  if (!report.available) {
    return (
      <div className="insp-detail">
        <div className="section-title">{report.title}</div>
        <p className="page-note">{report.summary}</p>
        <div className="notice">{report.unavailableReason}</div>
      </div>
    )
  }

  return (
    <div className="insp-detail">
      <div className="section-title">
        {report.title}
        <span className="dim"> · {report.elapsedMs} ms</span>
      </div>
      <p className="page-note">{report.summary}</p>

      {report.findings.length === 0 ? (
        <div className="notice">No issues of this type found in this heap.</div>
      ) : (
        report.findings.map((f) => (
          <FindingCard
            key={f.index}
            finding={f}
            onWalk={() =>
              navigate(`/s/${sessionId}/heap/walker?steps=${encodeURIComponent(f.steps)}&view=in`)
            }
          />
        ))
      )}
    </div>
  )
}

function FindingCard({ finding, onWalk }: { finding: InspectionFinding; onWalk: () => void }) {
  return (
    <div className="insp-finding">
      <div className="insp-finding-head">
        <span className="insp-finding-title">{finding.title}</span>
        <span className="spacer" />
        <button className="btn" onClick={onWalk}>
          Walk Objects
        </button>
      </div>
      <div className="insp-finding-detail">{finding.detail}</div>
      <dl className="kv">
        <dt>Savings</dt>
        <dd title={finding.savingsBasis}>{formatBytes(finding.savings)}</dd>
        <dt>Objects</dt>
        <dd>
          {formatCount(finding.objects)}
          {finding.truncated && (
            <span className="dim"> (showing first {formatCount(finding.listed)})</span>
          )}
        </dd>
        <dt>Shallow Size</dt>
        <dd>{formatBytes(finding.shallow)}</dd>
        <dt>Retained Size</dt>
        <dd>{formatBytes(finding.retained)}</dd>
      </dl>
      <div className="insp-basis dim">{finding.savingsBasis}</div>
    </div>
  )
}
