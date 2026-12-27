import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { transformWithEsbuild } from 'vite'
async function compile(path) { return (await transformWithEsbuild(readFileSync(path, 'utf8'), path, { target: 'es2020', format: 'esm' })).code }
const url = code => `data:text/javascript;base64,${Buffer.from(code).toString('base64')}`
const integers = url(await compile('src/utils/exactInteger.ts'))
const labels = (await compile('src/utils/traceWait.ts')).replace('"./exactInteger"', JSON.stringify(integers))
const { waitLabel, uncoveredWallLabel, traceCount, traceNanos } = await import(url(labels))
let checks = 0
function check(fn) { fn(); checks++ }
check(() => assert.equal(waitLabel({}, '5000'), 'Not measured'))
check(() => assert.equal(waitLabel({ waitMeasured: true, waitComplete: true }, '0'), '0 ns · complete'))
check(() => assert.equal(waitLabel({ waitMeasured: true, waitComplete: false }, '1500'), '1.5 µs · incomplete'))
check(() => assert.equal(uncoveredWallLabel({ waitMeasured: true, waitComplete: false, uncoveredWallNanos: '3000' }), 'Unavailable'))
check(() => assert.equal(uncoveredWallLabel({ waitMeasured: true, waitComplete: true, uncoveredWallNanos: null }), 'Unavailable'))
check(() => assert.equal(traceNanos(9007199254740992), 'Precision unavailable'))
check(() => assert.equal(traceNanos('9007199254740993'), '9007199.25 s'))
check(() => assert.equal(traceCount('9223372036854775807'), '9,223,372,036,854,775,807'))
console.log(JSON.stringify({ checks, failures: 0, purpose: 'Wait tri-state labels, complete zero, unknown uncovered wall time, and exact trace fields' }))
