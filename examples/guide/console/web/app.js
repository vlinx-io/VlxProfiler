// Frontend for the example console. Zero frameworks or build steps; loaded directly by the browser.
// Each feature has its own URL so refreshes and direct links open the right page.

const app = document.getElementById('app');
const railStatus = document.getElementById('rail-status');
const toastEl = document.getElementById('toast');

const KIND_LABEL = { vlx: 'vlx Capture', jprofiler: 'JProfiler Capture', verify: 'Verification', compare: 'Overhead Comparison' };
const STATUS_LABEL = {
  queued: 'Queued', running: 'Running', done: 'Completed', passed: 'All Passed',
  failed: 'Failed', cancelled: 'Cancelled', interrupted: 'Interrupted',
};
const TERMINAL = new Set(['done', 'passed', 'failed', 'cancelled', 'interrupted']);

const state = { env: null, scenarios: [], latest: {}, compareScenarios: [], jobs: [] };
let cleanup = [];

// ---------- Shared Utilities ----------
function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

async function api(path, options = {}) {
  const res = await fetch(path, {
    headers: options.body ? { 'Content-Type': 'application/json' } : undefined,
    ...options,
    body: options.body ? JSON.stringify(options.body) : undefined,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `Request failed (${res.status})`);
  return data;
}

function toast(text) {
  toastEl.textContent = text;
  toastEl.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => toastEl.classList.remove('show'), 3200);
}

function fmtNum(v) {
  const n = Number(v);
  return Number.isFinite(n) ? n.toLocaleString('en-US', { maximumFractionDigits: n < 100 ? 1 : 0 }) : '—';
}

function fmtAgo(t) {
  if (!t) return '';
  const s = Math.round(Date.now() / 1000 - t);
  if (s < 60) return 'just now';
  if (s < 3600) return `${Math.floor(s / 60)}m ago`;
  if (s < 86400) return `${Math.floor(s / 3600)}h ago`;
  return new Date(t * 1000).toLocaleDateString('en-US');
}

function fmtClock(t) {
  return t ? new Date(t * 1000).toLocaleString('en-US', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }) : '—';
}

function fmtDuration(job) {
  if (!job.started) return '—';
  const end = job.finished || Date.now() / 1000;
  const s = Math.round(end - job.started);
  return s < 60 ? `${s}s` : `${Math.floor(s / 60)}m ${s % 60}s`;
}

function statusHtml(status) {
  return `<span class="status s-${esc(status)}">${esc(STATUS_LABEL[status] || status)}</span>`;
}

function scenarioOf(id) {
  return state.scenarios.find(s => s.id === id);
}

function jobTitle(job) {
  const p = job.params || {};
  if (job.kind === 'vlx' || job.kind === 'jprofiler') {
    const s = scenarioOf(p.scenario);
    return `${KIND_LABEL[job.kind]}: ${s ? s.title : p.scenario}`;
  }
  const names = (p.scenarios || []).map(id => scenarioOf(id)?.title || id);
  return `${KIND_LABEL[job.kind]}: ${names.length > 3 ? `${names.slice(0, 3).join(', ')} (+${names.length - 3} more)` : names.join(', ')}`;
}

function jobSummary(job) {
  const r = job.result || {};
  if (job.kind === 'vlx' || job.kind === 'jprofiler') {
    const ops = r.metrics?.steadyOpsPerSec;
    return ops ? `Steady ${fmtNum(ops)} req/s` : (r.error ? esc(r.error) : '');
  }
  if (job.kind === 'verify' && r.rows) {
    const c = countVerdicts(r.rows);
    return `Pass ${c.pass}, Fail ${c.fail}, Skip ${c.skip}`;
  }
  if (job.kind === 'compare' && r.table?.length) {
    return r.table.map(t => `${t.scenario}: vlx ${t.vlxOverhead}, JProfiler ${t.jprofilerOverhead}`).join('; ');
  }
  return '';
}

function countVerdicts(rows) {
  return {
    pass: rows.filter(r => r.verdict === 'PASS').length,
    fail: rows.filter(r => r.verdict === 'FAIL').length,
    skip: rows.filter(r => r.verdict === 'SKIP').length,
  };
}

function every(ms, fn) {
  const id = setInterval(fn, ms);
  cleanup.push(() => clearInterval(id));
}

async function refreshData() {
  const [env, sc, jobs] = await Promise.all([api('/api/env'), api('/api/scenarios'), api('/api/jobs')]);
  state.env = env;
  state.scenarios = sc.scenarios;
  state.latest = sc.latest;
  state.compareScenarios = sc.compareScenarios;
  state.jobs = jobs.jobs;
  renderRail();
}

