import { useCallback, useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import type { DominatorChild } from '../api/types'
import { useSession } from '../components/SessionShell'
import { PageHead, StateView } from '../components/common'
import { formatBytes, formatCount } from '../utils/format'

const ROOT = -1

interface Row {
  node: DominatorChild
  depth: number
}

/**
 * Biggest Objects (Dominator Tree). Full dominator trees can contain tens of millions of nodes,
 * so immediately dominated children are fetched lazily as each node is expanded.
 */
export default function DominatorsPage() {
  const s = useSession()
  const [children, setChildren] = useState<Map<number, DominatorChild[]>>(new Map())
  const [expanded, setExpanded] = useState<Set<number>>(new Set())
  const [pending, setPending] = useState<Set<number>>(new Set())
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)

  const load = useCallback(
    async (parent: number) => {
      if (children.has(parent)) return
      setPending((p) => new Set(p).add(parent))
      try {
        const page = await api.dominators(s.id, parent)
        setChildren((m) => new Map(m).set(parent, page.children))
      } catch (e) {
        setError(e instanceof Error ? e.message : String(e))
      } finally {
        setPending((p) => {
          const n = new Set(p)
          n.delete(parent)
          return n
        })
      }
    },
    [children, s.id],
  )

  useEffect(() => {
    setChildren(new Map())
    setExpanded(new Set())
    api
      .dominators(s.id, ROOT)
      .then((page) => setChildren(new Map([[ROOT, page.children]])))
      .catch((e) => setError(e instanceof Error ? e.message : String(e)))
      .finally(() => setLoading(false))
  }, [s.id])

  const toggle = (oid: number) => {
    const open = expanded.has(oid)
    const next = new Set(expanded)
    if (open) next.delete(oid)
    else {
      next.add(oid)
      void load(oid)
    }
    setExpanded(next)
  }

  // Flatten only loaded and expanded subtrees into rows; collapsed branches stay unloaded
  const rows: Row[] = []
  const walk = (parent: number, depth: number) => {
    for (const node of children.get(parent) ?? []) {
      rows.push({ node, depth })
      if (expanded.has(node.oid)) walk(node.oid, depth + 1)
    }
  }
  walk(ROOT, 0)

  const maxRetained = (children.get(ROOT) ?? []).reduce((m, c) => Math.max(m, c.retained), 1)

  return (
    <div className="page">
      <PageHead title="Dominator Tree" note="Sorted by Retained Size; children load on expand">
        {/* Quick jumps to Leak Suspects and Heap Walker */}
        <Link className="btn ghost" to={`/s/${s.id}/heap/leaks`}>
          Leak Suspects
        </Link>

        <Link className="btn ghost" to={`/s/${s.id}/heap/walker`}>
          Heap Walker
        </Link>
      </PageHead>
      <StateView loading={loading} error={error} />
      {!loading && (
        <div className="treewrap">
          <div className="tree-head">
            <div className="col name" style={{ paddingLeft: 8 }}>
              Object
            </div>
            <div className="col pct">Retained Share</div>
            <div className="col num">Retained Size</div>
            <div className="col num">Shallow Size</div>
            <div className="col num">Children</div>
          </div>
          <div className="tree-body">
            <div style={{ position: 'relative', height: rows.length * 24 }}>
              {rows.map((r, i) => (
                <div className="tree-row" key={`${r.node.oid}-${i}`} style={{ top: i * 24 }}>
                  <div className="col name" style={{ paddingLeft: 8 + r.depth * 14 }}>
                    <span className="twisty" onClick={() => r.node.childCount > 0 && toggle(r.node.oid)}>
                      {r.node.childCount > 0 ? (pending.has(r.node.oid) ? '…' : expanded.has(r.node.oid) ? '▼' : '▶') : ''}
                    </span>
                    <Link to={`/s/${s.id}/heap/objects/${r.node.oid}`} title="Open object details">
                      {r.node.className}
                    </Link>
                    <span className="mcls">#{r.node.oid}</span>
                    {r.node.label && (
                      /* Badge links directly to the corresponding entry in Leak Suspects */
                      <Link
                        to={`/s/${s.id}/heap/leaks?oid=${r.node.oid}`}
                        className="chip danger"
                        style={{ marginLeft: 8 }}
                        title="See why this object was flagged"
                      >
                        {r.node.label}
                      </Link>
                    )}
                  </div>
                  <div className="col pct barcell">
                    <span className="barfill" style={{ width: `${Math.min(100, (r.node.retained / maxRetained) * 100)}%` }} />
                    <span className="barlabel">{((r.node.retained / maxRetained) * 100).toFixed(1)}%</span>
                  </div>
                  <div className="col num">{formatBytes(r.node.retained)}</div>
                  <div className="col num dim">{formatBytes(r.node.shallow)}</div>
                  <div className="col num dim">{r.node.childCount ? formatCount(r.node.childCount) : '—'}</div>
                </div>
              ))}
            </div>
          </div>
          <div className="legend">
            <span>{rows.length} rows expanded</span>
            <span className="faint">Click a class name to inspect the object, or click a triangle to expand dominated children</span>
          </div>
        </div>
      )}
    </div>
  )
}
