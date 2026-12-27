import { Link, useParams } from 'react-router-dom'
import { api } from '../api/client'
import type { HeapObject, RefEdge } from '../api/types'
import { useSession } from '../components/SessionShell'
import { PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { formatBytes, formatCount } from '../utils/format'

/** Label for the summary value card depends on object kind: array length, String char count, or collection size. */
const VALUE_LABEL: Record<string, string> = {
  array: 'Length',
  string: 'Characters',
  collection: 'Elements',
}

/**
 * Object value summary card.
 *
 * Snapshots do not capture arbitrary field values—only array length, String character count,
 * and collection element count. Unrecorded values must be distinguished from 0 so a non-empty
 * collection is never misreported as empty.
 */
function ValueCard({ obj }: { obj: HeapObject }) {
  const label = VALUE_LABEL[obj.valueKind ?? ''] ?? ''
  if (!label) return null
  const value = obj.value ?? -1
  const recorded = value >= 0
  return (
    <div className="card">
      <div className="stat">{recorded ? formatCount(value) : '—'}</div>
      <div className="stat-label">{recorded ? label : `${label}: not recorded in this snapshot`}</div>
    </div>
  )
}

/** String content preview. Captured string text is bounded, so missing content is normal. */
function StringText({ obj }: { obj: HeapObject }) {
  if (obj.valueKind !== 'string') return null
  return (
    <>
      <div className="section-title">String Content</div>
      {obj.hasText ? (
        <div className="card" style={{ fontFamily: 'var(--mono)', fontSize: 12, wordBreak: 'break-all' }}>
          {obj.text === '' ? <span className="faint">Empty string</span> : obj.text}
        </div>
      ) : (
        <div className="notice">
          String content was not retained in this snapshot. Only a bounded subset of strings keep their text;
          omitted text does not mean the string is empty.
        </div>
      )}
    </>
  )
}

function RefTable({ sid, refs, title }: { sid: string; refs: RefEdge[]; title: string }) {
  return (
    <div>
      <div className="section-title">{title}</div>
      {refs.length === 0 ? (
        <div className="faint">None</div>
      ) : (
        <table className="tbl">
          <thead>
            <tr>
              <th style={{ width: 140 }}>Reference</th>
              <th>Object</th>
              <th className="num" style={{ width: 100 }}>
                Shallow Size
              </th>
              <th className="num" style={{ width: 110 }}>
                Retained Size
              </th>
            </tr>
          </thead>
          <tbody>
            {refs.map((r, i) => (
              <tr key={`${r.oid}-${i}`}>
                {/* Legacy snapshots omit field names; fall back to edge kind when field is empty. */}
                <td className="dim">{r.field || r.kind || '—'}</td>
                <td>
                  <Link to={`/s/${sid}/heap/objects/${r.oid}`}>{r.className}</Link>
                  <span className="mcls">#{r.oid}</span>
                </td>
                <td className="num">{formatBytes(r.shallow)}</td>
                <td className="num dim">{formatBytes(r.retained)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  )
}

export default function ObjectPage() {
  const s = useSession()
  const { oid = '0' } = useParams()
  const id = Number(oid)

  const obj = useAsync(() => api.heapObject(s.id, id), [s.id, id])
  const out = useAsync(() => api.refsOut(s.id, id), [s.id, id])
  const inc = useAsync(() => api.refsIn(s.id, id), [s.id, id])
  const root = useAsync(() => api.gcRoot(s.id, id), [s.id, id])

  return (
    <div className="page">
      <PageHead title="Object Details" note={`#${id}`}>
        {/* Start a Heap Walker selection chain directly from this single object. */}
        <Link className="btn ghost" to={`/s/${s.id}/heap/walker?steps=objects:${id}&view=in`}>
          Trace in Heap Walker
        </Link>
      </PageHead>
      <div className="page-scroll">
        <StateView loading={obj.loading} error={obj.error} />
        {obj.data && (
          <>
            <div className="cards">
              <div className="card">
                <div className="stat" style={{ fontSize: 15, wordBreak: 'break-all' }}>
                  {obj.data.className}
                </div>
                <div className="stat-label">Class{obj.data.gcRoot ? ' (GC Root)' : ''}</div>
              </div>
              <div className="card">
                <div className="stat">{formatBytes(obj.data.shallow)}</div>
                <div className="stat-label">Shallow Size</div>
              </div>
              <div className="card">
                <div className="stat">{formatBytes(obj.data.retained)}</div>
                <div className="stat-label">Retained Size</div>
              </div>
              <ValueCard obj={obj.data} />
            </div>

            <StringText obj={obj.data} />

            {/*
              Snapshots do not store arbitrary object field values, so this section displays
              the graph properties actually available from the heap object endpoint: GC root
              status, reachability, immediate dominator, and reference counts.
            */}
            <div className="section-title">Position in Reference Graph</div>
            <div className="kv">
              <table className="tbl">
                <tbody>
                  <tr>
                    <td style={{ width: 160 }} className="dim">GC Root</td>
                    <td>{obj.data.gcRoot ? `Yes ${obj.data.rootType || ''}`.trim() : 'No'}</td>
                  </tr>
                  <tr>
                    <td className="dim">Reachability</td>
                    <td>{obj.data.reachable === false ? 'Unreachable (eligible for GC)' : 'Reachable'}</td>
                  </tr>
                  <tr>
                    <td className="dim">Immediate Dominator</td>
                    <td>
                      {(obj.data.dominator ?? -1) >= 0 ? (
                        <Link to={`/s/${s.id}/heap/objects/${obj.data.dominator}`}>#{obj.data.dominator}</Link>
                      ) : (
                        <span className="faint">None (directly anchored to GC root)</span>
                      )}
                    </td>
                  </tr>
                  <tr>
                    <td className="dim">References</td>
                    <td>
                      {obj.data.outRefs ?? 0} outgoing, {obj.data.inRefs ?? 0} incoming, dominating{' '}
                      {obj.data.childCount ?? 0} objects
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div className="section-title">Shortest Path to GC Root</div>
            {root.error && <div className="notice error">{root.error}</div>}
            {root.data && root.data.path.length === 0 && (
              <div className="notice">No path to a GC root; this object is likely unreachable.</div>
            )}
            {root.data && root.data.path.length > 0 && (
              <div className="card">
                {root.data.path.map((p, i) => (
                  <div key={i} style={{ paddingLeft: i * 16, fontFamily: 'var(--mono)', fontSize: 12, lineHeight: '20px' }}>
                    {i > 0 && <span className="faint">└ {p.field || 'ref'} → </span>}
                    <Link to={`/s/${s.id}/heap/objects/${p.oid}`}>{p.className}</Link>
                    {p.rootType && <span className="chip" style={{ marginLeft: 8 }}>{p.rootType}</span>}
                  </div>
                ))}
                <div className="faint" style={{ marginTop: 8, fontSize: 12 }}>
                  Only the single shortest path is shown here. When this object is itself a GC root,
                  the shortest path has length 1 and does not show other retainers—use the GC Root Paths
                  view in Heap Walker to inspect multiple paths.
                </div>
              </div>
            )}

            <div className="object-ref-tables">
              {out.data && <RefTable sid={s.id} refs={out.data.refs} title="Outgoing References" />}
              {inc.data && <RefTable sid={s.id} refs={inc.data.refs} title="Incoming References" />}
            </div>
          </>
        )}
      </div>
    </div>
  )
}
