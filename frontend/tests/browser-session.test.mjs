import { test, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import {
  BrowserSession, browserSession, browserSid, browserExpiresSoon, isBrowserAccess,
} from '../src/browser-session.ts'

const origin = 'https://frontend.invalid'
const prefix = origin + '/api/wcs/auth/v2/'
const key = 'cayley.wcs.browser.v2'
const sid = 'b2.' + 'a'.repeat(43)
const other = 'b2.' + 'b'.repeat(43)
const storage = new Map()
const calls = []
const put = (name, value) => Object.defineProperty(globalThis, name, { configurable: true, value })
const now = () => Math.floor(Date.now() / 1000)
function token(id = sid, seconds = 900) {
  const encoded = Buffer.from(JSON.stringify({ sid: id, exp: now() + seconds })).toString('base64url')
  return 'e30.' + encoded + '.signature'
}
function grant(generation = 1, id = sid) {
  return {
    access_token: token(id), session_version: 2, generation, expire: 15,
    idle_expires_at: now() + 7 * 86400, absolute_expires_at: now() + 30 * 86400,
  }
}
function ok(data) {
  return new Response(JSON.stringify({ isSuccess: true, code: '0', data }), { status: 200 })
}
function mock(handler) {
  put('fetch', async (url, options) => {
    calls.push({ url, ...options })
    return handler(url, options)
  })
}
let page
beforeEach(() => {
  storage.clear()
  calls.length = 0
  page = new BrowserSession('/api/wcs/')
  let queue = Promise.resolve()
  put('navigator', { locks: { request(name, fn) {
    assert.equal(name, key)
    const run = queue.then(fn)
    queue = run.catch(() => {})
    return run
  } } })
  put('location', { origin })
  put('localStorage', { getItem: name => storage.get(name), setItem: (name, value) => storage.set(name, value) })
  put('isSecureContext', true)
  mock(() => ok(grant()))
})

test('SSO logout shares the Web Lock, requires the active sid and only accepts status results', async () => {
  storage.set(key, JSON.stringify({ sid }))
  await assert.rejects(page.logoutSso(token(other)), { code: 'session_replaced' })
  assert.equal(calls.length, 0)
  for (const response of [{ status: 'NOTIFIED', redirect: 'private' }, {}, true, { status: 'UNKNOWN' }]) {
    mock(() => ok(response))
    await assert.rejects(page.logoutSso(token()), { code: 'invalid_response' })
    assert.equal(JSON.parse(storage.get(key)).sid, sid)
  }
  mock((url, options) => {
    assert.equal(url, origin + '/api/wcs/auth/sso/logout')
    assert.equal(options.credentials, 'same-origin')
    assert.equal(options.redirect, 'error')
    assert.equal(options.headers['X-Session-Sid'], sid)
    assert.match(options.headers['X-Session-Request'], /^[0-9a-f]{32}$/)
    assert.equal(options.headers.Authorization, undefined)
    assert.equal(options.body, '{}')
    return ok({ status: 'NOTIFIED' })
  })
  const end = page.logoutSso(token())
  const competing = new BrowserSession('/api/wcs').logout(token())
  assert.equal(await end, 'NOTIFIED')
  await assert.rejects(competing, { code: 'session_replaced' })
  assert.equal(JSON.parse(storage.get(key)).sid, '')
  assert.equal(calls.length, 5)
})

test('uses only the same HTTPS site, no downgrade, query string, credentials in URLs or missing lock', async () => {
  for (const base of ['http://frontend.invalid/api', '//external.invalid', '/api?debug=1', '/api#s',
    'https://n:p@frontend.invalid/api']) {
    await assert.rejects(new BrowserSession(base).login('demo', 'fixture'), { code: 'browser_unsupported' })
  }
  put('isSecureContext', false)
  await assert.rejects(page.login('demo', 'fixture'), { code: 'browser_unsupported' })
  put('isSecureContext', true)
  put('navigator', {})
  await assert.rejects(page.login('demo', 'fixture'), { code: 'browser_unsupported' })
  assert.equal(calls.length, 0)
})

test('keeps cookie material out of request bodies, JS grants and cross-tab coordination metadata', async () => {
  assert.equal(browserSession('/api/'), browserSession('/api'))
  const login = await page.login('demo', 'fixture')
  assert.deepEqual(JSON.parse(storage.get(key)), { sid })
  mock(url => ok(url.endsWith('logout') ? true : grant(2)))
  await page.refresh(login.access_token)
  const metadata = JSON.parse(storage.get(key))
  assert.deepEqual(Object.keys(metadata).sort(), ['request', 'sid', 'until'])
  assert.equal(metadata.sid, sid)
  assert.equal(metadata.request, calls[1].headers['X-Session-Request'])
  await page.logout(login.access_token)
  assert.deepEqual(JSON.parse(storage.get(key)), { sid: '' })
  assert.deepEqual(calls.map(c => c.url), ['login', 'refresh', 'logout'].map(op => prefix + op))
  assert.deepEqual(calls.map(c => JSON.parse(c.body)), [{ user_name: 'demo', password: 'fixture' }, {}, {}])
  assert.deepEqual(calls.map(c => c.headers['X-Session-Sid']), [undefined, sid, sid])
  for (const call of calls) {
    assert.equal(call.method, 'POST')
    assert.equal(call.cache, 'no-store')
    assert.equal(call.mode, 'same-origin')
    assert.equal(call.credentials, 'same-origin')
    assert.equal(call.redirect, 'error')
    assert.equal(call.headers.Authorization, undefined)
    assert.match(call.headers['X-Session-Request'], /^[0-9a-f]{32}$/)
  }
  assert.equal(new Set(calls.map(c => c.headers['X-Session-Request'])).size, 3)
})

test('invalid or legacy grants cannot bootstrap a V2 refresh', async () => {
  for (const data of [null, { ...grant(), refresh_token: 'unexpected' }, { ...grant(), expire: 30 },
    { ...grant(), access_token: token('old') }, { ...grant(), session_version: 1 }, grant(0)]) {
    mock(() => ok(data))
    await assert.rejects(page.login('demo', 'fixture'), { code: 'invalid_response' })
  }
  assert.equal(storage.size, 0)
  await assert.rejects(page.refresh(token()), { status: 401 })
  assert.equal(calls.length, 6)
})

test('combines same-page refreshes and serializes two pages with the same request ID', async () => {
  const access = (await page.login('demo', 'fixture')).access_token
  const tab = new BrowserSession('/api/wcs')
  const next = grant(2)
  let active = 0, max = 0
  mock(async () => {
    ++active
    max = Math.max(max, active)
    await new Promise(resolve => setImmediate(resolve))
    --active
    return ok(next)
  })
  const one = page.refresh(access)
  assert.equal(one, page.refresh(access))
  assert.deepEqual(await Promise.all([one, tab.refresh(access)]), [next, next])
  assert.equal(max, 1)
  assert.equal(calls.length, 3)
  const request = calls[1].headers['X-Session-Request']
  assert.equal(calls[2].headers['X-Session-Request'], request)
  storage.set(key, JSON.stringify({ sid, request, until: Date.now() - 1 }))
  await tab.refresh(next.access_token)
  assert.notEqual(calls[3].headers['X-Session-Request'], request)
})

test('one transport retry keeps the attempt identity, never retries login or logout', async () => {
  const access = (await page.login('demo', 'fixture')).access_token
  mock(() => {
    if (calls.length === 2) throw new Error('lost response')
    return ok(grant(2))
  })
  assert.equal((await page.refresh(access)).generation, 2)
  assert.equal(calls[1].headers['X-Session-Request'], calls[2].headers['X-Session-Request'])
  mock(() => { throw new Error('offline') })
  await assert.rejects(page.refresh(access), { code: 'transport_failed' })
  assert.equal(calls.length, 5)
  await assert.rejects(page.logout(access), { code: 'transport_failed' })
  await assert.rejects(page.refresh(access), { status: 401 })
  await assert.rejects(page.login('demo', 'fixture'), { code: 'transport_failed' })
  assert.equal(calls.length, 7)
})

test('HTTP refusals do not trigger retries or fallback', async () => {
  const access = (await page.login('demo', 'fixture')).access_token
  for (const status of [401, 403, 404, 409, 429, 503]) {
    mock(() => new Response(null, { status }))
    await assert.rejects(page.refresh(access), { status })
  }
  assert.equal(calls.length, 7)
})

test('old tab cannot adopt or end another login', async () => {
  const access = (await page.login('demo', 'fixture')).access_token
  mock(() => ok(grant(2, other)))
  await assert.rejects(page.refresh(access), { code: 'session_replaced' })
  await new BrowserSession('/api/wcs').login('other', 'fixture')
  await assert.rejects(page.refresh(access), { status: 401 })
  await assert.rejects(page.logout(access), { status: 401 })
  assert.equal(calls.length, 3)
  assert.deepEqual(JSON.parse(storage.get(key)), { sid: other })
})

test('late refresh cannot restore a logged-out page', async () => {
  const access = (await page.login('demo', 'fixture')).access_token
  let release, entered
  const started = new Promise(resolve => { entered = resolve })
  mock(url => {
    if (url.endsWith('logout')) return ok(true)
    entered()
    return new Promise(resolve => { release = () => resolve(ok(grant(2))) })
  })
  const late = page.refresh(access)
  await started
  const end = page.logout(access)
  release()
  await assert.rejects(late, { code: 'superseded' })
  await end
  await assert.rejects(page.refresh(access), { status: 401 })
  assert.equal(calls.length, 3)
})

test('parses only versioned session identifiers and treats malformed expiration as stale', () => {
  assert.equal(browserSid(token()), sid)
  assert.equal(browserExpiresSoon(token(sid, 30)), true)
  assert.equal(browserExpiresSoon(token(sid, 90)), false)
  for (const invalid of ['', 'abc', null, 'a.?.x', 'a.' + 'z'.repeat(16384) + '.x']) {
    assert.equal(isBrowserAccess(invalid), false)
    assert.equal(browserExpiresSoon(invalid), true)
  }
  assert.equal(browserSid(token('legacy')), '')
})
