import { useCallback, useEffect, useRef, useState } from 'react'
import type { LiveCommand, LiveLogLine, LiveState } from '../api/types'

/** Maximum points retained for live telemetry charts (~10 minutes at 5 points/sec). */
const MAX_POINTS = 3000
/** Maximum number of live log lines retained in memory. */
const MAX_LOGS = 200

export interface LivePoint {
  channel: number
  timeNanos: number
  value: number
}

export interface LiveSessionState {
  /** Whether the WebSocket is open (distinct from `state.connected`, which tracks the agent connection). */
  socketOpen: boolean
  /** Live session state reported by the server; always null for offline snapshots. */
  state: LiveState | null
  /** True when this session is an offline snapshot with no live channel. */
  offline: boolean
  points: LivePoint[]
  logs: LiveLogLine[]
  /** Most recent error message (for example, when a live command is rejected). */
  error: string | null
  send: (cmd: LiveCommand, arg?: string) => void
  clearError: () => void
}

/**
 * Connects to a session's live WebSocket channel.
 *
 * <p>Connecting to an offline snapshot does not raise an error: the server replies with
 * a `kind` message indicating an offline snapshot, setting `offline = true` so the page
 * can hide live controls instead of displaying inactive buttons.
 *
 * <p>Automatically reconnects on disconnect with exponential backoff capped at 30 seconds
 * to avoid flooding logs when the server is unreachable.
 */
export function useLiveSession(sessionId: string): LiveSessionState {
  const [socketOpen, setSocketOpen] = useState(false)
  const [state, setState] = useState<LiveState | null>(null)
  const [offline, setOffline] = useState(false)
  const [points, setPoints] = useState<LivePoint[]>([])
  const [logs, setLogs] = useState<LiveLogLine[]>([])
  const [error, setError] = useState<string | null>(null)
  const socketRef = useRef<WebSocket | null>(null)
  const retryRef = useRef(1000)
  const closedRef = useRef(false)

  useEffect(() => {
    closedRef.current = false
    setState(null)
    setOffline(false)
    setPoints([])
    setLogs([])

    let timer: number | undefined

    const connect = () => {
      if (closedRef.current) return
      const scheme = location.protocol === 'https:' ? 'wss' : 'ws'
      const socket = new WebSocket(`${scheme}://${location.host}/ws/sessions/${sessionId}`)
      socketRef.current = socket

      socket.onopen = () => {
        setSocketOpen(true)
        retryRef.current = 1000
      }

      socket.onmessage = (event) => {
        let message: Record<string, unknown>
        try {
          message = JSON.parse(event.data as string)
        } catch {
          return
        }
        switch (message.type) {
          case 'state':
            setState(message as unknown as LiveState)
            break
          case 'kind':
            // Offline snapshot: no live data stream and no control commands accepted.
            setOffline(true)
            break
          case 'telemetry': {
            const incoming = (message.points as [number, number, number][]) ?? []
            setPoints((prev) => {
              const next = prev.concat(
                incoming.map(([channel, timeNanos, value]) => ({ channel, timeNanos, value })),
              )
              return next.length > MAX_POINTS ? next.slice(next.length - MAX_POINTS) : next
            })
            break
          }
          case 'stats':
            setState((prev) =>
              prev
                ? {
                    ...prev,
                    durationNanos: message.timeNanos as number,
                    agentDropped: message.agentDropped as number,
                    serverDropped: message.serverDropped as number,
                    serverBufferPermyriad: message.serverBufferPermyriad as number,
                  }
                : prev,
            )
            break
          case 'log':
            setLogs((prev) => {
              const next = prev.concat({
                level: message.level as LiveLogLine['level'],
                timeNanos: message.timeNanos as number,
                text: message.text as string,
              })
              return next.length > MAX_LOGS ? next.slice(next.length - MAX_LOGS) : next
            })
            break
          case 'disconnected':
            setState((prev) =>
              prev ? { ...prev, connected: false, disconnectReason: message.reason as string } : prev,
            )
            break
          case 'commandReply':
            if (message.ok === false) setError(message.text as string)
            break
          case 'error':
            setError(message.text as string)
            break
          default:
            break
        }
      }

      socket.onclose = () => {
        setSocketOpen(false)
        socketRef.current = null
        if (closedRef.current) return
        // Reconnect with exponential backoff to avoid spamming errors while the server is down.
        timer = window.setTimeout(connect, retryRef.current)
        retryRef.current = Math.min(retryRef.current * 2, 30_000)
      }

      socket.onerror = () => {
        // onclose always follows onerror, so reconnection is handled there.
      }
    }

    connect()
    return () => {
      closedRef.current = true
      if (timer) window.clearTimeout(timer)
      socketRef.current?.close()
      socketRef.current = null
    }
  }, [sessionId])

  const send = useCallback((cmd: LiveCommand, arg?: string) => {
    const socket = socketRef.current
    if (!socket || socket.readyState !== WebSocket.OPEN) {
      setError('Live channel is disconnected; unable to send command.')
      return
    }
    socket.send(JSON.stringify({ type: 'command', cmd, arg: arg ?? '' }))
  }, [])

  const clearError = useCallback(() => setError(null), [])

  return { socketOpen, state, offline, points, logs, error, send, clearError }
}
