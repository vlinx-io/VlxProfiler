import { useCallback, useEffect, useRef, useState } from 'react'

export interface AsyncState<T> {
  data: T | null
  loading: boolean
  error: string | null
  /** Request round-trip duration in milliseconds, displayed on views to help diagnose latency. */
  elapsedMs: number
  reload: () => void
}

/**
 * Generic async data fetching hook that re-runs whenever `deps` change.
 * Uses a monotonically increasing sequence number to discard stale responses when
 * filters change rapidly, preventing out-of-order responses from flashing old data.
 */
export function useAsync<T>(fn: () => Promise<T>, deps: unknown[]): AsyncState<T> {
  const [data, setData] = useState<T | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  const [elapsedMs, setElapsedMs] = useState(0)
  const [tick, setTick] = useState(0)
  const seq = useRef(0)
  const fnRef = useRef(fn)
  fnRef.current = fn

  useEffect(() => {
    const my = ++seq.current
    setLoading(true)
    setError(null)
    const started = performance.now()
    fnRef
      .current()
      .then((d) => {
        if (my !== seq.current) return
        setData(d)
        setElapsedMs(performance.now() - started)
        setLoading(false)
      })
      .catch((e: unknown) => {
        if (my !== seq.current) return
        setError(e instanceof Error ? e.message : String(e))
        setLoading(false)
      })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick])

  const reload = useCallback(() => setTick((t) => t + 1), [])
  return { data, loading, error, elapsedMs, reload }
}
