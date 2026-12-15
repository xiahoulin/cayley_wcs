import { captureSso } from './browser-session.ts'

// Store only the presence of a callback here. The protocol module owns the single-use response.
let pending = captureSso()

export function callbackPending() { return pending }

export function takeCallback() {
  const value = pending
  pending = false
  return value
}