async function submitJob(body) {
  try {
    const job = await api('/api/jobs', { method: 'POST', body });
    const ahead = state.env?.running ? ' behind the current job' : '';
    toast(`Queued${ahead}`);
    navigate(`/runs/${job.id}`);
  } catch (e) {
    toast(e.message);
  }
}

async function openInVlx(path) {
  try {
    toast('Opening in vlx UI...');
    const { url } = await api('/api/open/vlx', { method: 'POST', body: { path } });
    window.open(url, '_blank', 'noopener');
  } catch (e) {
    toast(e.message);
  }
}

async function openInJprofiler(path) {
  try {
    await api('/api/open/jprofiler', { method: 'POST', body: { path } });
    toast('Handed off to JProfiler. JProfiler will prompt for activation if no valid license is installed.');
  } catch (e) {
    toast(e.message);
  }
}

function renderRail() {
  const env = state.env;
  if (!env) return;
  const run = env.running;
  railStatus.innerHTML = `
    ${run ? `<div>Running: <a href="/runs/${esc(run.id)}" data-nav>${esc(jobTitle(run))}</a></div>` : '<div>No job running</div>'}
    ${env.queued ? `<div class="row"><span>Queued</span><span class="num">${env.queued}</span></div>` : ''}
    ${env.load != null ? `<div class="row"><span>Host load</span><span class="num">${env.load} / ${env.cpus} cores</span></div>` : ''}`;
}

function envPanel() {
  const e = state.env;
  if (!e) return '';
  const high = e.load != null && e.cpus && e.load > e.cpus * 0.7;
  return `
    <div class="panel env">
      <span>JDK: ${e.java ? `<b>${esc(e.java.replace(/\/bin\/java$/, ''))}</b>` : '<span class="bad">No HotSpot JDK 21+ found</span>'}</span>
      <span>vlx: ${e.vlxBuilt ? '<b>Built</b>' : '<span class="warn">Not built (will build automatically on first run)</span>'}</span>
      <span>vlx UI: ${e.webBuilt ? '<b>Ready</b>' : '<span class="warn">Frontend not built; run ./build.sh web before opening snapshots</span>'}</span>
      <span>JProfiler: ${e.jprofiler ? '<b>Found</b>' : '<span class="warn">Not found (JProfiler column disabled)</span>'}</span>
      ${high ? `<span class="warn">Host load ${e.load} (${e.cpus} cores) is high; throughput and overhead numbers may fluctuate noticeably</span>` : ''}
    </div>`;
}

function preferredSeconds() {
  return Number(localStorage.getItem('guide.seconds') || 30);
}

// ---------- Home: Scenario Matrix ----------
function pageScenarios() {
  app.innerHTML = `
    <div class="page-head">
      <div>
        <h1>Scenarios</h1>
        <p class="lead">Each scenario triggers one known performance issue in the example service. Run either tool; once both have run, click a scenario name to compare results side by side.</p>
      </div>
      <div class="toolbar">
        <label class="field">Run duration
          <select id="seconds">
            ${[20, 30, 60, 120].map(v => `<option value="${v}" ${v === preferredSeconds() ? 'selected' : ''}>${v}s</option>`).join('')}
          </select>
        </label>
      </div>
    </div>
    <div id="env"></div>
    <div class="panel table-wrap">
      <table class="matrix">
        <thead><tr>
          <th>Scenario</th>
          <th class="col-tool"><span class="legend" style="background:var(--vlx)"></span>vlx-profiler</th>
          <th class="col-tool"><span class="legend" style="background:var(--jp)"></span>JProfiler</th>
        </tr></thead>
        <tbody id="matrix-body"></tbody>
      </table>
    </div>`;
  const secondsEl = document.getElementById('seconds');
  secondsEl.addEventListener('change', () => localStorage.setItem('guide.seconds', secondsEl.value));

  const update = () => {
    document.getElementById('env').innerHTML = envPanel();
    document.getElementById('matrix-body').innerHTML = state.scenarios.map(s => `
      <tr>
        <td><div class="scn">
          <a class="scn-title" href="/scenarios/${esc(s.id)}" data-nav>${esc(s.title)}</a><span class="scn-id">${esc(s.id)}</span>
          <div class="scn-problem">${esc(s.problem)}</div>
        </div></td>
        <td>${toolCell(s, 'vlx')}</td>
        <td>${toolCell(s, 'jprofiler')}</td>
      </tr>`).join('');
  };
  update();
  app.onclick = e => {
    const btn = e.target.closest('[data-run]');
    if (!btn) return;
    const [kind, scenario] = btn.dataset.run.split(':');
    const attach = kind === 'jprofiler' && scenarioOf(scenario)?.jprofilerMode === 'attach';
    submitJob({ kind, scenario, seconds: attach ? 600 : Number(secondsEl.value) });
  };
  every(2500, async () => { await refreshData(); update(); });
}

