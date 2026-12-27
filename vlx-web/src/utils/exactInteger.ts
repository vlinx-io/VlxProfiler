/** Long integers in JSON are transmitted as decimal strings; reject unsafe numbers before parsing. */
export type DecimalInteger = string

export function exactInteger(value: unknown): bigint {
  if (typeof value === 'string' && /^-?(0|[1-9]\d*)$/.test(value)) return BigInt(value)
  if (typeof value === 'number' && Number.isSafeInteger(value)) return BigInt(value)
  throw new Error('Backend returned an invalid or precision-unsafe integer')
}

export function exactUnsigned(value: unknown): bigint {
  const n = exactInteger(value)
  if (n < 0n) throw new Error('Backend returned a negative value for an unsigned integer')
  return n
}

export function formatExactCount(value: unknown): string {
  return exactInteger(value).toLocaleString('en-US')
}

function decimal(value: bigint, unit: bigint, digits: number): string {
  const scale = 10n ** BigInt(digits)
  const rounded = (value * scale + unit / 2n) / unit
  const whole = rounded / scale
  return digits ? `${whole}.${String(rounded % scale).padStart(digits, '0')}` : String(whole)
}

/** Round only for final display; raw nanosecond values are preserved for tooltips and exports. */
export function formatExactNanos(value: unknown): string {
  const n = exactInteger(value)
  const a = n < 0n ? -n : n
  const sign = n < 0n ? '−' : ''
  if (a < 1_000n) return `${sign}${a} ns`
  if (a < 1_000_000n) return `${sign}${decimal(a, 1_000n, 1)} µs`
  if (a < 1_000_000_000n) return `${sign}${decimal(a, 1_000_000n, 1)} ms`
  return `${sign}${decimal(a, 1_000_000_000n, 2)} s`
}

/** Plot positions are display approximations; subtract the origin in BigInt first to avoid collapsing large nearby integers. */
export function plotFraction(value: unknown, minimum: unknown, maximum: unknown): number {
  const n = exactInteger(value), lo = exactInteger(minimum), hi = exactInteger(maximum)
  if (hi < lo) throw new Error('Invalid plot range')
  if (hi === lo) return 0.5
  const bounded = n < lo ? lo : n > hi ? hi : n
  return Number(((bounded - lo) * 1_000_000n) / (hi - lo)) / 1_000_000
}
