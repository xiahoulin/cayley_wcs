import { auth, sameSession } from '../store/auth.ts'
import { isBrowserAccess } from '../browser-session.ts'

/** A one-use hint, scoped to the originating login. Never an authorization credential. */
export type UserActivity = () => boolean
let gesture: Event | undefined
let confirmed: UserActivity | undefined

// Check the event dispatch itself. A "recent input" timer would let concurrent pollers borrow a click.
if (typeof window !== 'undefined') {
  for (const type of ['click', 'submit', 'change', 'keydown']) {
    window.addEventListener(type, event => {
      const key = event as KeyboardEvent
      const allowed = type !== 'keydown' || (!key.repeat && !key.isComposing && key.key === 'Enter')
      gesture = event.isTrusted && allowed ? event : undefined
    }, true)
  }
}

// Capture before a file picker, file read or server-side compatibility check. The caller explicitly
// hands the result to its final business request. Nothing remains available to a concurrent timer.
export function captureUserActivity(): UserActivity | undefined {
  if (confirmed) {
    const hint = confirmed
    confirmed = undefined
    return hint
  }
  if (!gesture?.eventPhase || !isBrowserAccess(auth.token)) return
  gesture = undefined
  const access = auth.token
  let used = false
  return () => {
    if (used) return false
    used = true
    return sameSession(access, auth.token)
  }
}

// The synchronous confirmation click resolves a Promise. Permit its immediate await continuation,
// then discard the hint in the same microtask checkpoint, before any timer or network callback.
export function resolveConfirmation(resolve: (result: boolean) => void, result: boolean) {
  const hint = result ? captureUserActivity() : undefined
  confirmed = hint
  resolve(result)
  if (hint) queueMicrotask(() => {
    if (confirmed === hint) confirmed = undefined
  })
}