function toolCell(s, kind) {
  const job = state.latest[`${s.id}:${kind}`];
  const cls = kind === 'vlx' ? 'cell-vlx' : 'cell-jp';
  const attach = kind === 'jprofiler' && s.jprofilerMode === 'attach';
  const disabled = kind === 'jprofiler' && !state.env?.jprofiler;
  const runLabel = attach ? 'Launch & Attach' : 'Run';
  const btn = `<button class="btn btn-sm ${kind === 'vlx' ? 'btn-vlx' : 'btn-jp'}" data-run="${kind}:${esc(s.id)}" ${disabled ? 'disabled' : ''}>${runLabel}</button>`;
  const view = job ? `<a class="btn btn-sm btn-quiet" href="/runs/${esc(job.id)}" data-nav>View</a>` : '';
  if (!job) {
    return `<div class="cell ${cls}">
      <div class="never">${attach ? 'Attach from the JProfiler GUI' : 'Not run yet'}</div>
      <div class="actions">${btn}</div></div>`;
  }
  const ops = job.result?.metrics?.steadyOpsPerSec;
  return `<div class="cell ${cls}">
    <div>${statusHtml(job.status)}</div>
    <div class="ops">${ops ? `Steady <b class="num">${fmtNum(ops)}</b> req/s` : (attach ? 'GUI attach mode' : '&nbsp;')}</div>
    <div class="meta">${esc(fmtAgo(job.created))}, ${esc(job.params.seconds)}s run</div>
    <div class="actions">${btn}${view}</div>
  </div>`;
}

// ---------- Scenario Details: Side-by-Side Comparison ----------
function pageScenario(id) {
  const s = scenarioOf(id);
  if (!s) {
    app.innerHTML = `<div class="empty">No scenario named ${esc(id)}. <a href="/scenarios" data-nav>Back to Scenarios</a></div>`;
    return;
  }
  app.innerHTML = `
    <div class="page-head">
      <div>
        <div class="small"><a href="/scenarios" data-nav>Scenarios</a></div>
        <h1>${esc(s.title)} <span class="scn-id">${esc(s.id)}</span></h1>
        <p class="lead">${esc(s.problem)}</p>
      </div>
      <div class="toolbar">
        <label class="field">Run duration
          <select id="seconds">${[20, 30, 60, 120].map(v => `<option value="${v}" ${v === preferredSeconds() ? 'selected' : ''}>${v}s</option>`).join('')}</select>
        </label>
      </div>
    </div>
    <div class="panel answer">
      <h3>Expected Finding</h3>
      <p>${esc(s.expected)}</p>
      ${s.source ? `<p class="small" style="margin-top:8px"><button class="btn btn-sm" id="toggle-source">Show source ${esc(s.source)}</button></p><pre class="out source" id="source" hidden></pre>` : ''}
    </div>
    <div class="duo" id="duo"></div>`;
  const secondsEl = document.getElementById('seconds');
  secondsEl.addEventListener('change', () => localStorage.setItem('guide.seconds', secondsEl.value));

  const toggle = document.getElementById('toggle-source');
  if (toggle) {
    toggle.addEventListener('click', async () => {
      const pre = document.getElementById('source');
      if (pre.hidden && !pre.textContent) {
        const { text } = await api(`/api/source/${s.source}`);
        pre.textContent = text;
      }
      pre.hidden = !pre.hidden;
      toggle.textContent = `${pre.hidden ? 'Show' : 'Hide'} source ${s.source}`;
    });
  }

  let signature = '';
  const update = () => {
    const v = state.latest[`${s.id}:vlx`];
    const j = state.latest[`${s.id}:jprofiler`];
    const sig = JSON.stringify([v?.id, v?.status, j?.id, j?.status, state.env?.jprofiler]);
    if (sig === signature) return;
    signature = sig;
    document.getElementById('duo').innerHTML = side(s, 'vlx', v) + side(s, 'jprofiler', j);
  };
  update();

  app.onclick = e => {
    const run = e.target.closest('[data-run]');
    if (run) {
      const kind = run.dataset.run;
      const attach = kind === 'jprofiler' && s.jprofilerMode === 'attach';
      submitJob({ kind, scenario: s.id, seconds: attach ? 600 : Number(secondsEl.value) });
    }
    const ov = e.target.closest('[data-open-vlx]');
    if (ov) openInVlx(ov.dataset.openVlx);
    const oj = e.target.closest('[data-open-jp]');
    if (oj) openInJprofiler(oj.dataset.openJp);
  };
  every(2500, async () => { await refreshData(); update(); });
}

