import { SEARCH_HIGHLIGHT, colorForFrame } from './colors'
import type { FlameIndex } from './flame'
import { firstFrameAfter } from './flame'
import { shortenMethod } from './format'

export const ROW_H = 18
const MIN_DRAW_WIDTH = 0.35 // Skip sub-pixel frames too narrow to be visible.
const TEXT_MIN_WIDTH = 26
const CHAR_W = 6.05 // Approximate character width for 11px monospace; an order of magnitude faster than measureText.
export const FLAME_FONT = '11px ui-monospace, SFMono-Regular, Menlo, Consolas, monospace'

export interface DrawOptions {
  cssW: number
  cssH: number
  view: { start: number; end: number }
  baseDepth: number
  depthOffset: number
  searchLower: string
  /** Flat index of the hovered frame, or -1 if none. */
  hover?: number
}

export interface DrawResult {
  drawn: number
  scanned: number
  ms: number
}

/**
 * Core Flame Graph canvas renderer. Extracted into its own module so the Render Benchmark
 * page exercises the exact same code path as the live Flame Graph view.
 */
export function drawFlame(ctx: CanvasRenderingContext2D, index: FlameIndex, o: DrawOptions): DrawResult {
  const t0 = performance.now()
  ctx.fillStyle = '#0e1013'
  ctx.fillRect(0, 0, o.cssW, o.cssH)
  ctx.font = FLAME_FONT
  ctx.textBaseline = 'middle'

  const span = o.view.end - o.view.start || 1
  const scale = o.cssW / span
  const startDepth = o.baseDepth + Math.floor(o.depthOffset)
  let drawn = 0
  let scanned = 0

  // Evaluate search matches once per unique frame name instead of per rectangle on every repaint.
  let hitByName: Uint8Array | null = null
  if (o.searchLower !== '') {
    hitByName = new Uint8Array(index.names.length)
    for (let i = 0; i < index.names.length; i++) {
      if (index.names[i].toLowerCase().includes(o.searchLower)) hitByName[i] = 1
    }
  }

  for (let d = startDepth; d <= index.maxDepth; d++) {
    const y = (d - o.baseDepth - o.depthOffset) * ROW_H
    if (y >= o.cssH) break
    const end = index.depthStart[d + 1]
    if (end <= index.depthStart[d]) continue

    for (let i = firstFrameAfter(index, d, o.view.start); i < end; i++) {
      const fStart = index.start[i]
      if (fStart >= o.view.end) break
      scanned++
      const w = index.width[i] * scale
      if (w < MIN_DRAW_WIDTH) continue
      const x0 = (fStart - o.view.start) * scale

      const nid = index.nameId[i]
      const matched = hitByName !== null && hitByName[nid] === 1
      const name = index.names[nid]
      ctx.fillStyle = matched ? SEARCH_HIGHLIGHT : colorForFrame(name)
      // Leave a 0.6px horizontal gap to visually separate adjacent frames.
      ctx.fillRect(x0, y, Math.max(w - 0.6, MIN_DRAW_WIDTH), ROW_H - 1)
      drawn++

      if (w > TEXT_MIN_WIDTH) {
        const room = Math.floor((w - 8) / CHAR_W)
        if (room >= 3) {
          const label = shortenMethod(name)
          ctx.fillStyle = matched ? '#ffffff' : '#e6ebf3'
          ctx.fillText(label.length > room ? label.slice(0, Math.max(1, room - 1)) + '…' : label, x0 + 4, y + ROW_H / 2)
        }
      }
    }
  }

  const h = o.hover ?? -1
  if (h >= 0 && h < index.count) {
    const x0 = (index.start[h] - o.view.start) * scale
    const y = (index.depth[h] - o.baseDepth - o.depthOffset) * ROW_H
    ctx.strokeStyle = '#ffffff'
    ctx.lineWidth = 1
    ctx.strokeRect(Math.max(x0, 0.5) - 0.5, y - 0.5, Math.max(index.width[h] * scale, 2), ROW_H)
  }

  return { drawn, scanned, ms: performance.now() - t0 }
}
