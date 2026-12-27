import { packageOf } from './format'

// Color Flame Graph frames deterministically by package name so frames from the same
// package cluster visually without maintaining a static color table.

const cache = new Map<string, string>()

function hashString(s: string): number {
  let h = 2166136261
  for (let i = 0; i < s.length; i++) h = Math.imul(h ^ s.charCodeAt(i), 16777619)
  return h >>> 0
}

/** Top-level package sets base hue; sub-packages drift slightly with fixed dark-theme saturation/lightness. */
export function colorForFrame(name: string): string {
  let c = cache.get(name)
  if (c) return c
  const pkg = packageOf(name)
  const top = pkg.split('.').slice(0, 2).join('.')
  const baseHue = hashString(top || name) % 360
  const drift = (hashString(pkg) % 24) - 12
  const hue = (baseHue + drift + 360) % 360
  // Mute JDK packages to slate-gray so application frames stand out visually.
  const isJdk = /^(java|javax|jdk|sun|com\.sun)\b/.test(pkg)
  c = isJdk ? `hsl(${210 + (drift % 10)}, 12%, ${38 + (hashString(pkg) % 8)}%)` : `hsl(${hue}, 46%, ${40 + (hashString(name) % 10)}%)`
  cache.set(name, c)
  return c
}

/** Highlight color for search-matched frames, distinct from package palette hues. */
export const SEARCH_HIGHLIGHT = '#e84fa0'