function side(s, kind, job) {
  const isVlx = kind === 'vlx';
  const attach = !isVlx && s.jprofilerMode === 'attach';
  const disabled = !isVlx && !state.env?.jprofiler;
  const r = job?.result || {};
  const snapshot = r.snapshot;
  const hprof = r.hprof;
  const running = job && !TERMINAL.has(job.status);

  let body = '';
  if (!job) {
    body = `<p class="muted">${attach
      ? 'JProfiler offline profiling does not support monitor recording; attach from the JProfiler GUI to inspect this scenario.'
      : 'Not run yet.'}</p>`;
  } else {
    body = `
      <dl class="kv">
        <dt>Status</dt><dd>${statusHtml(job.status)}</dd>
        <dt>Steady rate</dt><dd class="num">${r.metrics?.steadyOpsPerSec ? `${fmtNum(r.metrics.steadyOpsPerSec)} req/s` : '—'}</dd>
        <dt>Run time</dt><dd>${esc(fmtClock(job.started || job.created))}, ${esc(fmtDuration(job))}</dd>
        ${snapshot ? `<dt>Snapshot</dt><dd class="mono small">${esc(snapshot)}</dd>` : ''}
        ${hprof ? `<dt>Heap dump</dt><dd class="mono small">${esc(hprof)}</dd>` : ''}
      </dl>
      <div class="links">
        <a class="btn btn-sm" href="/runs/${esc(job.id)}" data-nav>${running ? 'View live output' : 'Run details'}</a>
        ${isVlx && snapshot ? `<button class="btn btn-sm" data-open-vlx="${esc(snapshot)}">Open in vlx UI</button>` : ''}
        ${!isVlx && snapshot ? `<button class="btn btn-sm" data-open-jp="${esc(snapshot)}">Open in JProfiler</button>` : ''}
        ${!isVlx && hprof ? `<button class="btn btn-sm" data-open-jp="${esc(hprof)}">Open Heap Dump in JProfiler</button>` : ''}
      </div>
      ${r.error ? `<div class="note bad">${esc(r.error)}</div>` : ''}
      ${r.analysis ? `<pre class="out mid">${highlight(r.analysis)}</pre>` : ''}`;
  }
  const where = isVlx
    ? `<div class="small muted">Inspect in vlx UI: ${s.vlxPages.map(p => `${esc(p[1])} (${esc(p[0])})`).join(', ')}</div>`
    : `<div class="small muted">Inspect in JProfiler: ${esc(s.jprofilerViews)}</div>`;
  return `
    <section class="panel side ${isVlx ? 'side-vlx' : 'side-jp'}">
      <div class="side-head">
        <span class="tool ${isVlx ? 'tool-vlx' : 'tool-jp'}">${isVlx ? 'vlx-profiler' : 'JProfiler'}</span>
        <button class="btn btn-sm ${isVlx ? 'btn-vlx' : 'btn-jp'}" data-run="${kind}" ${disabled ? 'disabled' : ''}>${attach ? 'Launch & Attach' : (job ? 'Run Again' : 'Run')}</button>
      </div>
      <div class="side-body">${body}${where}</div>
    </section>`;
}

function highlight(text) {
  return text.split('\n').map(line => {
    const e = esc(line);
    if (/^==>/.test(line) || /^RESULT /.test(line)) return `<span class="hl-head">${e}</span>`;
    if (/^PASS\b/.test(line)) return `<span class="hl-ok">${e}</span>`;
    if (/^(?:FAIL\b|Error:)/.test(line)) return `<span class="hl-bad">${e}</span>`;
    if (/^\[\s*\d+\s*s\]|^JProfiler>/.test(line)) return `<span class="dim">${e}</span>`;
    return e;
  }).join('\n');
}

