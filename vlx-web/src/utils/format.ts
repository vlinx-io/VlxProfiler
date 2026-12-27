// `permyriad` is integer basis points (1/100th of a percent; 100% = 10000),
// matching the backend encoding for CPU load telemetry channels.
export type Unit = 'nanos' | 'bytes' | 'count' | 'percent' | 'permyriad'

export function formatNanos(ns: number): string {
  if (!isFinite(ns)) return '-'
  const abs = Math.abs(ns)
  if (abs < 1_000) return `${ns.toFixed(0)} ns`
  if (abs < 1_000_000) return `${(ns / 1_000).toFixed(1)} µs`
  if (abs < 1_000_000_000) return `${(ns / 1_000_000).toFixed(1)} ms`
  if (abs < 60_000_000_000) return `${(ns / 1_000_000_000).toFixed(2)} s`
  const s = ns / 1_000_000_000
  return `${Math.floor(s / 60)}m ${(s % 60).toFixed(0)}s`
}

export function formatBytes(b: number): string {
  if (!isFinite(b)) return '-'
  const abs = Math.abs(b)
  if (abs < 1024) return `${b.toFixed(0)} B`
  if (abs < 1024 ** 2) return `${(b / 1024).toFixed(1)} KB`
  if (abs < 1024 ** 3) return `${(b / 1024 ** 2).toFixed(1)} MB`
  return `${(b / 1024 ** 3).toFixed(2)} GB`
}

export function formatCount(n: number): string {
  if (!isFinite(n)) return '-'
  const abs = Math.abs(n)
  if (abs < 10_000) return n.toLocaleString('en-US')
  if (abs < 1_000_000) return `${(n / 1_000).toFixed(1)}K`
  if (abs < 1_000_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  return `${(n / 1_000_000_000).toFixed(2)}B`
}

export function formatValue(v: number, unit: Unit): string {
  switch (unit) {
    case 'nanos':
      return formatNanos(v)
    case 'bytes':
      return formatBytes(v)
    case 'percent':
      return `${v.toFixed(1)}%`
    case 'permyriad':
      return `${(v / 100).toFixed(1)}%`
    default:
      return formatCount(v)
  }
}

export function formatPercent(part: number, whole: number): string {
  if (!whole) return '0%'
  return `${((part / whole) * 100).toFixed(1)}%`
}

export function formatTimestamp(ms: number): string {
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

/** Shorten fully qualified method names to `ClassName.methodName` for tables; full name goes in `title`. */
export function shortenMethod(name: string): string {
  const parts = name.split('.')
  if (parts.length <= 2) return name
  const short = parts.slice(-2)
  // Hidden lambda/method-reference classes look like DemoApp$$Lambda.0x0000000701000a08.run;
  // taking only the last two segments would show a bare hex address, so keep one extra segment.
  if (/^0x[0-9a-f]+$/i.test(short[0]) && parts.length >= 3) {
    return parts.slice(-3).join('.')
  }
  return short.join('.')
}

/** Extract the package name for Flame Graph coloring and package grouping. */
export function packageOf(name: string): string {
  const lastDot = name.lastIndexOf('.')
  if (lastDot < 0) return ''
  const cls = name.slice(0, lastDot)
  const dot2 = cls.lastIndexOf('.')
  return dot2 < 0 ? cls : cls.slice(0, dot2)
}
