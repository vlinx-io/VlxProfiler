import { useEffect, useRef } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import type { LeakSuspect } from '../api/types'
import { PageHead, StateView } from '../components/common'
import { useSession } from '../components/SessionShell'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatBytes, formatCount } from '../utils/format'

/**
 * Leak Suspects: single objects retaining a large share of the reachable heap, together
 * with the accumulation point where memory builds up beneath them.
 *
 * This is heuristic-based, so the UI explicitly frames suspects as leads rather than
 * confirmed leaks -- caches, constant pools, and connection pools naturally retain a
 * large fraction of the heap under a single owner.
 *
 * Navigating from a badge in the Dominator Tree passes `?oid=`, which highlights and
 * scrolls the corresponding card into view.
 */
export default function LeaksPage() {
  const s = useSession()
  const [focus] = useQueryState('oid', '')
  const { data, loading, error } = useAsync(() => api.heapLeaks(s.id), [s.id])

  const suspects = data?.suspects ?? []
  const thresholdText = `${((data?.threshold ?? 0.1) * 100).toFixed(0)}%`

  return (
    <div className="page">
      <PageHead
        title="Leak Suspects"
        note={data ? `Reachable heap ${formatBytes(data.totalReachable)}, ${formatCount(data.reachableObjects)} objects` : undefined}
      >
        <Link className="btn ghost" to={`/s/${s.id}/heap/dominators`}>
          Dominator Tree
        </Link>
        <Link className="btn ghost" to={`/s/${s.id}/inspections`}>
          Inspections
        </Link>
      </PageHead>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />

        {data && (
          <div className="notice">
            Lists individual objects whose retained size exceeds {thresholdText} of the reachable
            heap. These are leads rather than confirmed leaks: caches, connection pools, and
            constant pools naturally exhibit this pattern.
          </div>
        )}

        {data && suspects.length === 0 && (
          <div className="notice">
            No single object retains more than {thresholdText} of the reachable heap; memory usage
            is distributed.
          </div>
        )}

        {suspects.map((suspect) => (
          <SuspectCard
            key={suspect.oid}
            suspect={suspect}
            sessionId={s.id}
            totalReachable={data?.totalReachable ?? 0}
            focused={String(suspect.oid) === focus}
          />
        ))}
      </div>
    </div>
  )
}

function SuspectCard({
  suspect,
  sessionId,
  totalReachable,
  focused,
}: {
  suspect: LeakSuspect
  sessionId: string
  totalReachable: number
  focused: boolean
}) {
  const ref = useRef<HTMLDivElement>(null)
  // Scroll the targeted suspect card into view when arriving from Dominator Tree
  useEffect(() => {
    if (focused) ref.current?.scrollIntoView({ block: 'center' })
  }, [focused])

  const separate = suspect.accumulationOid !== suspect.oid

  return (
    <div className={`leak-card${focused ? ' focused' : ''}`} ref={ref}>
      <div className="leak-head">
        <Link to={`/s/${sessionId}/heap/objects/${suspect.oid}`} className="leak-title">
          {suspect.description || suspect.className}
        </Link>
        <span className="mcls">#{suspect.oid}</span>
        <span className="chip danger">Retained {(suspect.share * 100).toFixed(1)}%</span>
        <span className="spacer" />
        <Link className="btn ghost" to={`/s/${sessionId}/heap/objects/${suspect.oid}`}>
          Object Details
        </Link>
        <Link
          className="btn ghost"
          to={`/s/${sessionId}/heap/walker?steps=objects:${suspect.oid}&view=in`}
        >
          Walk in Heap Walker
        </Link>
      </div>

      <div className="leak-summary">{suspect.summary}</div>

      <dl className="kv">
        <dt>Retained Size</dt>
        <dd>
          {formatBytes(suspect.retained)}
          <span className="dim">
            {`, ${(suspect.share * 100).toFixed(1)}% of reachable heap`}
            {totalReachable > 0 ? ` (${formatBytes(totalReachable)} total)` : ''}
          </span>
        </dd>
        <dt>Accumulation Point</dt>
        <dd>
          {`${formatBytes(suspect.accumulationRetained)}, `}
          {separate ? (
            <>
              <Link to={`/s/${sessionId}/heap/objects/${suspect.accumulationOid}`}>
                {suspect.accumulationDescription}
              </Link>
              <span className="mcls">#{suspect.accumulationOid}</span>
            </>
          ) : (
            <span className="dim">Same object</span>
          )}
        </dd>
      </dl>

      <div className="leak-note">
        The suspect above identifies what keeps the memory alive; the accumulation point shows
        where the memory actually builds up. They are often different: a business object retains
        the memory while an internal array or linked node holds the bulk.
      </div>

      <div className="section-title">Top Classes at Accumulation Point</div>
      {suspect.topClasses.length === 0 ? (
        <div className="faint">None</div>
      ) : (
        <table className="tbl">
          <thead>
            <tr>
              <th>Class</th>
              <th className="num" style={{ width: 110 }}>
                Shallow Total
              </th>
              <th className="num" style={{ width: 90 }}>
                Instances
              </th>
              <th className="num" style={{ width: 110 }}>
                Subtree Share
              </th>
            </tr>
          </thead>
          <tbody>
            {suspect.topClasses.map((c) => (
              <tr key={c.className}>
                <td>{c.className}</td>
                <td className="num">{formatBytes(c.retained)}</td>
                <td className="num dim">{formatCount(c.count)}</td>
                <td className="num dim">
                  {suspect.accumulationRetained > 0
                    ? `${((c.retained / suspect.accumulationRetained) * 100).toFixed(1)}%`
                    : '—'}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  )
}