// ---------- Run History ----------
function pageRuns() {
  app.innerHTML = `
    <div class="page-head"><div>
      <h1>Run History</h1>
      <p class="lead">All captures, verifications, and overhead comparisons in reverse chronological order. Jobs execute sequentially, one at a time.</p>
    </div></div>
    <div class="panel table-wrap" id="runs"></div>`;
  const update = () => {
    const el = document.getElementById('runs');
    if (!state.jobs.length) {
      el.innerHTML = '<div class="empty">No runs yet. <a href="/scenarios" data-nav>Pick a scenario to run</a></div>';
      return;
    }
    el.innerHTML = `<table class="list">
      <thead><tr><th>Job</th><th>Status</th><th>Started</th><th>Duration</th><th>Result</th></tr></thead>
      <tbody>${state.jobs.map(j => `
        <tr class="link-row" data-href="/runs/${esc(j.id)}">
          <td><a href="/runs/${esc(j.id)}" data-nav>${esc(jobTitle(j))}</a></td>
          <td>${statusHtml(j.status)}</td>
          <td class="num">${esc(fmtClock(j.started || j.created))}</td>
          <td class="num">${esc(fmtDuration(j))}</td>
          <td>${jobSummary(j)}</td>
        </tr>`).join('')}</tbody></table>`;
  };
  update();
  app.onclick = e => {
    const row = e.target.closest('tr[data-href]');
    if (row && !e.target.closest('a')) navigate(row.dataset.href);
  };
  every(2500, async () => { await refreshData(); update(); });
}

// ---------- Single Run ----------
async function pageRun(id) {
  let job;
  try {
    job = await api(`/api/jobs/${id}`);
  } catch (e) {
    app.innerHTML = `<div class="empty">${esc(e.message)}. <a href="/runs" data-nav>Back to Run History</a></div>`;
    return;
  }
  app.innerHTML = `
    <div class="page-head">
      <div>
        <div class="small"><a href="/runs" data-nav>Run History</a></div>
        <h1 id="run-title"></h1>
        <p class="lead" id="run-meta"></p>
      </div>
      <div class="toolbar" id="run-actions"></div>
    </div>
    <div class="stack">
      <div id="run-result"></div>
      <section>
        <h2>Output</h2>
        <pre class="out tall" id="log" tabindex="0"></pre>
      </section>
    </div>`;

  const logEl = document.getElementById('log');
  const renderHead = () => {
    document.getElementById('run-title').innerHTML = `${esc(jobTitle(job))}`;
    document.getElementById('run-meta').innerHTML =
      `${statusHtml(job.status)} &nbsp; Started ${esc(fmtClock(job.started || job.created))}, duration ${esc(fmtDuration(job))}${job.exitCode != null ? `, exit code ${esc(job.exitCode)}` : ''}`;
    const r = job.result || {};
    const actions = [];
    if (!TERMINAL.has(job.status)) actions.push('<button class="btn" data-act="cancel">Cancel</button>');
    if (job.kind === 'vlx' && r.snapshot) actions.push(`<button class="btn btn-vlx" data-open-vlx="${esc(r.snapshot)}">Open in vlx UI</button>`);
    if (job.kind === 'jprofiler' && r.snapshot) actions.push(`<button class="btn btn-jp" data-open-jp="${esc(r.snapshot)}">Open in JProfiler</button>`);
    if (job.kind === 'jprofiler' && r.hprof) actions.push(`<button class="btn" data-open-jp="${esc(r.hprof)}">Open Heap Dump in JProfiler</button>`);
    if (TERMINAL.has(job.status)) actions.push('<button class="btn" data-act="again">Run Again</button>');
    document.getElementById('run-actions').innerHTML = actions.join('');
    document.getElementById('run-result').innerHTML = resultSection(job);
  };
  renderHead();

  const appendLines = lines => {
    const nearBottom = logEl.scrollHeight - logEl.scrollTop - logEl.clientHeight < 40;
    logEl.insertAdjacentHTML('beforeend', highlight(lines.join('\n')) + '\n');
    if (nearBottom) logEl.scrollTop = logEl.scrollHeight;
  };

  const source = new EventSource(`/api/jobs/${id}/stream`);
  source.addEventListener('lines', e => appendLines(JSON.parse(e.data)));
  source.addEventListener('status', async e => {
    const next = JSON.parse(e.data);
    const finished = TERMINAL.has(next.status) && !TERMINAL.has(job.status);
    job = { ...job, ...next };
    if (finished) {
      job = await api(`/api/jobs/${id}`);
      refreshData();
    }
    renderHead();
  });
  source.addEventListener('end', () => source.close());
  cleanup.push(() => source.close());
  every(1000, () => { if (!TERMINAL.has(job.status)) renderHead(); });

  app.onclick = async e => {
    const act = e.target.closest('[data-act]')?.dataset.act;
    if (act === 'cancel') {
      await api(`/api/jobs/${id}/cancel`, { method: 'POST' }).catch(err => toast(err.message));
      toast('Cancellation requested');
    }
    if (act === 'again') submitJob({ kind: job.kind, ...job.params });
    const ov = e.target.closest('[data-open-vlx]');
    if (ov) openInVlx(ov.dataset.openVlx);
    const oj = e.target.closest('[data-open-jp]');
    if (oj) openInJprofiler(oj.dataset.openJp);
  };
}

