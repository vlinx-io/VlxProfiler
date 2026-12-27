import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { transformWithEsbuild } from 'vite'
const compiled = await transformWithEsbuild(readFileSync('src/utils/recordingUrl.ts', 'utf8'), 'recordingUrl.ts', { target: 'es2020', format: 'esm' })
const { recordingHref, groupTracerPage } = await import(`data:text/javascript;base64,${Buffer.from(compiled.code).toString('base64')}`)
let checks = 0
function check(fn) { fn(); checks++ }
const params = new URLSearchParams('generation=9007199254740993&selected=9223372036854775807&sort=duration&direction=desc&class=com.demo.A&after=42')
const url = recordingHref('/s/session/cpu/call-tracer', params, { after: '9007199254740997', windowSequence: '9223372036854775807', selected: null })
const decoded = new URL(url, 'http://localhost').searchParams
check(() => assert.equal(decoded.get('generation'), '9007199254740993'))
check(() => assert.equal(decoded.get('after'), '9007199254740997'))
check(() => assert.equal(decoded.get('windowSequence'), '9223372036854775807'))
check(() => assert.equal(decoded.has('selected'), false))
check(() => assert.equal(decoded.get('sort'), 'duration'))
check(() => assert.equal(decoded.get('class'), 'com.demo.A'))
check(() => assert.equal(params.get('after'), '42'))
check(() => assert.equal(recordingHref('/s/session/cpu/call-tracer/settings', new URLSearchParams(), {}), '/s/session/cpu/call-tracer/settings'))
check(() => assert.equal(recordingHref('/s/session/cpu/call-tracer', new URLSearchParams('class=A'), { class: '' }), '/s/session/cpu/call-tracer'))
const boundedPage = [
  { sequence: '1', threadId: '9007199254740993', threadName: 'first', className: 'A', methodName: 'run', descriptor: '(I)V', methodId: 1 },
  { sequence: '2', threadId: '9007199254740994', threadName: 'second', className: 'A', methodName: 'run', descriptor: '(J)V', methodId: 2 },
  { sequence: '3', threadId: '9007199254740993', threadName: 'first', className: 'B', methodName: 'run', descriptor: '()V', methodId: 3 },
]
check(() => assert.deepEqual(groupTracerPage(boundedPage, 'thread').map(g => g.events.map(e => e.sequence)), [['1', '3'], ['2']]))
check(() => assert.deepEqual(groupTracerPage(boundedPage, 'class').map(g => g.events.map(e => e.sequence)), [['1', '2'], ['3']]))
check(() => assert.equal(groupTracerPage(boundedPage, 'method').length, 3))
check(() => assert.deepEqual(groupTracerPage(boundedPage, 'none')[0].events.map(e => e.sequence), ['1', '2', '3']))
check(() => assert.equal(groupTracerPage([], 'thread').length, 0))
console.log(JSON.stringify({ checks, failures: 0, purpose: 'URL precision preservation, restoration, and bounded-page display grouping' }))
