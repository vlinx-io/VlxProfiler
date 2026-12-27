import { useState } from 'react'
import { api } from '../api/client'
import type { SamplingQuality } from '../api/types'
import { useAsync } from '../hooks/useAsync'

/**
 * Top banner in CPU views showing how much of the sampling run was captured.
 *
 * <p>Sampling inherently drops some events. Without reporting how much was lost,
 * users would draw conclusions from a Flame Graph without knowing how incomplete it is.
 * This bar is always shown: when coverage is high it provides reassurance;
 * when coverage is low it offers actionable next steps.
 *
 * <p>Handles all three states: metrics recorded with computable coverage,
 * metrics recorded without computable coverage, and metrics not recorded at all
 * (legacy snapshots, where it reports "unknown" rather than substituting 0).
 */
export default function SamplingQualityBar({ sessionId }: { sessionId: string }) {
  const { data, error } = useAsync(() => api.sampling(sessionId), [sessionId])
  const [open, setOpen] = useState(false)

  // Render nothing on fetch failure. This banner is supplementary and should not
  // display an error bar on every CPU page that distracts from the profiling data.
  if (error || !data) return null

  if (!data.recorded) {
    return (
      <div className="quality">
        <div className="quality-line">
          <span className="chip">Sampling coverage unknown</span>
          <span className="quality-text">
            This snapshot did not record sampling quality metrics, so sample loss cannot be determined.
          </span>
        </div>
      </div>
    )
  }

  const { coverage, lowThreshold } = data
  const low = coverage !== undefined && coverage < lowThreshold
  const biased = data.safepointBias === 'possible'

  return (
    <div className={`quality${low ? ' low' : ''}`}>
      <div className="quality-line">
        <span className={`chip${low ? ' warn' : ''}`}>
          {coverage === undefined ? 'Sampling coverage unknown' : `Sampling coverage ${pct(coverage)}`}
        </span>
        <span className="quality-text">{headline(data, low)}</span>
        <span className="spacer" />
        <button className="btn ghost" onClick={() => setOpen(!open)}>
          {open ? 'Hide Diagnostics' : 'Diagnostics'}
        </button>
      </div>

      {low && <Advice timer={isTimer(data)} />}
      {biased && <SafepointNote />}
      {open && <Diagnostics q={data} />}
    </div>
  )
}

/** The JVMTI sampler uses timer polling rather than signal delivery, so wording should reflect that. */
function isTimer(q: SamplingQuality): boolean {
  return q.sampler === 'jvmti' || q.safepointBias === 'possible'
}

function headline(q: SamplingQuality, low: boolean): string {
  const denominator = attempts(q)
  const got = q.counters.samplesRecorded
  if (q.coverage === undefined) {
    return Object.keys(q.counters).length > 0
      ? 'This snapshot recorded sampling counters, but coverage could not be computed.'
      : 'This snapshot did not record sampling coverage.'
  }
  if (denominator === undefined || got === undefined) {
    return low
      ? 'A significant portion of samples failed to capture a Java stack.'
      : 'Most samples captured a Java stack.'
  }
  const missed = Math.max(0, denominator - got)
  if (isTimer(q)) {
    return low
      ? `Of ${num(denominator)} timer-triggered rounds, ${num(missed)} failed to capture a stack.`
      : `Of ${num(denominator)} timer-triggered rounds, ${num(got)} captured a stack.`
  }
  if (low) {
    return `Of ${num(denominator)} samples delivered to Java threads, ${num(missed)} failed to capture a stack.`
  }
  return `Of ${num(denominator)} samples delivered to Java threads, ${num(got)} captured a stack.`
}

/**
 * Coverage denominator: signals received minus those delivered to non-Java threads.
 *
 * Matches the formula in docs/snapshot-format.md section 3.1. Turns a raw percentage
 * into concrete counts (e.g., "14,000 missed out of 20,000") for clearer interpretation.
 */
function attempts(q: SamplingQuality): number | undefined {
  const signals = q.counters.signalsReceived
  if (signals === undefined) return undefined
  const noIdentity = q.counters.noThreadIdentity ?? 0
  const notInJvm = q.traceFailedByCode.find((c) => c.code === -3)?.count ?? 0
  const n = signals - noIdentity - notInJvm
  return n > 0 ? n : undefined
}