function resultSection(job) {
  const r = job.result || {};
  const parts = [];
  if (job.status === 'queued') parts.push('<div class="note">This job is queued and will start automatically when earlier jobs finish.</div>');
  if (r.error) parts.push(`<div class="note bad">${esc(r.error)}</div>`);

  if (job.kind === 'jprofiler' && scenarioOf(job.params.scenario)?.jprofilerMode === 'attach' && !TERMINAL.has(job.status)) {
    const s = scenarioOf(job.params.scenario);
    parts.push(`<div class="note warn"><h3>Attach in the JProfiler GUI</h3>
      <ol style="margin:4px 0 0;padding-left:20px">
        <li>Open JProfiler and choose Quick Attach on the start screen.</li>
        <li>Select the process running guide-shop.jar and choose Sampling as the attach mode.</li>
        <li>Enable Monitor recording in the Session Startup dialog.</li>
        <li>Inspect ${esc(s.jprofilerViews)}.</li>
      </ol>
      <p style="margin:6px 0 0">The issue will continue reproducing for ${esc(job.params.seconds)}s. Click "Cancel" to stop early once finished.</p></div>`);
  }

  if ((job.kind === 'vlx' || job.kind === 'jprofiler') && r.metrics) {
    const m = r.metrics;
    parts.push(`<div class="panel panel-pad">
      <div class="summary-line">
        <span><span class="big num">${fmtNum(m.steadyOpsPerSec)}</span> req/s steady throughput</span>
        <span class="muted num">${fmtNum(m.completed)} completed, ${fmtNum(m.failed)} failed, ${esc(m.seconds)}s load</span>
      </div>
      ${r.analysis ? `<h3>Analysis Output</h3><pre class="out mid">${highlight(r.analysis)}</pre>` : ''}
    </div>`);
  }

  if (job.kind === 'verify' && r.rows?.length) {
    const c = countVerdicts(r.rows);
    parts.push(`<div class="panel panel-pad">
      <div class="summary-line"><span class="big v-${c.fail ? 'FAIL' : 'PASS'}">${c.fail ? `${c.fail} assertion(s) failed` : 'All assertions passed'}</span>
      <span class="muted">Pass ${c.pass}, Fail ${c.fail}, Skip ${c.skip}</span></div>
      ${verdictTable(r.rows)}
    </div>`);
  }

  if (job.kind === 'compare' && r.table?.length) {
    parts.push(`<div class="panel panel-pad">${compareBars(r)}</div>`);
  }
  return parts.join('');
}

function verdictTable(rows) {
  return `<div class="table-wrap"><table class="list">
    <thead><tr><th>Verdict</th><th>Scenario</th><th>Tool</th><th>Assertion</th></tr></thead>
    <tbody>${rows.map(r => `<tr>
      <td class="verdict v-${esc(r.verdict)}">${esc(r.verdict)}</td>
      <td class="mono">${esc(r.scenario)}</td>
      <td class="tool ${r.tool === 'vlx' ? 'tool-vlx' : 'tool-jp'}">${esc(r.tool)}</td>
      <td>${esc(r.desc)}</td></tr>`).join('')}</tbody></table></div>`;
}

function compareBars(r) {
  const groups = r.table.map(t => {
    const vals = [['Baseline', t.baseline, 'fill-base', ''], ['vlx', t.vlx, 'fill-vlx', t.vlxOverhead], ['JProfiler', t.jprofiler, 'fill-jp', t.jprofilerOverhead]];
    const max = Math.max(...vals.map(v => Number(v[1]) || 0)) || 1;
    return `<div class="bar-group">
      <h3><span>${esc(scenarioOf(t.scenario)?.title || t.scenario)} <span class="scn-id">${esc(t.scenario)}</span></span></h3>
      ${vals.map(([label, v, cls, ov]) => {
        const n = Number(v);
        return `<div class="bar-row">
          <span>${label}</span>
          <div class="bar-track"><div class="bar-fill ${cls}" style="width:${Number.isFinite(n) ? (n / max * 100).toFixed(1) : 0}%"></div></div>
          <span class="bar-val">${Number.isFinite(n) ? `${fmtNum(n)} req/s` : 'Not run'}${ov ? `, overhead ${esc(ov)}` : ''}</span>
        </div>`;
      }).join('')}
    </div>`;
  }).join('');
  return `
    ${r.load ? `<p class="small muted" style="margin:0 0 12px">Host load at start: ${esc(r.load)}. The closer load is to the CPU core count, the less stable the numbers.</p>` : ''}
    <div class="bars">${groups}</div>
    <p class="small muted" style="margin:14px 0 0">Overhead is the percentage drop in steady-state throughput compared to baseline. Negative values indicate differences within noise.${r.report ? ` Report file: <span class="mono">${esc(r.report)}</span>` : ''}</p>`;
}

