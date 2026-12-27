import { useCallback, useMemo } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type {
  ClassLoaderRow,
  WalkerClassRow,
  WalkerObject,
  WalkerRefRow,
  WalkerRootPaths,
} from '../api/types'
import StepChain from '../components/StepChain'
import VirtualTable, { type Column } from '../components/VirtualTable'
import { useSession } from '../components/SessionShell'
import { Field, PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { formatBytes, formatCount } from '../utils/format'

/**
 * Heap Walker.
 *
 * A typical investigation path looks like: select byte[] in Class Histogram -> inspect
 * incoming references -> find a cache class -> select all its instances -> inspect paths
 * to GC roots -> locate the static field holding them. Each step takes the previous
 * step's object set as input, and you can step back to try a different branch at any time.
 *
 * The entire chain is stored in the URL's `steps` query parameter (e.g. class:12|in|ofclass:45),
 * so reloads preserve state, URLs can be shared, and browser Back acts as "step back".
 * The server is stateless and evaluates whichever chain is passed in the request.
 */

type ViewKey = 'classes' | 'objects' | 'out' | 'in' | 'dom' | 'gcroots'

const VIEWS: { key: ViewKey; label: string; note: string }[] = [
  { key: 'classes', label: 'Classes', note: 'Group the current object set by class' },
  { key: 'objects', label: 'Objects', note: 'Inspect individual objects' },
  { key: 'out', label: 'Merged Outgoing', note: 'Classes referenced by objects in this set' },
  { key: 'in', label: 'Merged Incoming', note: 'Classes referencing objects in this set' },
  { key: 'dom', label: 'Merged Dominators', note: 'Classes immediately dominating objects in this set' },
  { key: 'gcroots', label: 'GC Root Paths', note: 'Reference chains from GC roots to these objects' },
]

/** Step actions that apply to the entire current object set without filtering by class. */
const WHOLE_SET_STEPS: { tag: string; label: string }[] = [
  { tag: 'in', label: 'Incoming References' },
  { tag: 'out', label: 'Outgoing References' },
  { tag: 'dom', label: 'Immediate Dominators' },
  { tag: 'retained', label: 'Retained Objects' },
  { tag: 'elements', label: 'Contained Elements' },
  { tag: 'type', label: 'Class Objects' },
]

export default function HeapWalkerPage() {
  const s = useSession()
  const [params, setParams] = useSearchParams()
  const steps = params.get('steps') ?? ''
  const view = (params.get('view') ?? 'classes') as ViewKey
  const sort = params.get('sort') ?? 'retained'

  /**
   * Update URL parameters. When `push` is true, push a history entry so browser Back
   * steps back one walker hop. Retreating and switching views replace the entry instead
   * because they change perspective on the same object set rather than advancing.
   */
  const navigate = useCallback(
    (next: { steps?: string; view?: ViewKey; sort?: string }, push: boolean) => {
      const sp = new URLSearchParams(params)
      if (next.steps !== undefined) {
        if (next.steps) sp.set('steps', next.steps)
        else sp.delete('steps')
      }
      if (next.view !== undefined) sp.set('view', next.view)
      if (next.sort !== undefined) sp.set('sort', next.sort)
      setParams(sp, { replace: !push })
    },
    [params, setParams],
  )

  const appendStep = useCallback(
    (tag: string, nextView?: ViewKey) => {
      navigate({ steps: steps ? `${steps}|${tag}` : tag, view: nextView }, true)
    },
    [navigate, steps],
  )

  const chain = useAsync(() => api.walkerChain(s.id, steps), [s.id, steps])
  const list = chain.data?.chain
  const current = list && list.length > 0 ? list[list.length - 1] : undefined

  const body = useAsync(async () => {
    if (!steps) return null
    switch (view) {
      case 'objects':
        return { kind: 'objects' as const, data: await api.walkerObjects(s.id, steps, { limit: 500, sort }) }
      case 'out':
        return { kind: 'refs' as const, data: await api.walkerRefs(s.id, steps, 'out') }
      case 'in':
        return { kind: 'refs' as const, data: await api.walkerRefs(s.id, steps, 'in') }
      case 'dom':
        return { kind: 'refs' as const, data: await api.walkerRefs(s.id, steps, 'dominating') }
      case 'gcroots':
        return { kind: 'roots' as const, data: await api.walkerGcRoots(s.id, steps, 3) }
      default:
        return { kind: 'classes' as const, data: await api.walkerClasses(s.id, steps) }
    }
  }, [s.id, steps, view, sort])

  const note = current
    ? `${formatCount(current.objects)} objects · Shallow ${formatBytes(current.shallow)} · Retained ${formatBytes(current.retained)}`
    : chain.data
      ? `${formatCount(chain.data.heapObjects)} total objects in heap`
      : undefined

  return (
    <div className="page">
      <PageHead title="Heap Walker" note={note} />

      {chain.data && (
        <StepChain
          chain={chain.data.chain}
          onRetreat={(spec) => navigate({ steps: spec }, false)}
          onClear={() => navigate({ steps: '', view: 'classes' }, false)}
        />
      )}

      <StateView loading={chain.loading} error={chain.error} />

      {chain.data && chain.data.chain.length === 0 && !chain.loading && <StartPanel sessionId={s.id} onPick={appendStep} />}

      {steps && (
        <>
          <div className="toolbar">
            {VIEWS.map((v) => (
              <button
                key={v.key}
                className={`btn${view === v.key ? ' primary' : ' ghost'}`}
                title={v.note}
                onClick={() => navigate({ view: v.key }, false)}
              >
                {v.label}
              </button>
            ))}
          </div>

          <div className="toolbar">
            <span className="faint" style={{ fontSize: 12 }}>Next step</span>
            {WHOLE_SET_STEPS.map((step) => (
              <button key={step.tag} className="btn ghost" onClick={() => appendStep(step.tag)}>
                {step.label}
              </button>
            ))}
            {view === 'objects' && (
              <Field label="Sort">
                <select value={sort} onChange={(e) => navigate({ sort: e.target.value }, false)}>
                  <option value="retained">Retained Size</option>
                  <option value="shallow">Shallow Size</option>
                  <option value="id">Object ID</option>
                </select>
              </Field>
            )}
          </div>

          <StateView loading={body.loading} error={body.error} />

          {body.data?.kind === 'classes' && (
            <ClassTable
              rows={body.data.data.classes}
              onPick={(row) => appendStep(`ofclass:${row.classId}`)}
            />
          )}
          {body.data?.kind === 'objects' && (
            <ObjectTable sessionId={s.id} rows={body.data.data.objects} total={body.data.data.total} />
          )}
          {body.data?.kind === 'refs' && (
            <RefTable
              rows={body.data.data.rows}
              view={view}
              onPick={(row) => {
                const tag = view === 'out' ? 'out' : view === 'in' ? 'in' : 'dom'
                appendStep(`${tag}:${row.classId}`)
              }}
            />
          )}
          {body.data?.kind === 'roots' && <RootPaths sessionId={s.id} data={body.data.data} />}
        </>
      )}
    </div>
  )
}

// ---------------- Starting Point ----------------

/** Shown when the chain is empty: pick an initial object set by class or class loader. */
function StartPanel({ sessionId, onPick }: { sessionId: string; onPick: (tag: string) => void }) {
  const classes = useAsync(() => api.heapClasses(sessionId), [sessionId])
  const loaders = useAsync(() => api.classLoaders(sessionId), [sessionId])

  const top = useMemo(
    () => (classes.data ? [...classes.data.classes].sort((a, b) => b.retained - a.retained).slice(0, 40) : []),
    [classes.data],
  )

  return (
    <div className="page-scroll">
      <div className="section-title">Choose a Starting Object Set</div>
      {classes.data?.marked && (
        <div style={{ marginBottom: 12 }}>
          <button className="btn" onClick={() => onPick('new')}>
            New Objects Since Mark
          </button>
          <span className="faint" style={{ fontSize: 12, marginLeft: 8 }}>
            The heap was marked during capture; this selects objects allocated after that mark
          </span>
        </div>
      )}
      <div className="split" style={{ gap: 24, alignItems: 'flex-start' }}>
        <div style={{ flex: 1, minWidth: 0 }}>
          <div className="faint" style={{ fontSize: 12, marginBottom: 6 }}>
            Top classes by retained size. Click a row to select all instances.
          </div>
          <StateView loading={classes.loading} error={classes.error} />
          {classes.data && (
            <table className="tbl">
              <thead>
                <tr>
                  <th>Class</th>
                  <th className="num" style={{ width: 90 }}>Instances</th>
                  <th className="num" style={{ width: 100 }}>Shallow Size</th>
                  <th className="num" style={{ width: 110 }}>Retained Size</th>
                </tr>
              </thead>
              <tbody>
                {top.map((c) => (
                  <tr
                    key={c.classId}
                    style={{ cursor: 'pointer' }}
                    onClick={() => onPick(`class:${c.classId}`)}
                  >
                    <td>
                      <span className="crumb">{c.name}</span>
                    </td>
                    <td className="num">{formatCount(c.count)}</td>
                    <td className="num">{formatBytes(c.shallow)}</td>
                    <td className="num dim">{formatBytes(c.retained)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>

        <div style={{ width: 340, flex: 'none' }}>
          <div className="faint" style={{ fontSize: 12, marginBottom: 6 }}>
            Select by class loader. Click a row to select all instances loaded by it.
          </div>
          <StateView loading={loaders.loading} error={loaders.error} />
          {loaders.data && (
            <table className="tbl">
              <thead>
                <tr>
                  <th>Class Loader</th>
                  <th className="num" style={{ width: 70 }}>Classes</th>
                  <th className="num" style={{ width: 90 }}>Instances</th>
                </tr>
              </thead>
              <tbody>
                {loaders.data.loaders.map((l: ClassLoaderRow) => (
                  <tr key={l.name} style={{ cursor: 'pointer' }} onClick={() => onPick(`loader:${l.name}`)}>
                    <td>
                      <span className="crumb">{l.name}</span>
                    </td>
                    <td className="num">{formatCount(l.classes)}</td>
                    <td className="num dim">{formatCount(l.instances)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      </div>
    </div>
  )
}

// ---------------- Data Tables ----------------

function ClassTable({ rows, onPick }: { rows: WalkerClassRow[]; onPick: (row: WalkerClassRow) => void }) {
  const maxRetained = rows.length ? Math.max(...rows.slice(0, 200).map((r) => r.retained)) : 1
  const columns: Column<WalkerClassRow>[] = [
    { key: 'name', title: 'Class', render: (r) => <span title={r.name}>{r.name}</span> },
    { key: 'count', title: 'Objects', width: 100, align: 'right', render: (r) => formatCount(r.count) },
    { key: 'shallow', title: 'Shallow Size', width: 110, align: 'right', render: (r) => formatBytes(r.shallow) },
    {
      key: 'retained',
      title: 'Retained Sum',
      width: 140,
      align: 'right',
      render: (r) => formatBytes(r.retained),
      bar: (r) => r.retained / (maxRetained || 1),
    },
  ]
  return (
    <VirtualTable
      rows={rows}
      columns={columns}
      rowKey={(r) => r.classId}
      onActivate={onPick}
      footer={
        <span>
          {formatCount(rows.length)} classes · Double-click a row to narrow the current set to that class
          <span className="faint">
            {' · '}Retained Sum adds individual retained sizes and may double-count nested objects; use it for ranking
          </span>
        </span>
      }
    />
  )
}

/**
 * Format the value column in the object list.
 *
 * Distinguish "not recorded" from 0 so a populated collection whose size was not captured
 * is never misreported as empty. Other object kinds carry no summary value and stay blank.
 */
function describeValue(row: WalkerObject): string {
  const kind = row.valueKind ?? ''
  if (!kind) return ''
  const value = row.value ?? -1
  if (value < 0) return 'Not recorded'
  if (kind === 'array') return `${formatCount(value)} len`
  if (kind === 'string') return `${formatCount(value)} chars`
  return `${formatCount(value)} items`
}

function ObjectTable({
  sessionId,
  rows,
  total,
}: {
  sessionId: string
  rows: WalkerObject[]
  total: number
}) {
  const columns: Column<WalkerObject>[] = [
    {
      key: 'className',
      title: 'Object',
      render: (r) => (
        <Link to={`/s/${sessionId}/heap/objects/${r.oid}`}>
          {r.className}
          <span className="mcls">#{r.oid}</span>
        </Link>
      ),
    },
    // Array length, String character count, or collection size; blank for other classes
    { key: 'value', title: 'Value', width: 110, align: 'right', render: (r) => describeValue(r) },
    { key: 'shallow', title: 'Shallow Size', width: 110, align: 'right', render: (r) => formatBytes(r.shallow) },
    { key: 'retained', title: 'Retained Size', width: 120, align: 'right', render: (r) => formatBytes(r.retained) },
  ]
  return (
    <VirtualTable
      rows={rows}
      columns={columns}
      rowKey={(r) => r.oid}
      footer={
        <span>
          Showing {formatCount(rows.length)} of {formatCount(total)} objects in set
        </span>
      }
    />
  )
}

function RefTable({
  rows,
  view,
  onPick,
}: {
  rows: WalkerRefRow[]
  view: ViewKey
  onPick: (row: WalkerRefRow) => void
}) {
  const maxRetained = rows.length ? Math.max(...rows.slice(0, 200).map((r) => r.retained)) : 1
  const edgeTitle = view === 'dom' ? 'Dominated' : 'References'
  const columns: Column<WalkerRefRow>[] = [
    { key: 'name', title: 'Class', render: (r) => <span title={r.name}>{r.name}</span> },
    // Dominator edges do not correspond to a single field reference, so omit the column
    ...(view === 'dom'
      ? []
      : [
          {
            // Usually holds edge kinds rather than field names when the agent did not record
            // field metadata, so label it "Reference Kind" rather than guessing a field name
            key: 'fields',
            title: 'Reference Kind',
            width: 190,
            render: (r: WalkerRefRow) => <span className="dim">{r.fields.join(', ') || '—'}</span>,
          },
        ]),
    { key: 'count', title: 'Objects', width: 90, align: 'right', render: (r) => formatCount(r.count) },
    { key: 'edges', title: edgeTitle, width: 100, align: 'right', render: (r) => formatCount(r.edges) },
    { key: 'shallow', title: 'Shallow Size', width: 110, align: 'right', render: (r) => formatBytes(r.shallow) },
    {
      key: 'retained',
      title: 'Retained Sum',
      width: 140,
      align: 'right',
      render: (r) => formatBytes(r.retained),
      bar: (r) => r.retained / (maxRetained || 1),
    },
  ]
  return (
    <VirtualTable
      rows={rows}
      columns={columns}
      rowKey={(r) => r.classId}
      onActivate={(row) => row.classId >= 0 && onPick(row)}
      footer={
        <span>
          {formatCount(rows.length)} rows · Double-click a row to step into objects of that class
          <span className="faint"> · Retained Sum may double-count nested objects</span>
        </span>
      }
    />
  )
}

// ---------------- GC Root Paths ----------------

function RootPaths({ sessionId, data }: { sessionId: string; data: WalkerRootPaths }) {
  return (
    <div className="page-scroll">
      <div className="faint" style={{ fontSize: 12, marginBottom: 10 }}>
        Shows several paths for each of the largest objects by retained size. Reference chains within
        an object set are typically repetitive, so a few paths suffice to identify the holder; multiple
        routes per object are shown because the shortest path may only show the object as a root itself
        while the static field retaining it lies on another path.
      </div>
      {data.paths.length === 0 && <div className="notice">No objects in this set have a path to a GC root.</div>}
      {data.paths.map((p) => (
        <div key={`${p.oid}-${p.route}`} style={{ marginBottom: 16 }}>
          <div className="section-title" style={{ marginTop: 0 }}>
            {p.className} #{p.oid} · Retained {formatBytes(p.retained)}
            <span className="faint"> · Path #{p.route + 1}</span>
          </div>
          {!p.found && <div className="notice">No path to a GC root; this object is likely unreachable.</div>}
          <div className="card">
            {p.path.map((hop, i) => (
              <div
                key={i}
                style={{ paddingLeft: i * 16, fontFamily: 'var(--mono)', fontSize: 12, lineHeight: '20px' }}
              >
                {/* Fall back to edge kind when field names were not recorded by the agent */}
                {i > 0 && <span className="faint">└ {hop.field || hop.kind || 'ref'} → </span>}
                <Link to={`/s/${sessionId}/heap/objects/${hop.oid}`}>{hop.className}</Link>
                <span className="mcls">#{hop.oid}</span>
                {hop.root && (
                  <span className="chip" style={{ marginLeft: 8 }}>
                    GC root{hop.rootType ? ` · ${hop.rootType}` : ''}
                  </span>
                )}
                <span className="faint" style={{ marginLeft: 8 }}>
                  retained {formatBytes(hop.retained)}
                </span>
              </div>
            ))}
          </div>
        </div>
      ))}
    </div>
  )
}
