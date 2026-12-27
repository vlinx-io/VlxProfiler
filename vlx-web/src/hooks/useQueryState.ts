import { useCallback } from 'react'
import { useSearchParams } from 'react-router-dom'

/**
 * Store a piece of state in a URL query parameter.
 * Keeping filter and sort state in the URL preserves it across reloads and makes views shareable.
 */
export function useQueryState(
  key: string,
  defaultValue: string,
): [string, (v: string) => void] {
  const [params, setParams] = useSearchParams()
  const value = params.get(key) ?? defaultValue

  const set = useCallback(
    (v: string) => {
      setParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          // Omit the parameter when it equals the default value to keep the URL clean
          if (v === defaultValue) next.delete(key)
          else next.set(key, v)
          return next
        },
        { replace: true },
      )
    },
    [key, defaultValue, setParams],
  )

  return [value, set]
}

/**
 * Update multiple query parameters atomically.
 *
 * Calling two separate {@link useQueryState} setters back-to-back triggers two navigations,
 * and the second call still reads the previous URL before the first update has committed,
 * overwriting the first change. For example, double-clicking an endpoint in the probe view
 * needs to filter by that endpoint and switch to the SQL list simultaneously; doing both in
 * one patch avoids dropping the filter.
 *
 * Pass an empty string to remove a parameter.
 */
export function useQueryPatch(): (patch: Record<string, string>) => void {
  const [, setParams] = useSearchParams()
  return useCallback(
    (patch: Record<string, string>) => {
      setParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          for (const [key, value] of Object.entries(patch)) {
            if (value === '') next.delete(key)
            else next.set(key, value)
          }
          return next
        },
        { replace: true },
      )
    },
    [setParams],
  )
}
