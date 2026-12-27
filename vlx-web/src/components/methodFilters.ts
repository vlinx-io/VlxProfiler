import { useCallback, useEffect } from 'react'
import { useSearchParams } from 'react-router-dom'
import type { MethodFilterRule, MethodFilterType } from '../api/types'

/**
 * Frontend persistence for method filters.
 *
 * Rules are stored in the URL `filters` query parameter using the same syntax as the backend
 * (see docs/http-api.md section 2.2) so filtered links can be refreshed and shared with exact fidelity.
 *
 * A per-session copy is also kept in localStorage so navigating across CPU views via the sidebar
 * preserves active filters even though sidebar links omit query parameters. Whenever the URL
 * already contains a `filters` value, the URL always takes precedence.
 */

const KEY_PREFIX = 'vlx.methodFilters.'

export function loadStoredFilters(sessionId: string): string {
  try {
    return localStorage.getItem(KEY_PREFIX + sessionId) ?? ''
  } catch {
    // localStorage may throw in private browsing; ignore and fall back to empty filters.
    return ''
  }
}

function storeFilters(sessionId: string, value: string) {
  try {
    if (value) localStorage.setItem(KEY_PREFIX + sessionId, value)
    else localStorage.removeItem(KEY_PREFIX + sessionId)
  } catch {
    // Ignore storage errors (e.g., private browsing or quota limits).
  }
}

/**
 * Returns the active method filter string for the current session, ready to pass to API calls.
 *
 * @param sync Pass false to disable restoring from localStorage into the URL (used by the
 *             Method Filters editor page itself so URL state is not overwritten on entry).
 */
export function useMethodFilters(sessionId: string, sync = true): [string, (v: string) => void] {
  const [params, setParams] = useSearchParams()
  const fromUrl = params.get('filters') ?? ''

  useEffect(() => {
    if (!sync || fromUrl) return
    const stored = loadStoredFilters(sessionId)
    if (!stored) return
    setParams(
      (prev) => {
        const next = new URLSearchParams(prev)
        next.set('filters', stored)
        return next
      },
      { replace: true },
    )
  }, [sync, fromUrl, sessionId, setParams])

  const set = useCallback(
    (value: string) => {
      storeFilters(sessionId, value)
      setParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          if (value) next.set('filters', value)
          else next.delete('filters')
          return next
        },
        { replace: true },
      )
    },
    [sessionId, setParams],
  )

  return [fromUrl, set]
}

/** Parses `profiled:com.example;compact:org.spring` into a rule list, skipping invalid entries. */
export function parseFilters(text: string): MethodFilterRule[] {
  if (!text) return []
  const out: MethodFilterRule[] = []
  for (const piece of text.split(/[;\n]/)) {
    const item = piece.trim()
    if (!item) continue
    const colon = item.indexOf(':')
    if (colon <= 0 || colon === item.length - 1) continue
    const type = normalizeType(item.slice(0, colon).trim())
    if (!type) continue
    out.push({ type, pattern: item.slice(colon + 1).trim() })
  }
  return out
}

export function formatFilters(rules: MethodFilterRule[]): string {
  return rules
    .filter((r) => r.pattern.trim() !== '')
    .map((r) => `${r.type}:${r.pattern.trim()}`)
    .join(';')
}

function normalizeType(text: string): MethodFilterType | null {
  switch (text.toLowerCase()) {
    case 'p':
    case 'profiled':
      return 'profiled'
    case 'c':
    case 'compact':
      return 'compact'
    case 'i':
    case 'ignored':
      return 'ignored'
    default:
      return null
  }
}

/**
 * Default disposition for classes that match no rule, derived from the inverse of the first rule
 * following JProfiler conventions (see docs/http-api.md section 2.2).
 */
export function defaultVerdict(rules: MethodFilterRule[]): MethodFilterType {
  if (rules.length === 0) return 'profiled'
  return rules[0].type === 'profiled' ? 'compact' : 'profiled'
}

/** Returns the index of the first rule matching `className`, or -1 if none match. */
export function matchedRule(rules: MethodFilterRule[], className: string): number {
  for (let i = 0; i < rules.length; i++) {
    if (matchPattern(rules[i].pattern, className)) return i
  }
  return -1
}

/** Prefix match when no wildcards are present; full-string wildcard match for `*` or `?`, matching backend MethodFilter. */
export function matchPattern(pattern: string, name: string): boolean {
  if (!pattern) return false
  if (!pattern.includes('*') && !pattern.includes('?')) return name.startsWith(pattern)
  let p = 0
  let n = 0
  let starP = -1
  let starN = -1
  while (n < name.length) {
    if (p < pattern.length && (pattern[p] === '?' || pattern[p] === name[n])) {
      p++
      n++
    } else if (p < pattern.length && pattern[p] === '*') {
      starP = p++
      starN = n
    } else if (starP >= 0) {
      p = starP + 1
      n = ++starN
    } else {
      return false
    }
  }
  while (p < pattern.length && pattern[p] === '*') p++
  return p === pattern.length
}

/** Common compact preset: collapses JDK and popular framework packages while keeping application code expanded. */
export const COMMON_COMPACT_PRESET: MethodFilterRule[] = [
  'java.',
  'javax.',
  'jdk.',
  'sun.',
  'com.sun.',
  'kotlin.',
  'org.springframework.',
  'org.apache.',
  'org.hibernate.',
  'io.netty.',
  'ch.qos.logback.',
  'org.slf4j.',
  'com.fasterxml.jackson.',
].map((pattern) => ({ type: 'compact' as MethodFilterType, pattern }))
