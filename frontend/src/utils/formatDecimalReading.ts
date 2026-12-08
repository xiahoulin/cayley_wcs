export function formatDecimalReading(value: number | string, fractionDigits?: number): string {
  const text = String(value)
  const match = /^([+-]?)(\d*)(?:\.(\d*))?(?:e([+-]?\d+))?$/i.exec(text.trim())
  if (!match || (!match[2] && !match[3])) return text
  const [, sign = '', whole = '', fraction = '', exponentText] = match
  if (exponentText === undefined && fractionDigits === undefined) return text

  const exponent = Number(exponentText ?? 0)
  // Bounds cover finite double telemetry and prevent an invalid exponent from allocating a large string.
  if (Math.abs(exponent) > 324) return '—'
  const digits = whole + fraction
  const decimalAt = whole.length + exponent
  const wholeLength = Math.max(0, decimalAt)
  const integer = digits.slice(0, wholeLength).padEnd(wholeLength, '0').replace(/^0+(?=\d)/, '') || '0'
  const decimals = decimalAt < 0 ? '0'.repeat(-decimalAt) + digits : digits.slice(decimalAt)
  const displayDecimals = fractionDigits === undefined ? decimals : decimals.slice(0, fractionDigits).padEnd(fractionDigits, '0')
  return sign + integer + (displayDecimals ? '.' + displayDecimals : '')
}
