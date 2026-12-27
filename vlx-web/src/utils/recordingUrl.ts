import type { CallTracerEvent } from '../api/types'

export function recordingHref(path: string, params: URLSearchParams, changes: Record<string, string | null>) {
  const next = new URLSearchParams(params)
  for (const [key, value] of Object.entries(changes)) value === null || value === '' ? next.delete(key) : next.set(key, value)
  return `${path}${next.size ? `?${next}` : ''}`
}
/** Groups only the current bounded page returned by the backend; grouping is not a server-side filter or query. */
export function groupTracerPage(events: CallTracerEvent[], by: string) {
  const groups = new Map<string, { label: string; events: CallTracerEvent[] }>()
  for (const e of events) {
    const key = by === 'thread' ? e.threadId : by === 'class' ? e.className : by === 'method' ? String(e.methodId) : 'page'
    const label = by === 'thread' ? `${e.threadName ?? 'Unnamed thread'} · ${e.threadId}` : by === 'class' ? e.className : by === 'method' ? `${e.className}.${e.methodName}${e.descriptor}` : 'Current page events'
    if (!groups.has(key)) groups.set(key, { label, events: [] })
    groups.get(key)!.events.push(e)
  }
  return [...groups].map(([id, group]) => ({ id, ...group }))
}