// ---------- Verification ----------
function pageVerify() {
  const secondsPer = 25;
  app.innerHTML = `
    <div class="page-head"><div>
      <h1>Verification</h1>
      <p class="lead">Profiles each selected scenario with vlx and verifies that analysis points to the planted issue. When JProfiler is available, also captures the same scenarios and checks that snapshots are produced.</p>
    </div></div>
    <div class="panel panel-pad stack">
      <div class="chips" id="pick">${state.scenarios.map(s => `
        <label class="chip"><input type="checkbox" value="${esc(s.id)}" checked>${esc(s.title)}</label>`).join('')}</div>
      <div class="toolbar">
        <label class="field">Per scenario <input type="number" id="vseconds" min="15" max="300" value="${secondsPer}"> s</label>
        <span class="small muted" id="estimate"></span>
        <button class="btn btn-ink" id="start">Start Verification</button>
      </div>
    </div>
    <div id="latest"></div>
    <h2>Verification History</h2>
    <div class="panel table-wrap" id="history"></div>`;

  const picked = () => [...document.querySelectorAll('#pick input:checked')].map(i => i.value);
  const estimate = () => {
    const n = picked().length;
    const sec = Number(document.getElementById('vseconds').value) || secondsPer;
    const jp = state.env?.jprofiler ? picked().filter(id => scenarioOf(id)?.jprofilerMode !== 'attach').length : 0;
    document.getElementById('estimate').textContent = n ? `Est. ~${Math.ceil((n + jp) * (sec + 15) / 60)} min` : '';
  };
  app.oninput = estimate;
  estimate();
  document.getElementById('start').onclick = () => {
    const scenarios = picked();
    if (!scenarios.length) return toast('Select at least one scenario');
    submitJob({ kind: 'verify', scenarios, seconds: Number(document.getElementById('vseconds').value) });
  };

  const update = () => {
    const jobs = state.jobs.filter(j => j.kind === 'verify');
    const last = jobs.find(j => j.result?.rows?.length);
    document.getElementById('latest').innerHTML = last ? `
      <h2>Latest Result</h2>
      <div class="panel panel-pad">
        <div class="summary-line">${statusHtml(last.status)}<span class="muted">${esc(fmtClock(last.finished))}</span>
          <a href="/runs/${esc(last.id)}" data-nav>View full output</a></div>
        ${verdictTable(last.result.rows)}
      </div>` : '';
    document.getElementById('history').innerHTML = historyTable(jobs, 'No verification runs yet');
  };
  update();
  every(2500, async () => { await refreshData(); update(); });
}

function historyTable(jobs, emptyText) {
  if (!jobs.length) return `<div class="empty">${esc(emptyText)}</div>`;
  return `<table class="list"><thead><tr><th>Job</th><th>Status</th><th>Started</th><th>Duration</th><th>Result</th></tr></thead>
    <tbody>${jobs.map(j => `<tr>
      <td><a href="/runs/${esc(j.id)}" data-nav>${esc(jobTitle(j))}</a></td>
      <td>${statusHtml(j.status)}</td><td class="num">${esc(fmtClock(j.started || j.created))}</td>
      <td class="num">${esc(fmtDuration(j))}</td><td>${jobSummary(j)}</td></tr>`).join('')}</tbody></table>`;
}

