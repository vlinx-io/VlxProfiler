import { useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import { METHOD_FILTER_LABELS } from '../api/types'
import type { MethodFilterRule, MethodFilterType } from '../api/types'
import { useSession } from '../components/SessionShell'
import { PageHead, Select } from '../components/common'
import {
  COMMON_COMPACT_PRESET,
  defaultVerdict,
  formatFilters,
  matchedRule,
  parseFilters,
  useMethodFilters,
} from '../components/methodFilters'

const TYPE_OPTIONS: { value: MethodFilterType; label: string }[] = [
  { value: 'profiled', label: 'Profiled' },
  { value: 'compact', label: 'Compact' },
  { value: 'ignored', label: 'Ignored' },
]

/**
 * Method Filters configuration page.
 *
 * Modifies how the Call Tree itself is constructed, rather than merely hiding visible
 * rows (which is handled by the view filter in each CPU page toolbar). Rules are stored
 * in the URL `filters` parameter so the page URL itself is a shareable configuration.
 */
export default function MethodFiltersPage() {
  const s = useSession()
  // As the rule editor, do not overwrite URL params from local storage so opening a
  // shared link always displays the rules carried in that link.
  const [text, setText] = useMethodFilters(s.id, false)
  const rules = useMemo(() => parseFilters(text), [text])
  const [probe, setProbe] = useState('')

  const update = (next: MethodFilterRule[]) => setText(formatFilters(next))

  const move = (index: number, delta: number) => {
    const next = [...rules]
    const target = index + delta
    if (target < 0 || target >= next.length) return
    ;[next[index], next[target]] = [next[target], next[index]]
    update(next)
  }

  const fallback = defaultVerdict(rules)
  const hit = probe ? matchedRule(rules, probe) : -1
  const verdict: MethodFilterType = hit >= 0 ? rules[hit].type : fallback

  return (
    <div className="page">
      <PageHead
        title="Method Filters"
        note={
          rules.length === 0
            ? 'No rules configured; Call Tree is shown unmodified'
            : `${rules.length} ${rules.length === 1 ? 'rule' : 'rules'}`
        }
      >
        <Link className="btn" to={linkTo(s.id, 'cpu/tree', text)}>
          View in Call Tree
        </Link>
      </PageHead>

      <div className="page-scroll method-filters-page" style={{ padding: '0 20px 24px' }}>
        <div className="section-title">Rules</div>
        <div className="table-scroll" tabIndex={0} role="region" aria-label="Method filter rules table">
        <table className="tbl">
          <thead>
            <tr>
              <th style={{ width: 46 }}>#</th>
              <th style={{ width: 110 }}>Action</th>
              <th>Class Name Pattern</th>
              <th style={{ width: 150 }} />
            </tr>
          </thead>
          <tbody>
            {rules.map((rule, i) => (
              <tr key={i}>
                <td className="num dim">{i + 1}</td>
                <td>
                  <Select
                    value={rule.type}
                    onChange={(v) => {
                      const next = [...rules]
                      next[i] = { ...rule, type: v as MethodFilterType }
                      update(next)
                    }}
                    options={TYPE_OPTIONS}
                  />
                </td>
                <td>
                  <input
                    type="text"
                    value={rule.pattern}
                    style={{ width: '100%', fontFamily: 'var(--mono)' }}
                    onChange={(e) => {
                      const next = [...rules]
                      next[i] = { ...rule, pattern: e.target.value }
                      update(next)
                    }}
                  />
                </td>
                <td>
                  <button className="btn ghost" disabled={i === 0} onClick={() => move(i, -1)}>
                    ↑
                  </button>{' '}
                  <button className="btn ghost" disabled={i === rules.length - 1} onClick={() => move(i, 1)}>
                    ↓
                  </button>{' '}
                  <button className="btn ghost" onClick={() => update(rules.filter((_, k) => k !== i))}>
                    Remove
                  </button>
                </td>
              </tr>
            ))}
            <tr>
              <td className="num dim">{rules.length + 1}</td>
              <td colSpan={3}>
                <button
                  className="btn"
                  onClick={() => update([...rules, { type: 'compact', pattern: 'org.example.' }])}
                >
                  Add Rule
                </button>{' '}
                <button className="btn" onClick={() => update([...rules, ...COMMON_COMPACT_PRESET])}>
                  Load Common Compact Preset
                </button>{' '}
                {rules.length > 0 && (
                  <button className="btn ghost" onClick={() => setText('')}>
                    Clear All
                  </button>
                )}
              </td>
            </tr>
          </tbody>
        </table>
        </div>

        <div className="quality" style={{ marginTop: 14 }}>
          <div className="quality-line">
            <span className="chip">Unmatched classes: {METHOD_FILTER_LABELS[fallback]}</span>
            <span className="quality-text">
              {rules.length === 0
                ? 'No filtering is applied when no rules are configured.'
                : rules[0].type === 'profiled'
                  ? 'The first rule is "Profiled", so this acts as an allowlist: listed classes are expanded and all others are compacted.'
                  : 'The first rule is "Compact" or "Ignored", so this acts as a denylist: listed classes follow their rules and all others remain profiled.'}
            </span>
          </div>
        </div>

        <div className="section-title">Test a Class Name</div>
        <div className="toolbar" style={{ padding: '8px 0', border: 0, background: 'transparent' }}>
          <input
            type="text"
            value={probe}
            placeholder="Enter a class name, e.g. org.springframework.web.servlet.DispatcherServlet"
            style={{ width: 470, maxWidth: '100%', minWidth: 0, fontFamily: 'var(--mono)' }}
            onChange={(e) => setProbe(e.target.value)}
          />
          {probe && (
            <span className={`chip${verdict === 'ignored' ? ' danger' : verdict === 'compact' ? ' warn' : ''}`}>
              {METHOD_FILTER_LABELS[verdict]}
              {hit >= 0 ? ` (Rule #${hit + 1})` : ' (no match; default applies)'}
            </span>
          )}
        </div>

        <div className="section-title">Filter Actions</div>
        <div className="table-scroll" tabIndex={0} role="region" aria-label="Filter action reference table">
        <table className="tbl">
          <thead>
            <tr>
              <th style={{ width: 90 }}>Action</th>
              <th>Effect on Call Tree</th>
              <th style={{ width: 260 }}>When to Use</th>
            </tr>
          </thead>
          <tbody>
            <tr>
              <td>Profiled</td>
              <td>Recorded normally; methods are displayed frame by frame.</td>
              <td>Your own application code.</td>
            </tr>
            <tr>
              <td>Compact</td>
              <td>
                Keeps the <b>first</b> method entered from profiled code and merges all nested calls
                inside it into that single node. If it calls back into profiled code, that segment
                expands again.
              </td>
              <td>Frameworks and libraries -- see time spent in Spring without expanding 30 internal frames.</td>
            </tr>
            <tr>
              <td>Ignored</td>
              <td>Removes the method completely and attributes its time to the nearest retained caller.</td>
              <td>Sampler pseudo-frames and bytecode-injected bridge methods.</td>
            </tr>
          </tbody>
        </table>
        </div>

        <div className="section-title">Evaluation Rules</div>
        <div className="quality-advice" style={{ borderTop: 0, paddingTop: 0 }}>
          <ul>
            <li>Rules are evaluated top to bottom; the first matching rule wins and later rules are skipped. Put specific exceptions before broader patterns.</li>
            <li>
              Unmatched classes use the default action, which is the inverse of the <b>first rule</b>:
              if the first rule is "Profiled", unmatched classes are compacted; if the first rule is
              "Compact" or "Ignored", unmatched classes remain profiled. This matches JProfiler behavior.
            </li>
            <li>
              Patterns match dot-separated fully qualified class names. Without wildcards, matching
              is by <b>prefix</b> so <code>org.springframework</code> covers all subpackages; with{' '}
              <code>*</code> (any sequence) or <code>?</code> (single character), matching applies to
              the full name. Matching is case-sensitive.
            </li>
            <li>
              "Ignored" drops samples whose entire stack consists of ignored methods, leaving no
              retained caller to attribute their time to. As a result, total displayed time can be
              smaller than total sampled time when Ignored rules are active.
            </li>
          </ul>
        </div>

        <div className="section-title">Current Configuration</div>
        <p className="faint" style={{ margin: 0, fontSize: 12 }}>
          Rules are stored in the URL query string, so this page's URL can be shared directly.
        </p>
        <pre
          style={{
            fontFamily: 'var(--mono)',
            fontSize: 12,
            background: 'var(--bg-panel)',
            border: '1px solid var(--line)',
            borderRadius: 3,
            padding: '8px 10px',
            whiteSpace: 'pre-wrap',
            wordBreak: 'break-all',
          }}
        >
          {text || '(empty)'}
        </pre>

        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 10 }}>
          <Link className="btn" to={linkTo(s.id, 'cpu/tree', text)}>
            Call Tree
          </Link>
          <Link className="btn" to={linkTo(s.id, 'cpu/hotspots', text)}>
            Hot Spots
          </Link>
          <Link className="btn" to={linkTo(s.id, 'cpu/graph', text)}>
            Call Graph
          </Link>
          <Link className="btn" to={linkTo(s.id, 'cpu/outliers', text)}>
            Outliers
          </Link>
        </div>
      </div>
    </div>
  )
}

function linkTo(sessionId: string, page: string, filters: string): string {
  const base = `/s/${sessionId}/${page}`
  return filters ? `${base}?filters=${encodeURIComponent(filters)}` : base
}
