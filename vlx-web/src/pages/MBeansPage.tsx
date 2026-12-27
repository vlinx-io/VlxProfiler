import { useEffect, useMemo, useState } from 'react'
import { api } from '../api/client'
import type { MBeanAttribute, MBeanNotification, MBeanOperation, MBeanRef } from '../api/types'
import { useSession } from '../components/SessionShell'
import { PageHead, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'

/** Group MBeans into a collapsible domain tree because real JVMs often register hundreds. */
function groupByDomain(beans: MBeanRef[]): Map<string, MBeanRef[]> {
  const map = new Map<string, MBeanRef[]>()
  for (const bean of beans) {
    const list = map.get(bean.domain) ?? []
    list.push(bean)
    map.set(bean.domain, list)
  }
  return map
}

/** Strip the leading domain prefix so each tree item shows only the key properties. */
function shortName(bean: MBeanRef): string {
  const colon = bean.name.indexOf(':')
  return colon < 0 ? bean.name : bean.name.slice(colon + 1)
}

export default function MBeansPage() {
  const s = useSession()
  const [selected, setSelected] = useQueryState('bean', '')
  const [openDomains, setOpenDomains] = useState<Set<string>>(new Set(['java.lang']))
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const [reloadKey, setReloadKey] = useState(0)
  const [subscribed, setSubscribed] = useState<Set<string>>(new Set())
  const [notifications, setNotifications] = useState<MBeanNotification[]>([])
  const [dropped, setDropped] = useState(0)

  const list = useAsync(() => api.mbeans(s.id), [s.id])
  const detail = useAsync(
    () => (selected ? api.mbeanInfo(s.id, selected) : Promise.resolve(null)),
    [s.id, selected, reloadKey],
  )

  // Poll only while subscribed to at least one MBean; polling when empty wastes requests
  // and the endpoint drains on read.
  useEffect(() => {
    if (subscribed.size === 0) return
    let stop = false
    const tick = async () => {
      try {
        const result = await api.mbeanNotifications(s.id)
        if (stop || !result.ok) return
        setDropped(result.dropped)
        if (result.notifications.length > 0) {
          // Keep newest first, capped at 200 items -- this view is for live inspection,
          // not a persistent log archive.
          setNotifications((prev) => [...result.notifications].reverse().concat(prev).slice(0, 200))
        }
      } catch {
        // Wait for the next interval rather than retrying immediately, because the
        // drain-on-read endpoint could drop a batch on an overlapping retry.
      }
    }
    const timer = window.setInterval(tick, 2000)
    tick()
    return () => {
      stop = true
      window.clearInterval(timer)
    }
  }, [s.id, subscribed.size])

  const domains = useMemo(
    () => (list.data?.beans ? groupByDomain(list.data.beans) : new Map<string, MBeanRef[]>()),
    [list.data],
  )

  const readOnly = list.data?.readOnly || detail.data?.readOnly || false

  const toggleDomain = (domain: string) => {
    const next = new Set(openDomains)
    if (next.has(domain)) next.delete(domain)
    else next.add(domain)
    setOpenDomains(next)
  }

  const write = async (attr: MBeanAttribute) => {
    const current = attr.value ?? ''
    const value = window.prompt(
      `New value for ${attr.name} (type ${attr.type}):\n\nThis modifies the live target process.`,
      current,
    )
    if (value === null || value === current) return
    setBusy(true)
    setNotice(null)
    try {
      const result = await api.mbeanWrite(s.id, selected, attr.name, value)
      setNotice(
        result.ok
          ? { ok: true, text: `${attr.name} is now ${result.value}` }
          : { ok: false, text: result.error ?? 'Failed to update attribute' },
      )
      if (result.ok) setReloadKey((k) => k + 1)
    } catch (e) {
      setNotice({ ok: false, text: e instanceof Error ? e.message : String(e) })
    } finally {
      setBusy(false)
    }
  }

  const toggleSubscribe = async () => {
    setBusy(true)
    setNotice(null)
    try {
      const on = subscribed.has(selected)
      const result = on
        ? await api.mbeanUnsubscribe(s.id, selected)
        : await api.mbeanSubscribe(s.id, selected)
      if (!result.ok) {
        setNotice({ ok: false, text: result.error ?? 'Failed to update subscription' })
        return
      }
      const next = new Set(subscribed)
      if (on) next.delete(selected)
      else next.add(selected)
      setSubscribed(next)
      setNotice({ ok: true, text: on ? 'Unsubscribed' : 'Subscribed; notifications will appear below' })
    } catch (e) {
      setNotice({ ok: false, text: e instanceof Error ? e.message : String(e) })
    } finally {
      setBusy(false)
    }
  }

  const invoke = async (op: MBeanOperation) => {
    const name = op.name
    // Prompt for each parameter in order with its declared Java type
    const args: string[] = []
    for (const param of op.parameters) {
      const value = window.prompt(`Parameter ${param.name} for ${name} (type ${param.type}):`, '')
      if (value === null) return
      args.push(value)
    }
    const shown = args.length > 0 ? `${name}(${args.join(', ')})` : name
    if (!window.confirm(`Invoke ${shown}?\n\nThis executes an operation on the live target process.`)) return
    setBusy(true)
    setNotice(null)
    try {
      const result = await api.mbeanInvoke(s.id, selected, name, args)
      setNotice(
        result.ok
          ? { ok: true, text: `${name} returned: ${result.result}` }
          : { ok: false, text: result.error ?? 'Failed to invoke operation' },
      )
      if (result.ok) setReloadKey((k) => k + 1)
    } catch (e) {
      setNotice({ ok: false, text: e instanceof Error ? e.message : String(e) })
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="page">
      <PageHead
        title="MBeans"
        note={
          list.data
            ? `${list.data.count} MBeans across ${domains.size} domains${
                list.data.truncated ? ' (truncated to first batch)' : ''
              }`
            : undefined
        }
      >
        {readOnly && <span className="chip warn">Read-Only</span>}
        <button className="btn" onClick={() => setReloadKey((k) => k + 1)} disabled={!selected}>
          Refresh
        </button>
      </PageHead>

      {readOnly && (
        <div className="notice" style={{ margin: '0 12px' }}>
          This agent was attached with mbeanreadonly=true; attributes cannot be modified and
          operations cannot be invoked. Reattach without that flag to enable writes.
        </div>
      )}

      <div className="mbean-layout">
        <div className="mbean-list">
          <StateView loading={list.loading} error={list.error} empty={false} />
          {list.data && !list.data.ok && (
            <div className="notice error" style={{ margin: 8 }}>
              {list.data.error}
            </div>
          )}
          {[...domains.entries()].map(([domain, beans]) => (
            <div key={domain}>
              <button
                className="btn ghost"
                style={{ width: '100%', textAlign: 'left', border: 'none' }}
                onClick={() => toggleDomain(domain)}
              >
                {openDomains.has(domain) ? '▾' : '▸'} {domain}
                <span className="dim"> ({beans.length})</span>
              </button>
              {openDomains.has(domain) &&
                beans.map((bean) => (
                  <button
                    key={bean.name}
                    className={`btn ghost${bean.name === selected ? ' primary' : ''}`}
                    style={{
                      width: '100%',
                      textAlign: 'left',
                      border: 'none',
                      paddingLeft: 24,
                      fontSize: 12,
                    }}
                    title={bean.name}
                    onClick={() => setSelected(bean.name)}
                  >
                    {shortName(bean)}
                  </button>
                ))}
            </div>
          ))}
        </div>

        <div className="page-scroll" style={{ flex: 1 }}>
          {!selected && <div className="notice">Select an MBean from the list on the left.</div>}
          {selected && (
            <>
              <StateView loading={detail.loading} error={detail.error} empty={false} />
              {detail.data && !detail.data.ok && (
                <div className="notice error">{detail.data.error}</div>
              )}
              {notice && (
                <div className={`notice${notice.ok ? '' : ' error'}`} style={{ marginBottom: 8 }}>
                  {notice.text}
                  <button
                    className="btn ghost"
                    style={{ marginLeft: 8 }}
                    onClick={() => setNotice(null)}
                  >
                    Dismiss
                  </button>
                </div>
              )}
              {detail.data?.ok && (
                <>
                  <div className="section-title">{detail.data.name}</div>
                  <div className="dim" style={{ fontSize: 12, paddingBottom: 8 }}>
                    {detail.data.className}
                    {detail.data.description ? ` · ${detail.data.description}` : ''}
                  </div>

                  <div className="toolbar" style={{ borderTop: 'none' }}>
                    <button className="btn" disabled={busy} onClick={toggleSubscribe}>
                      {subscribed.has(selected) ? 'Unsubscribe' : 'Subscribe to Notifications'}
                    </button>
                    {subscribed.size > 0 && (
                      <span className="dim">Subscribed to {subscribed.size}</span>
                    )}
                  </div>

                  <div className="section-title">Attributes</div>
                  <table className="tbl">
                    <thead>
                      <tr>
                        <th>Name</th>
                        <th>Type</th>
                        <th>Value</th>
                        <th style={{ width: 70 }} />
                      </tr>
                    </thead>
                    <tbody>
                      {detail.data.attributes.map((attr) => (
                        <tr key={attr.name}>
                          <td title={attr.description}>{attr.name}</td>
                          <td className="dim">{attr.type}</td>
                          <td className={attr.error ? 'bad' : undefined}>
                            {attr.error ? `Failed to read: ${attr.error}` : attr.value}
                          </td>
                          <td>
                            {attr.writable && (
                              <button
                                className="btn ghost"
                                disabled={busy || readOnly}
                                title={readOnly ? 'This agent is read-only' : undefined}
                                onClick={() => write(attr)}
                              >
                                Edit
                              </button>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>

                  {detail.data.operations.length > 0 && (
                    <>
                      <div className="section-title">Operations</div>
                      <table className="tbl">
                        <thead>
                          <tr>
                            <th>Name</th>
                            <th>Return Type</th>
                            <th>Parameters</th>
                            <th style={{ width: 70 }} />
                          </tr>
                        </thead>
                        <tbody>
                          {detail.data.operations.map((op, i) => (
                            <tr key={`${op.name}-${i}`}>
                              <td title={op.description}>{op.name}</td>
                              <td className="dim">{op.returnType}</td>
                              <td className="dim">
                                {op.parameters.map((p) => p.type).join(', ') || 'None'}
                              </td>
                              <td>
                                <button
                                  className="btn ghost"
                                  disabled={busy || readOnly || !op.callable}
                                  title={
                                    !op.callable
                                      ? 'Parameters cannot be entered as plain text (non-primitive/non-string types)'
                                      : readOnly
                                        ? 'This agent is read-only'
                                        : undefined
                                  }
                                  onClick={() => invoke(op)}
                                >
                                  Invoke
                                </button>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </>
                  )}
                  {(notifications.length > 0 || subscribed.size > 0) && (
                    <>
                      <div className="section-title">
                        Notifications
                        {dropped > 0 && (
                          <span className="bad" style={{ marginLeft: 8, fontSize: 12 }}>
                            Agent queue full; dropped {dropped} notifications
                          </span>
                        )}
                      </div>
                      {notifications.length === 0 ? (
                        <div className="notice">Subscribed; waiting for notifications.</div>
                      ) : (
                        <table className="tbl">
                          <thead>
                            <tr>
                              <th style={{ width: 160 }}>Source</th>
                              <th style={{ width: 180 }}>Type</th>
                              <th>Message</th>
                            </tr>
                          </thead>
                          <tbody>
                            {notifications.map((n, i) => (
                              <tr key={`${n.bean}-${n.sequence}-${i}`}>
                                <td className="dim" title={n.bean}>
                                  {n.bean.split(':').pop()}
                                </td>
                                <td>{n.type}</td>
                                <td>
                                  {n.message}
                                  {n.userData && (
                                    <span className="dim"> · {n.userData}</span>
                                  )}
                                </td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      )}
                    </>
                  )}
                </>
              )}
            </>
          )}
        </div>
      </div>
    </div>
  )
}