// ---------- Overhead Comparison ----------
function pageCompare() {
  app.innerHTML = `
    <div class="page-head"><div>
      <h1>Overhead Comparison</h1>
      <p class="lead">Interleaves three configurations on the same machine: baseline, vlx, and JProfiler. Takes the median steady-state throughput after 10 seconds of warmup across rounds, enabling only matching recording features per scenario.</p>
    </div></div>
    <div class="panel panel-pad stack">
      <div class="chips" id="pick">${state.compareScenarios.map(id => `
        <label class="chip"><input type="checkbox" value="${esc(id)}" ${['cpu', 'nplusone'].includes(id) ? 'checked' : ''}>${esc(scenarioOf(id)?.title || id)}</label>`).join('')}</div>
      <div class="toolbar">
        <label class="field">Rounds <input type="number" id="rounds" min="1" max="10" value="3"></label>
        <label class="field">Per round <input type="number" id="cseconds" min="16" max="600" value="40"> s</label>
        <span class="small muted" id="estimate"></span>
        <button class="btn btn-ink" id="start">Start Comparison</button>
      </div>
      <div id="load-note"></div>
    </div>
    <div id="latest"></div>
    <h2>Comparison History</h2>
    <div class="panel table-wrap" id="history"></div>`;

  const picked = () => [...document.querySelectorAll('#pick input:checked')].map(i => i.value);
  const estimate = () => {
    const configs = state.env?.jprofiler ? 3 : 2;
    const mins = Math.ceil(picked().length * Number(document.getElementById('rounds').value || 1) * configs
      * (Number(document.getElementById('cseconds').value || 40) + 8) / 60);
    document.getElementById('estimate').textContent = picked().length ? `Est. ~${mins} min` : '';
  };
  app.oninput = estimate;
  estimate();
  document.getElementById('start').onclick = () => {
    const scenarios = picked();
    if (!scenarios.length) return toast('Select at least one scenario');
    submitJob({ kind: 'compare', scenarios, rounds: Number(document.getElementById('rounds').value), seconds: Number(document.getElementById('cseconds').value) });
  };

  const update = () => {
    const e = state.env;
    const high = e?.load != null && e.cpus && e.load > e.cpus * 0.5;
    document.getElementById('load-note').innerHTML = high
      ? `<div class="note warn">Current host load is ${e.load} (${e.cpus} cores). Background CPU usage lowers and destabilizes throughput across all three configurations, reducing overhead measurement reliability. Close CPU-heavy apps before comparing.</div>`
      : '';
    const jobs = state.jobs.filter(j => j.kind === 'compare');
    const last = jobs.find(j => j.result?.table?.length);
    document.getElementById('latest').innerHTML = last ? `
      <h2>Latest Result</h2>
      <div class="panel panel-pad">
        <div class="summary-line">${statusHtml(last.status)}<span class="muted">${esc(fmtClock(last.finished))}, ${esc(last.params.rounds)} rounds per config, ${esc(last.params.seconds)}s per round</span>
          <a href="/runs/${esc(last.id)}" data-nav>View full output</a></div>
        ${compareBars(last.result)}
      </div>` : '';
    document.getElementById('history').innerHTML = historyTable(jobs, 'No overhead comparisons yet');
  };
  update();
  every(2500, async () => { await refreshData(); update(); });
}

// ---------- Routing ----------
const routes = [
  [/^\/$/, () => navigate('/scenarios', true)],
  [/^\/scenarios\/?$/, pageScenarios, 'scenarios'],
  [/^\/scenarios\/([\w-]+)$/, m => pageScenario(m[1]), 'scenarios'],
  [/^\/runs\/?$/, pageRuns, 'runs'],
  [/^\/runs\/([\w-]+)$/, m => pageRun(m[1]), 'runs'],
  [/^\/verify\/?$/, pageVerify, 'verify'],
  [/^\/compare\/?$/, pageCompare, 'compare'],
];

async function render() {
  cleanup.forEach(fn => fn());
  cleanup = [];
  app.onclick = null;
  app.oninput = null;
  const path = location.pathname;
  const route = routes.find(([re]) => re.test(path));
  document.querySelectorAll('.nav a').forEach(a => {
    if (route && a.dataset.section === route[2]) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  });
  if (!route) {
    app.innerHTML = '<div class="empty">Page not found. <a href="/scenarios" data-nav>Back to Scenarios</a></div>';
    return;
  }
  const titles = { scenarios: 'Scenarios', runs: 'Run History', verify: 'Verification', compare: 'Overhead Comparison' };
  document.title = `${titles[route[2]] || ''} | vlx-profiler Example Console`;
  await route[1](path.match(route[0]));
  app.focus({ preventScroll: true });
}

function navigate(path, replace = false) {
  if (replace) history.replaceState(null, '', path);
  else if (path !== location.pathname) history.pushState(null, '', path);
  render();
}

document.addEventListener('click', e => {
  const a = e.target.closest('a[data-nav]');
  if (!a || e.metaKey || e.ctrlKey || e.shiftKey || e.button !== 0) return;
  e.preventDefault();
  navigate(a.getAttribute('href'));
});
window.addEventListener('popstate', render);

refreshData()
  .then(render)
  .catch(err => { app.innerHTML = `<div class="empty">Unable to connect to the console backend: ${esc(err.message)}</div>`; });
