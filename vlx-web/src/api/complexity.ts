import { exactUnsigned } from '../utils/exactInteger'
export interface ComplexityConfig {
  configId: number; configVersion: string; active: boolean; className: string
  methodName: string; descriptor: string; scaleExpression: string; coverage: string; sampleCount: string
}
export interface ComplexityCatalog {
  schemaVersion: number
  sampleSorts?: { id: string; label: string }[]; sampleOrders?: { id: string; label: string }[]
  defaultSampleSort?: string; defaultSampleOrder?: string
  models: { id: string; basis: string; minimumN: string | number; formula: string; interceptUnit: string; coefficientUnit: string; parameterDomain: string }[]
  defaultBucketWidth: string; defaultIncludeExceptional: boolean; defaultPageLimit: number
  maxPageLimit: number; maxBuckets: number; minimumSamples: number; defaultSampleCapacity: number
  maxSampleCapacity: number; maxExpressionLength: number; ruleSyntax: string
  selectionRule: string; rSquaredExplanation: string; warning: string; retentionPolicy: string
}
export interface ComplexityStatus {
  schemaVersion: number; available: boolean; reason: string | null; recording: boolean
  readOnly: boolean; connected: boolean; controlAvailable: boolean; stale: boolean; capabilityReason: string | null
  generation?: string; lastSequence?: string; capacity?: string; retained?: string; attempted?: string
  accepted?: string; dropped?: string; extractionFailures?: string; exceptionalCalls?: string
  discardedInFlight?: string; inFlight?: string; truncated?: boolean; configs?: ComplexityConfig[]
  catalog: ComplexityCatalog
}
export interface ComplexitySample {
  sequence: string; generation: string; configId: number; configVersion: string; methodId: number
  threadId: string; startNanos: string; n: string; durationNanos: string; weight: string
  exceptional: boolean; availability: string
}
export interface ComplexitySamplePage {
  schemaVersion: number; configId: number; configVersion: string; generation: string; after: string
  windowSequence?: string; sort?: string; order?: string
  nextAfter: string; hasMore: boolean; limit: number; samples: ComplexitySample[]
  dropped: string; extractionFailures: string
}
export interface ComplexityModel {
  model: string; status: string; reason: string | null; interceptNanos: number | null; coefficient: number | null
  coefficientUnit: string; rSquared: number | null; rmseNanos: number | null; residualSumSquares: number | null
  sampleCount: string; distinctNCount: number; minN: string | null; maxN: string | null
}
export interface ComplexityBucket {
  lowerN: string; upperN: string; minN: string; maxN: string; count: string
  meanNanos: number | null; standardDeviationNanos: number | null; minNanos: string; maxNanos: string
}
export interface ComplexityAnalysis {
  schemaVersion: number; configId: number; configVersion: string; className: string; methodName: string
  descriptor: string; scaleExpression: string; status: string; reason: string | null
  sampleCount: string; excludedExceptional: string; rejectedSamples: string; distinctNCount: number
  minN: string | null; maxN: string | null; bucketWidth: string; buckets: ComplexityBucket[]
  models: ComplexityModel[]; selectedModel: string | null; warning: string
  chartPrecisionLimited: boolean; dropped: string; extractionFailures: string
}
export interface ComplexityCommandResult {
  schemaVersion: number; ok: boolean; confirmed: boolean; configId: number; configVersion: string; result: string
}
function decimal(value: unknown) {
  if (typeof value !== 'string') throw new Error('Complexity integer protocol mismatch: decimal strings are required')
  exactUnsigned(value)
}
export function validateComplexityStatus(s: ComplexityStatus) {
  if (s.schemaVersion !== 1 || !Array.isArray(s.catalog?.models)) throw new Error('Unsupported Complexity protocol or missing backend catalog')
  if (s.available) {
    for (const k of ['generation', 'lastSequence', 'capacity', 'retained', 'attempted', 'accepted', 'dropped', 'extractionFailures', 'exceptionalCalls', 'discardedInFlight', 'inFlight'] as const) decimal(s[k])
    s.configs?.forEach(c => { decimal(c.configVersion); decimal(c.sampleCount) })
  }
  return s
}
export function validateComplexitySamples(p: ComplexitySamplePage) {
  if (p.schemaVersion !== 1 || !Array.isArray(p.samples)) throw new Error('Unsupported Complexity samples protocol')
  for (const k of ['generation', 'configVersion', 'after', 'nextAfter', 'dropped', 'extractionFailures'] as const) decimal(p[k])
  if (p.windowSequence !== undefined) decimal(p.windowSequence)
  p.samples.forEach(s => { for (const k of ['sequence', 'generation', 'configVersion', 'threadId', 'startNanos', 'n', 'durationNanos', 'weight'] as const) decimal(s[k]) })
  return p
}
export function validateComplexityAnalysis(a: ComplexityAnalysis) {
  if (a.schemaVersion !== 1 || !Array.isArray(a.models) || !Array.isArray(a.buckets)) throw new Error('Unsupported Complexity analysis protocol')
  for (const k of ['configVersion', 'sampleCount', 'excludedExceptional', 'rejectedSamples', 'bucketWidth', 'dropped', 'extractionFailures'] as const) decimal(a[k])
  for (const k of ['minN', 'maxN'] as const) if (a[k] !== null) decimal(a[k])
  if (!Number.isSafeInteger(a.distinctNCount) || a.distinctNCount < 0) throw new Error('Distinct scale count is not a safe integer')
  a.models.forEach(m => {
    if (!Number.isSafeInteger(m.distinctNCount) || m.distinctNCount < 0) throw new Error('Model distinct scale count is not a safe integer')
    for (const k of ['sampleCount'] as const) decimal(m[k])
    for (const k of ['minN', 'maxN'] as const) if (m[k] !== null) decimal(m[k])
    for (const k of ['interceptNanos', 'coefficient', 'rSquared', 'rmseNanos', 'residualSumSquares'] as const) if (m[k] !== null && !Number.isFinite(m[k])) throw new Error('Backend fit result contains a non-finite number')
  })
  a.buckets.forEach(b => {
    for (const k of ['lowerN', 'upperN', 'minN', 'maxN', 'count', 'minNanos', 'maxNanos'] as const) decimal(b[k])
    for (const k of ['meanNanos', 'standardDeviationNanos'] as const) if (b[k] !== null && !Number.isFinite(b[k])) throw new Error('Backend display bucket contains a non-finite number')
  })
  return a
}
