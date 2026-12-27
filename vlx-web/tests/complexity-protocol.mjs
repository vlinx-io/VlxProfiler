import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { transformWithEsbuild } from 'vite'

async function compile(path) { return (await transformWithEsbuild(readFileSync(path, 'utf8'), path, { target: 'es2020', format: 'esm' })).code }
const url = code => `data:text/javascript;base64,${Buffer.from(code).toString('base64')}`
const integers = url(await compile('src/utils/exactInteger.ts'))
const source = (await compile('src/api/complexity.ts')).replace('"../utils/exactInteger"', JSON.stringify(integers))
const { validateComplexityAnalysis } = await import(url(source))
// Numeric protocol boundary fixture: validates client-side decoding only, not JVM performance collection.
const analysis = () => ({ schemaVersion: 1, configVersion: '1', sampleCount: '3', excludedExceptional: '0', rejectedSamples: '0', bucketWidth: '1', dropped: '0', extractionFailures: '0', minN: '1', maxN: '3', distinctNCount: 3, models: [], buckets: [{ lowerN: '1', upperN: '1', minN: '1', maxN: '1', count: '1', minNanos: '9007199254740993', maxNanos: '9223372036854775807', meanNanos: null, standardDeviationNanos: null }] })
let checks = 0
function check(fn) { fn(); checks++ }
check(() => assert.equal(validateComplexityAnalysis(analysis()).buckets[0].meanNanos, null))
check(() => assert.equal(validateComplexityAnalysis(analysis()).buckets[0].maxNanos, '9223372036854775807'))
check(() => { const a = analysis(); a.buckets[0].maxNanos = 9007199254740992; assert.throws(() => validateComplexityAnalysis(a)) })
check(() => { const a = analysis(); a.buckets[0].standardDeviationNanos = Infinity; assert.throws(() => validateComplexityAnalysis(a)) })
check(() => { const a = analysis(); a.distinctNCount = 9007199254740992; assert.throws(() => validateComplexityAnalysis(a)) })
check(() => { const a = analysis(); a.buckets[0].meanNanos = 0; a.buckets[0].standardDeviationNanos = 0; assert.equal(validateComplexityAnalysis(a).buckets[0].meanNanos, 0) })
console.log(JSON.stringify({ checks, failures: 0, purpose: 'Complexity nullable statistics, exact integer extrema, and invalid float boundaries; protocol-only numeric fixture' }))
