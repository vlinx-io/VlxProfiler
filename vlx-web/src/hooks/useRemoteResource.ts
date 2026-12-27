import { useEffect, useRef, useState } from 'react'

/** Clear stale data on request failure or key change so outdated configuration is never shown as current authoritative state. */
export function useRemoteResource<T>(key: string, load: () => Promise<T>, refresh = 0) {
  const [state, setState] = useState<{ key: string; data: T | null; error: string | null; loading: boolean }>({ key, data: null, error: null, loading: true })
  const current = useRef(load)
  current.current = load
  useEffect(() => {
    let active = true
    setState(previous => previous.key === key ? { ...previous, error: null, loading: true } : { key, data: null, error: null, loading: true })
    current.current().then(data => {
      if (active) setState({ key, data, error: null, loading: false })
    }).catch((error: unknown) => {
      if (active) setState({ key, data: null, error: error instanceof Error ? error.message : String(error), loading: false })
    })
    return () => { active = false }
  }, [key, refresh])
  return state.key === key ? state : { key, data: null, error: null, loading: true }
}
