import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { transformWithEsbuild } from 'vite'

const result = await transformWithEsbuild(readFileSync('src/utils/exactInteger.ts', 'utf8'), 'exactInteger.ts', { target: 'es2020', format: 'esm' })
const { exactInteger, exactUnsigned, formatExactCount, formatExactNanos, plotFraction } = await import(`data:text/javascript;base64,${Buffer.from(result.code).toString('base64')}`)
let checks = 0
function check(fn) { fn(); checks++ }
check(() => assert.equal(exactInteger('9223372036854775807'), 9223372036854775807n))
check(() => assert.equal(exactInteger('-9007199254740993'), -9007199254740993n))
check(() => assert.equal(exactInteger(42), 42n))
for (const n of [9007199254740992, Infinity, NaN, 1.5, '1e9', '01', ' 1', null]) check(() => assert.throws(() => exactInteger(n)))
check(() => assert.throws(() => exactUnsigned('-1')))
check(() => assert.equal(formatExactCount('9007199254740993'), '9,007,199,254,740,993'))
check(() => assert.equal(formatExactNanos('999'), '999 ns'))
check(() => assert.equal(formatExactNanos('1500'), '1.5 µs'))
check(() => assert.equal(formatExactNanos('1500000'), '1.5 ms'))
check(() => assert.equal(formatExactNanos('9007199254740993'), '9007199.25 s'))
check(() => assert.equal(plotFraction('9007199254740993', '9007199254740992', '9007199254740994'), 0.5))
check(() => assert.equal(plotFraction('2', '2', '2'), 0.5))
check(() => assert.equal(plotFraction('-2', '0', '10'), 0))
check(() => assert.throws(() => plotFraction('2', '10', '0')))
console.log(JSON.stringify({ checks, failures: 0, purpose: 'Exact integer parsing, formatting, and plot scaling boundaries' }))
