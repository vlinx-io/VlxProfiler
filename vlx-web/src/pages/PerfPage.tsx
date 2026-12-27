import { useState } from 'react'
import { Link } from 'react-router-dom'
import { api, isWireTransport, setWireTransport } from '../api/client'
import type { CallTree, FlameData } from '../api/types'
import { decodeCallTree, decodeFlame } from '../api/wire'
import FlameGraph from '../components/FlameGraph'
import type { FlameIndex } from '../utils/flame'
import { buildFlameIndex } from '../utils/flame'
import { drawFlame } from '../utils/flameDraw'
import { buildTreeIndex, expandHotPath, flattenVisible } from '../utils/tree'
import { formatCount } from '../utils/format'
import { buildFlameIndexAsync, buildTreeIndexAsync } from '../workers'

interface Row {
  name: string
  detail: string
  ms: string
}

function stat(samples: number[]) {
  const s = [...samples].sort((a, b) => a - b)
  const avg = s.reduce((a, b) => a + b, 0) / s.length
  return {
    min: s[0],
    avg,
    p95: s[Math.min(s.length - 1, Math.floor(s.length * 0.95))],
    max: s[s.length - 1],
  }
}

const fmt = (n: number) => `${n.toFixed(2)} ms`

/** Median plus min/max; avoids skew from occasional GC pauses unlike the mean. */
function spread(samples: number[]) {
  const s = [...samples].sort((a, b) => a - b)
  return { median: s[Math.floor(s.length / 2)], min: s[0], max: s[s.length - 1] }
}

const kb = (bytes: number) => `${(bytes / 1024).toFixed(1)} KB`

/**
 * Fetch the same payload as JSON and binary, measuring only the client-side decode cost.
 *
 * Both paths start from an already-buffered ArrayBuffer: JSON measures UTF-8 decoding plus
 * JSON.parse, while binary measures the custom wire decoder. Network and server time are
 * excluded so the comparison isolates decode overhead.
 */
async function compareTransport(
  path: string,
  decode: (b: ArrayBuffer) => unknown,
  rounds: number,
): Promise<{ jsonBytes: number; wireBytes: number; json: number[]; wire: number[] }> {
  const jsonBuf = await (await fetch(`${path}?format=json`)).arrayBuffer()
  const wireBuf = await (await fetch(`${path}?format=binary`)).arrayBuffer()
  const decoder = new TextDecoder('utf-8')
  const json: number[] = []
  const wire: number[] = []
  for (let i = 0; i < rounds; i++) {
    let t = performance.now()
    JSON.parse(decoder.decode(jsonBuf))
    json.push(performance.now() - t)
    t = performance.now()
    decode(wireBuf)
    wire.push(performance.now() - t)
  }
  return { jsonBytes: jsonBuf.byteLength, wireBytes: wireBuf.byteLength, json, wire }
}

/**
 * Rendering performance benchmark.
 *
 * Flame Graph rendering and virtualized Call Tree operations are the two hottest paths
 * in the UI. This page benchmarks the exact production code paths (drawFlame,
 * buildTreeIndex, flattenVisible) rather than synthetic approximations.
 */
