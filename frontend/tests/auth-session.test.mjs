import assert from 'node:assert/strict'
import test from 'node:test'

const values = new Map()
Object.defineProperty(globalThis, 'localStorage', { value: {
  getItem: key => values.get(key) ?? null,
  setItem: (key, value) => values.set(key, value),
  removeItem: key => values.delete(key),
} })
globalThis.location = { hash: '#/dashboard' }
const { auth, sameSession } = await import('../src/store/auth.ts')

test('forbidden and transient dependency failures keep the current login', () => {
  auth.setSession('active', 'Alice')
  auth.onAuthFailure(403, 'Bearer active')
  auth.onAuthFailure(503, 'Bearer active')
  assert.equal(auth.token, 'active')
  assert.equal(location.hash, '#/dashboard')
})

test('only a 401 for this session clears the login', () => {
  auth.setSession('active', 'Alice')
  auth.onAuthFailure(401, 'Bearer earlier')
  auth.onAuthFailure(401)
  assert.equal(auth.token, 'active')
  auth.onAuthFailure(401, 'Bearer active')
  assert.equal(auth.token, '')
  assert.equal(location.hash, '#/login')
  assert.equal(localStorage.getItem('cayleywcs_token'), null)
})

test('a late logout in one tab does not remove a different login from storage', () => {
  auth.setSession('active', 'Alice')
  localStorage.setItem('cayleywcs_token', 'another')
  localStorage.setItem('cayleywcs_user', 'Bob')
  auth.logout()
  assert.equal(auth.token, '')
  assert.equal(localStorage.getItem('cayleywcs_token'), 'another')
  assert.equal(localStorage.getItem('cayleywcs_user'), 'Bob')
})

const hs = { typ: 'JWT', alg: 'HS256' }
const rsa = { typ: 'JWT', alg: 'RS256', kid: 'wcs-new' }
const identity = { iss: 'cayley-wcs', aud: 'wcs-admin', token_use: 'access', tenant_id: 2, sid: 'b2.' + 's'.repeat(43) }
const signed = { ...identity, user_id: 7, sub: '7' }
function jwt(header, payload) {
  return [header, payload].map(value => Buffer.from(JSON.stringify(value)).toString('base64url')).join('.') + '.signature'
}

test('WCS signing transitions preserve only the same tenant, user and browser session', () => {
  const old = jwt(hs, { ...identity, sub: 7 })
  const current = jwt(rsa, signed)
  for (const token of [jwt(hs, { tenant_id: 2, sub: 7 }), jwt(rsa, { ...signed, sid: 't'.repeat(64) }), old]) {
    auth.setSession(token, 'Alice')
    assert.equal(auth.localProjectScope, '2:7')
  }
  localStorage.setItem('cayleywcs_token', current)
  auth.syncStorage()
  assert.equal(auth.token, current)
  assert.equal(auth.localProjectScope, '2:7')
  assert.ok(sameSession(current, old))
  assert.ok(sameSession(current, jwt({ ...rsa, kid: 'wcs-next' }, signed)))
  for (const changes of [{ tenant_id: 3 }, { user_id: 8, sub: '8' }, { sid: 'b2.' + 'x'.repeat(43) }]) {
    assert.equal(sameSession(current, jwt(rsa, { ...signed, ...changes })), false)
  }
})

test('foreign or conflicting JWT identities cannot select a local project partition', () => {
  for (const token of [
    jwt(hs, signed), jwt(hs, { tenant_id: 2, sub: '7' }), jwt({ ...rsa, kid: 'rm-new' }, signed),
    ...[{ iss: 'cayley-rm' }, { aud: 'wms-admin' }, { token_use: 'refresh' }, { sid: undefined },
      { sid: 'other' }, { user_id: 8 }, { sub: 7 }, { sub: '07' }, { user_id: '7' }, { tenant_id: '2' },
      { user_id: 2 ** 53, sub: String(2 ** 53) }, { tenant_id: 0 }, { user_id: undefined }].map(changes =>
      jwt(rsa, { ...signed, ...changes })),
  ]) {
    auth.setSession(token, 'Alice')
    assert.equal(auth.localProjectScope, '')
    assert.equal(sameSession(token, jwt(rsa, signed)), false)
  }
})
