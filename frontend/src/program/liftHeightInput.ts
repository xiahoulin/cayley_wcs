import { localIssue } from '../utils/diagnostic.ts'
import {binding, bindingText} from './model'

export const liftHeightMaxMm = 60
export const liftHeightProtocolMax = 0.06

function shiftHeight(value: number, places: number): number {
  // Shift the decimal exponent so a stored 0.0583 displays as 58.3 mm.
  const [digits, exponent = '0'] = String(value).split('e')
  return Number(`${digits}e${Number(exponent) + places}`)
}

export function liftHeightInputText(value: unknown): string {
  return typeof value === 'number' ? String(shiftHeight(value, 3)) : bindingText(value)
}

export function liftHeightInput(text: string, previous: unknown): unknown {
  // Existing program files can supply the native value through an expression.
  if (text.startsWith('=')) return binding(text)
  const millimeters = Number(text)
  if (!text.trim() || !Number.isFinite(millimeters) || millimeters < 0 || millimeters > liftHeightMaxMm) {
    throw new Error(localIssue('LIFT_HEIGHT', `高度(mm)须填写 0～${liftHeightMaxMm} 之间的数字`))
  }
  if (typeof previous === 'number' && liftHeightInputText(previous) === text) return previous
  return shiftHeight(millimeters, -3)
}
