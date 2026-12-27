import { useMemo } from 'react'
import { api } from '../api/client'
import { NotEnough, useCompare } from '../components/CompareShell'
import CompareSides, { CompareLegend } from '../components/CompareSides'
import DiffBar, { signed } from '../components/DiffBar'
import { Field, PageHead, Select, StateView } from '../components/common'
import { useAsync } from '../hooks/useAsync'
import { useQueryState } from '../hooks/useQueryState'
import { formatValue } from '../utils/format'

/**
 * Probe Hot Spots comparison: compare invocation counts and durations of the same SQL or probe
 * payload before and after a change.
 *
 * Useful for diagnosing database regressions that CPU sampling misses while threads wait on I/O.
 * Count and average duration delta are separated so slower queries can be distinguished from
 * N+1 query regressions. Probes are filtered by name rather than snapshot-local probe ID.
 */
export default function CompareProbeHotspotsPage() {
  const { ids, nameOf } = useCompare()
  const [probe, setProbe] = useQueryState('probe', '')
  const enough = ids.length >= 2

  // Populate probe dropdown from the baseline snapshot; probes only present in the current
  // snapshot can still be queried via the URL probe parameter.
  const { data: probeList } = useAsync(
    () => (enough ? api.probes(ids[0]) : Promise.resolve(null)),
    [ids.join(',')],
  )

  const probeOptions = useMemo(() => {
    const options = [{ value: '', label: 'All Probes' }]
    for (const p of probeList?.probes ?? []) {
      if (p.name) options.push({ value: p.name, label: p.displayName || p.name })
    }
    return options
  }, [probeList])

  const { data, loading, error, elapsedMs } = useAsync(
    () =>
      enough
        ? api.compareProbeHotspots(ids[0], ids[1], { probe: probe || undefined, limit: 300 })
        : Promise.resolve(null),
    [ids.join(','), probe],
  )

  if (!enough) {
    return (
      <div className="page">
        <PageHead title="Probe Hot Spots Comparison" />
        <div className="page-scroll">
          <NotEnough ids={ids} />
        </div>
      </div>
    )
  }

  return (
    <div className="page">
      <PageHead
        title="Probe Hot Spots Comparison"
        note={data ? `${data.total} payloads differ · fetched in ${elapsedMs.toFixed(0)}ms` : undefined}
      >
        <CompareLegend />
      </PageHead>

      <div className="toolbar">
        <CompareSides a={nameOf(ids[0])} b={nameOf(ids[1])} />
        <Field label="Probe">
          <Select value={probe} onChange={setProbe} options={probeOptions} />
        </Field>
      </div>

      <div className="page-scroll">
        <StateView loading={loading} error={error} />
        {data && data.total === 0 && (
          <div className="notice">
            No probe data in these snapshots. Attach the Java agent with probes enabled (for example,
            <code>probes=jdbc:http</code>) when capturing snapshots.
          </div>
        )}
        {data && data.total > 0 && (
          <>
            <div className="notice" style={{ padding: '2px 0 8px' }}>
              Total {formatValue(data.totalBefore, 'nanos')} → {formatValue(data.totalAfter, 'nanos')} (
              {signed(data.totalAfter - data.totalBefore, 'nanos')}), invocations{' '}
              {data.countBefore.toLocaleString('en-US')} → {data.countAfter.toLocaleString('en-US')}
            </div>
            <div className="table-scroll" tabIndex={0} role="region" aria-label="Probe comparison table">
            <table className="tbl">
              <thead>
                <tr>
                  <th>Payload</th>
                  <th style={{ width: 90 }}>Probe</th>
                  <th className="num" style={{ width: 110 }}>
                    Count
                  </th>
                  <th className="num" style={{ width: 100 }}>
                    Avg Delta
                  </th>
                  <th style={{ width: 260 }}>Total Duration Delta</th>
                </tr>
              </thead>
              <tbody>
                {data.groups.map((g) => (
                  <tr key={g.payload}>
                    <td title={g.payload}>{g.payload}</td>
                    <td className="dim">{g.probeName}</td>
                    <td className="num">
                      {g.countBefore.toLocaleString('en-US')} → {g.countAfter.toLocaleString('en-US')}
                    </td>
                    <td className="num">{signed(g.avgDelta, 'nanos')}</td>
                    <td>
                      <DiffBar
                        value={g.totalDelta}
                        scale={data.maxAbsTotalDelta}
                        unit="nanos"
                        presence={g.presence}
                        width={150}
                      />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
            </div>
          </>
        )}
      </div>
    </div>
  )
}