/** Concrete remediation steps when sampling coverage is low. */
function Advice({ timer }: { timer: boolean }) {
  if (timer) {
    return (
      <div className="quality-advice">
        <p>
          The JVMTI sampler must bring threads to a safepoint before capturing stacks. Threads that are
          starting, exiting, or staying outside safepoints for extended periods cannot be captured in
          that round. Because dropped samples are not uniformly distributed, Hot Spots percentages may
          diverge from actual execution time.
        </p>
        <p>Capture another snapshot with a different sampler for more complete stacks:</p>
        <ul>
          <li>
            Change <code>sampler=jvmti</code> to <code>sampler=signal</code> in the agent options and
            compare. Signal-based sampling does not wait for safepoints and can capture stacks that
            JVMTI misses.
          </li>
        </ul>
      </div>
    )
  }
  return (
    <div className="quality-advice">
      <p>
        Very short methods and stub-heavy code commonly trigger this: threads are interrupted at
        instructions lacking unwind metadata, so stack walking fails. Because missed samples are not
        uniformly distributed, Flame Graph and Hot Spots shares may skew from true execution time.
      </p>
      <p>Capture another snapshot using one of these options for more complete stacks:</p>
      <ul>
        <li>
          Add <code>-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints</code> to the target JVM
          arguments so the JIT emits debug info at non-safepoint locations, improving stack unwinding.
          Its impact varies by workload; compare against this snapshot to verify.
        </li>
        <li>
          Switch the agent option to <code>sampler=jvmti</code> and compare side by side. It avoids
          unwind failures, making it easier to confirm which hot spots are genuine.
        </li>
      </ul>
    </div>
  )
}

/** Safepoint bias in JVMTI sampling is distinct from dropped samples and is explained separately. */
function SafepointNote() {
  return (
    <div className="quality-advice">
      <p>
        This snapshot was collected with the JVMTI sampler. While it does not drop stacks due to unwind
        failures, it can only sample at safepoints, which can bias hot spots toward safepoint locations.
        To measure the bias, switch <code>sampler=jvmti</code> to <code>sampler=signal</code> in the
        agent options and compare the two snapshots.
      </p>
    </div>
  )
}

function Diagnostics({ q }: { q: SamplingQuality }) {
  const c = q.counters
  return (
    <div className="quality-diag">
      {q.coverageRaw !== undefined && (
        <p>
          Raw coverage is {pct(q.coverageRaw)} (recorded samples / signals received). Signals are sent
          to the whole process and delivered by the kernel to an arbitrary thread, including GC, JIT,
          and VM threads that have no Java stack. The coverage above excludes those threads; the
          difference between the two numbers reflects them.
        </p>
      )}

      <dl className="kv">
        <Row label="Sampler" value={q.sampler === 'jvmti' ? 'JVMTI' : q.sampler === 'signal' ? 'Signal' : q.sampler} />
        <Row label="Signals received" value={maybeNum(c.signalsReceived)} />
        <Row label="Samples recorded" value={maybeNum(c.samplesRecorded)} />
        <Row label="Dropped (ring buffer full)" value={maybeNum(c.samplesDroppedBuffer)} />
        <Row label="No thread identity" value={maybeNum(c.noThreadIdentity)} />
        <Row label="Stack unwind failed" value={maybeNum(c.traceFailed)} />
        <Row label="Guarded by fault handler" value={maybeNum(c.backtraceGuarded)} />
      </dl>

      {q.traceFailedByCode.length > 0 && (
        <>
          <div className="section-title">Stack unwind failure reasons</div>
          <table className="tbl">
            <thead>
              <tr>
                <th style={{ width: 90 }}>Code</th>
                <th>Description</th>
                <th className="num" style={{ width: 110 }}>
                  Count
                </th>
              </tr>
            </thead>
            <tbody>
              {q.traceFailedByCode.map((r) => (
                <tr key={r.code}>
                  <td className="num">{r.code}</td>
                  <td>{r.text ?? 'No description available for this code'}</td>
                  <td className="num">{num(r.count)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}

      {q.backtraceGuardedByReason.length > 0 && (
        <>
          <div className="section-title">Backtraces caught by fault guard</div>
          <table className="tbl">
            <thead>
              <tr>
                <th>Reason</th>
                <th className="num" style={{ width: 110 }}>
                  Count
                </th>
              </tr>
            </thead>
            <tbody>
              {q.backtraceGuardedByReason.map((r) => (
                <tr key={r.reason}>
                  <td>{r.reason}</td>
                  <td className="num">{num(r.count)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="faint">Without the fault guard, these unwinds would have crashed the target JVM.</p>
        </>
      )}

      <p className="faint">
        Failed stack unwinds appear in the Flame Graph and Hot Spots as pseudo-frames such as{' '}
        <code>vlx.Unwind.unknownJavaState</code>. These are not methods in the target application; they
        are markers inserted by the sampler indicating a sample whose stack could not be unwound.
      </p>
    </div>
  )
}

function Row({ label, value }: { label: string; value?: string }) {
  if (value === undefined) return null
  return (
    <>
      <dt>{label}</dt>
      <dd>{value}</dd>
    </>
  )
}

/** Floor to one decimal place rather than rounding up, so 99.96% is never shown as 100.0%. */
function pct(v: number): string {
  return `${(Math.floor(v * 1000) / 10).toFixed(1)}%`
}

function num(n: number): string {
  return n.toLocaleString('en-US')
}

/** Return undefined when a counter is absent so the row is omitted instead of rendering NaN. */
function maybeNum(n?: number): string | undefined {
  return n === undefined ? undefined : num(n)
}