export default function PerfPage() {
  const [rows, setRows] = useState<Row[]>([])
  const [running, setRunning] = useState(false)
  const [flame, setFlame] = useState<FlameIndex | null>(null)
  const [note, setNote] = useState('')
  const [wire, setWire] = useState(isWireTransport())

  const run = async () => {
    setRunning(true)
    setRows([])
    const out: Row[] = []
    const push = (r: Row) => {
      out.push(r)
      setRows([...out])
    }

    try {
      const sessions = await api.listSessions()
      if (!sessions.length) {
        setNote('Open a snapshot in the Sessions list first, or start with VITE_USE_MOCK=1.')
        setRunning(false)
        return
      }
      const sid = sessions[0].id
      setNote(`Benchmark session ${sid} (${sessions[0].path})`)

      // 1. Fetch: includes backend serialization, transfer, and browser-side parsing.
      let t0 = performance.now()
      const tree: CallTree = await api.cpuTree(sid, {})
      const treeFetch = performance.now() - t0
      const via = isWireTransport() ? 'binary' : 'JSON'
      push({ name: `Fetch Call Tree (incl. ${via} decode)`, detail: `${formatCount(tree.nodes.length)} nodes`, ms: fmt(treeFetch) })

      t0 = performance.now()
      const flameData: FlameData = await api.cpuFlame(sid, {})
      const flameFetch = performance.now() - t0
      push({ name: `Fetch Flame Graph (incl. ${via} decode)`, detail: `${formatCount(flameData.frames.length)} frames`, ms: fmt(flameFetch) })

      // 1.5 Production path: fetch raw bytes and decode + index inside a Web Worker.
      // Main-thread decode above is kept for comparison; production pages use this off-thread path.
      const wTree = await buildTreeIndexAsync(() => api.cpuTreeRaw(sid, {}))
      push({
        name: 'Worker fetch + index (Call Tree)',
        detail: `${formatCount(wTree.index.count)} nodes, fetch ${fmt(wTree.fetchMs)}`
          + `, decode ${wTree.wire ? 'binary' : 'JSON'} ${fmt(wTree.parseMs)}`
          + `, index ${fmt(wTree.ms - wTree.parseMs)}`
          + `, ${wTree.offMainThread ? 'off main thread' : 'main-thread fallback'}`,
        ms: fmt(wTree.fetchMs + wTree.ms),
      })

      const wFlame = await buildFlameIndexAsync(() => api.cpuFlameRaw(sid, {}))
      push({
        name: 'Worker fetch + index (Flame Graph)',
        detail: `${formatCount(wFlame.index.count)} frames, fetch ${fmt(wFlame.fetchMs)}`
          + `, decode ${wFlame.wire ? 'binary' : 'JSON'} ${fmt(wFlame.parseMs)}`
          + `, index ${fmt(wFlame.ms - wFlame.parseMs)}`
          + `, ${wFlame.offMainThread ? 'off main thread' : 'main-thread fallback'}`,
        ms: fmt(wFlame.fetchMs + wFlame.ms),
      })
      setFlame(wFlame.index)

      // 2. Build Call Tree index
      const idxSamples: number[] = []
      let treeIndex = buildTreeIndex(tree)
      for (let i = 0; i < 5; i++) {
        t0 = performance.now()
        treeIndex = buildTreeIndex(tree)
        idxSamples.push(performance.now() - t0)
      }
      push({ name: 'Call Tree buildTreeIndex', detail: `${formatCount(tree.nodes.length)} nodes, 5 runs`, ms: fmt(stat(idxSamples).avg) })

      // 3. Flatten visible rows: runs on every expand/collapse in the virtualized tree.
      const hot = expandHotPath(treeIndex, new Set(), 40)
      const allExpanded = new Set<number>()
      for (let i = 0; i < tree.nodes.length; i++) allExpanded.add(i)

      const flatHot: number[] = []
      for (let i = 0; i < 20; i++) {
        t0 = performance.now()
        flattenVisible(treeIndex, hot)
        flatHot.push(performance.now() - t0)
      }
      push({ name: 'Flatten (hot path expanded)', detail: `${formatCount(flattenVisible(treeIndex, hot).count)} visible rows`, ms: fmt(stat(flatHot).avg) })

      const flatAll: number[] = []
      for (let i = 0; i < 10; i++) {
        t0 = performance.now()
        flattenVisible(treeIndex, allExpanded)
        flatAll.push(performance.now() - t0)
      }
      push({
        name: 'Flatten (all expanded, worst case)',
        detail: `${formatCount(flattenVisible(treeIndex, allExpanded).count)} visible rows`,
        ms: fmt(stat(flatAll).avg),
      })

      // 4. Build Flame Graph index
      const fiSamples: number[] = []
      let fi = buildFlameIndex(flameData)
      for (let i = 0; i < 5; i++) {
        t0 = performance.now()
        fi = buildFlameIndex(flameData)
        fiSamples.push(performance.now() - t0)
      }
      push({ name: 'Flame Graph buildFlameIndex', detail: `${formatCount(flameData.frames.length)} frames bucketed by depth`, ms: fmt(stat(fiSamples).avg) })

      // 5. Render: invoke the exact production drawFlame on an offscreen 1600x700 canvas.
      const canvas = document.createElement('canvas')
      const dpr = Math.min(window.devicePixelRatio || 1, 2)
      const cssW = 1600
      const cssH = 700
      canvas.width = cssW * dpr
      canvas.height = cssH * dpr
      const ctx = canvas.getContext('2d')!
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0)

      const total = fi.totalWeight
      const levels: { label: string; span: number }[] = [
        { label: 'full graph (initial paint)', span: total },
        { label: 'zoomed to 10%', span: total * 0.1 },
        { label: 'zoomed to 1%', span: total * 0.01 },
      ]
      let firstPaint = 0
      for (const lv of levels) {
        const samples: number[] = []
        let drawn = 0
        for (let i = 0; i < 30; i++) {
          // Shift the viewport slightly each iteration so the browser cannot skip identical paints.
          const start = (total - lv.span) * (i / 30)
          const r = drawFlame(ctx, fi, {
            cssW,
            cssH,
            view: { start, end: start + lv.span },
            baseDepth: 0,
            depthOffset: 0,
            searchLower: '',
          })
          samples.push(r.ms)
          drawn = r.drawn
        }
        const st = stat(samples)
        if (lv.label.includes('initial paint')) firstPaint = st.avg
        push({
          name: `Draw ${lv.label}`,
          detail: `${formatCount(drawn)} frames drawn, 30 samples, min ${fmt(st.min)}, p95 ${fmt(st.p95)}`,
          ms: fmt(st.avg),
        })
      }

      // 6. Render with search highlighting enabled
      const searchSamples: number[] = []
      for (let i = 0; i < 20; i++) {
        const r = drawFlame(ctx, fi, {
          cssW,
          cssH,
          view: { start: 0, end: total },
          baseDepth: 0,
          depthOffset: 0,
          searchLower: 'service',
        })
        searchSamples.push(r.ms)
      }
      push({ name: 'Draw full graph + search highlight', detail: 'Query "service", 20 samples', ms: fmt(stat(searchSamples).avg) })

      // 7. Continuous panning across 60 frames to estimate achievable FPS
      const panSamples: number[] = []
      const span = total * 0.05
      for (let i = 0; i < 60; i++) {
        const start = (total - span) * (i / 60)
        panSamples.push(
          drawFlame(ctx, fi, { cssW, cssH, view: { start, end: start + span }, baseDepth: 0, depthOffset: 0, searchLower: '' }).ms,
        )
      }
      const pan = stat(panSamples)
      push({
        name: 'Continuous pan (60 frames)',
        detail: `Worst frame ${fmt(pan.max)}, ~${(1000 / pan.avg).toFixed(0)} fps avg (16.7ms budget for 60fps)`,
        ms: fmt(pan.avg),
      })

      // 8. Transport decode comparison: JSON vs binary over 5 rounds each
      const routes: { label: string; path: string; decode: (b: ArrayBuffer) => unknown }[] = [
        { label: 'Call Tree', path: `/api/sessions/${encodeURIComponent(sid)}/cpu/tree`, decode: decodeCallTree },
        { label: 'Flame Graph', path: `/api/sessions/${encodeURIComponent(sid)}/cpu/flame`, decode: decodeFlame },
      ]
      for (const { label, path, decode } of routes) {
        const c = await compareTransport(path, decode, 5)
        const j = spread(c.json)
        const b = spread(c.wire)
        push({
          name: `${label}: JSON decode`,
          detail: `${kb(c.jsonBytes)}, median of 5 runs, min ${fmt(j.min)}, max ${fmt(j.max)}`,
          ms: fmt(j.median),
        })
        push({
          name: `${label}: binary decode`,
          detail: `${kb(c.wireBytes)} (${((c.wireBytes / c.jsonBytes) * 100).toFixed(1)}% of JSON); `
            + `median of 5 runs, min ${fmt(b.min)}, max ${fmt(b.max)}`,
          ms: fmt(b.median),
        })
      }

      console.table(out)
      console.info(`Flame Graph initial paint avg: ${firstPaint.toFixed(2)}ms`)
    } catch (e) {
      setNote('Benchmark failed: ' + (e instanceof Error ? e.message : String(e)))
    } finally {
      setRunning(false)
    }
  }

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-name">vlx-profiler</div>
          <div className="brand-sub">
            <Link to="/">← Sessions</Link>
          </div>
        </div>
        <div className="nav-group">
          <span className="nav-item active">Render Benchmark</span>
        </div>
      </aside>

      <main className="main">
        <div className="page-head">
          <span className="page-title">Render Benchmark</span>
          <span className="page-note">Benchmarks the exact production rendering and indexing code</span>
          <span className="spacer" />
          <label className="dim" style={{ display: 'flex', alignItems: 'center', gap: 6, marginRight: 12 }}>
            <input
              type="checkbox"
              checked={wire}
              disabled={running}
              onChange={(e) => {
                setWireTransport(e.target.checked)
                setWire(e.target.checked)
              }}
            />
            Use binary wire format for Call Tree &amp; Flame Graph
          </label>
          <button className="btn primary" disabled={running} onClick={run}>
            {running ? 'Running…' : 'Run Benchmark'}
          </button>
        </div>

        <div className="page-scroll">
          {note && <div className="notice" style={{ padding: '0 0 12px' }}>{note}</div>}
          {rows.length > 0 && (
            <table className="tbl">
              <thead>
                <tr>
                  <th style={{ width: 260 }}>Metric</th>
                  <th className="num" style={{ width: 100 }}>
                    Time
                  </th>
                  <th>Details</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((r, i) => (
                  <tr key={i}>
                    <td>{r.name}</td>
                    <td className="num">{r.ms}</td>
                    <td className="dim">{r.detail}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {flame && (
            <>
              <div className="section-title">Flame Graph Rendered from Benchmark Data</div>
              <div style={{ height: 420, border: '1px solid var(--line)', borderRadius: 4, display: 'flex', flexDirection: 'column' }}>
                <FlameGraph index={flame} unit="nanos" search="" />
              </div>
            </>
          )}
        </div>
      </main>
    </div>
  )
}
