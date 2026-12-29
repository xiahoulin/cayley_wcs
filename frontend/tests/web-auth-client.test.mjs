import assert from 'node:assert/strict'
import { AxiosError } from 'axios'
import { readFileSync } from 'node:fs'
import { registerHooks, stripTypeScriptTypes } from 'node:module'
import { test, beforeEach } from 'node:test'

const storage = new Map()
Object.defineProperty(globalThis, 'localStorage', { value: {
  getItem: key => storage.get(key) ?? null,
  setItem: (key, value) => storage.set(key, String(value)),
  removeItem: key => storage.delete(key),
} })
const origin = 'https://wcs.verify.invalid'
globalThis.location = { origin, href: origin + '/', protocol: 'https:', hash: '#/dashboard' }
globalThis.isSecureContext = true
Object.defineProperty(globalThis, 'navigator', { value: { locks: { request: (_key, job) => job() } } })

const sid = 'b2.' + 's'.repeat(43)
function token(expiry, login = sid, user = 7, rsa = false) {
  const header = rsa ? { typ: 'JWT', alg: 'RS256', kid: 'wcs-new' } : { typ: 'JWT', alg: 'HS256' }
  const payload = { iss: 'cayley-wcs', aud: 'wcs-admin', token_use: 'access', tenant_id: 2, sid: login,
    exp: Math.floor(Date.now() / 1000) + expiry, ...(rsa ? { sub: String(user), user_id: user } : { sub: user }) }
  return [header, payload].map(value => Buffer.from(JSON.stringify(value)).toString('base64url')).join('.') + '.signature'
}
function grant(access = token(900)) {
  return { access_token: access, user_name: 'Alice', session_version: 2, expire: 15, generation: 2,
    idle_expires_at: 10000000000, absolute_expires_at: 10000000001 }
}
function reply(data, status = 200) {
  return Response.json({ isSuccess: status === 200, data }, { status })
}

// Inject only the Vite build-time flags. Exercise the real Axios interceptors, Vue store and V2 module.
async function client(flag, base = '/api/wcs') {
  const env = { VITE_BROWSER_SESSION_V2: flag, VITE_BASE_API: base }
  const hooks = registerHooks({
    load(url, context, nextLoad) {
      if (url.includes('/src/api/client.ts?')) {
        const source = readFileSync(new URL(url), 'utf8').replaceAll('import.meta.env', JSON.stringify(env))
        return { shortCircuit: true, format: 'module', source: stripTypeScriptTypes(source) }
      }
      return nextLoad(url, context)
    },
  })
  try {
    return await import('../src/api/client.ts?test=' + Math.random())
  } finally { hooks.deregister() }
}

const listeners = new Map()
globalThis.window = { addEventListener(type, handler) { listeners.set(type, handler) } }
function gesture(type, action, changes = {}) {
  const event = { type, eventPhase: 1, isTrusted: true, ...changes }
  listeners.get(type)(event)
  try { return action() } finally { event.eventPhase = 0 }
}
const { auth } = await import('../src/store/auth.ts')
const { captureUserActivity } = await import('../src/utils/userActivity.ts')
const { confirmAction, finishConfirmation } = await import('../src/utils/confirm.ts')
const enabled = await client('true')
const classic = await client(undefined)
const wrongFlag = await client('TRUE')
const remote = await client('true', 'https://other.invalid/api')
let calls
let web
let api
beforeEach(() => {
  auth.logout()
  storage.clear()
  location.hash = '#/dashboard'
  calls = []
  web = () => { throw new Error('unexpected web request') }
  api = () => ({ result: true })
  globalThis.fetch = async (url, options) => {
    const path = new URL(url).pathname
    calls.push(path)
    assert.equal(new URL(url).origin, origin)
    assert.equal(options.credentials, 'same-origin')
    assert.equal(options.headers.Authorization, undefined)
    return web(path, JSON.parse(options.body), options.headers['X-Session-Request'])
  }
  for (const current of [enabled, classic, wrongFlag, remote]) {
    current.default.defaults.adapter = async config => {
      calls.push(config.url)
      const data = await api(config)
      return { data: { isSuccess: true, data }, status: 200, headers: {}, config }
    }
  }
})

function restore(access) {
  auth.setSession(access, 'Alice')
  storage.set('cayley.wcs.browser.v2', JSON.stringify({ sid }))
}

test('API diagnostics explain the reason and preserve control-flow codes', async () => {
  const error = { isSuccess: false, code: 4223, errorMessage: '请求失败', data: { client_secret: 'private' },
    diagnostic: { code: 'WCS_INVALID_STATION', reason: '缺少目标站点', suggestion: '请填写站点名称' } }
  classic.default.defaults.adapter = async config => ({ data: error, status: 200, headers: {}, config })
  await assert.rejects(classic.post('/program/save'), e => e instanceof classic.ApiError && e.code === 4223 &&
    /缺少目标站点.*请填写站点名称.*WCS_INVALID_STATION.*4223/.test(e.message) && !e.message.includes('private'))
  classic.default.defaults.adapter = async config => ({ data: { ...error, diagnostic: null, errorMessage: '旧版参数错误' }, status: 200, headers: {}, config })
  await assert.rejects(classic.post('/program/save'), /旧版参数错误.*4223/)
  classic.default.defaults.adapter = async config => ({ data: '<html>private</html>', status: 200, headers: {}, config })
  await assert.rejects(classic.post('/program/save'), /WCS_RESPONSE_INVALID/)
})

test('malformed classic login and logout replies have distinct codes', async () => {
  api = () => ({ user_name: 'Alice' })
  await assert.rejects(classic.signIn('Alice', 'unit-only'), /WCS_LOGIN_PROTOCOL/)
  auth.setSession('local-test', 'Alice')
  api = () => false
  await assert.rejects(classic.signOut(), /WCS_LOGOUT_UNKNOWN/)
})

test('direct RM failures show only error evidence and never assume missing feedback', async () => {
  const rmError = { code: 'PROTOCOL_EXCEPTION_TIMEOUT', source: 'rm', message: '等待超时', reason: '车辆未确认到站',
    suggestion: '请核对当前任务', original_source: 'seer', original_code: 'VND-007', original_message: 'vendor refusal',
    permit: 'private' }
  const payload = { isSuccess: false, code: 4241, errorMessage: '无法完成操作', diagnostic: { code: rmError.code },
    data: { rmError, token: 'private', payload: 'private' } }
  classic.default.defaults.adapter = async config => ({ data: payload, status: 200, headers: {}, config })
  await assert.rejects(classic.post('/device/test'), e => e.code === 4241 &&
    /车辆未确认到站.*核对当前任务.*确认结果前勿手动补发.*rm.*PROTOCOL_EXCEPTION_TIMEOUT.*4241.*seer.*VND-007.*vendor refusal/.test(e.message)
    && !e.message.includes('private'))
  rmError.original_message = 'access_token=private'
  rmError.message = '<script>private</script>'
  await assert.rejects(classic.post('/device/test'), e => e.message.includes('VND-007') && !e.message.includes('private'))
})

test('transport failures preserve Axios metadata, redact raw responses and never replay', async () => {
  for (const [code, status, expected] of [['ERR_NETWORK', 0, 'WCS_NETWORK_ERROR'], ['ECONNABORTED', 0, 'WCS_REQUEST_TIMEOUT'],
    ['ERR_BAD_RESPONSE', 503, 'HTTP 503'], ['ERR_BAD_REQUEST', 403, 'WCS_APP_DENIED']]) {
    let count = 0
    classic.default.defaults.adapter = async config => {
      count++
      const data = status === 403 ? { diagnostic: { code: 'WCS_APP_DENIED', reason: '没有权限' }, data: 'private' } : '<html>private</html>'
      throw new AxiosError('private', code, config, null, status ? { status, data } : undefined)
    }
    await assert.rejects(classic.post('/program/start'), e => e instanceof AxiosError && e.code === code &&
      (e.response?.status || 0) === status && e.message.includes(expected) && !e.message.includes('private'))
    assert.equal(count, 1)
  }
})

test('global logout uses the browser session without Bearer, renewal or navigation', async () => {
  restore(token(800))
  assert.equal(auth.isSso, false)
  await assert.rejects(enabled.signOutEverywhere())
  assert.equal(calls.length, 0)
  for (const status of ['LOCAL_ONLY', 'NOTIFIED']) {
    restore(token(-60))
    auth.setSsoSession({ ...grant(token(-60)), user_id: 7, tenant_id: 2, auth_source: 'SSO' })
    assert.equal(auth.isSso, true)
    assert.equal(auth.ssoLogoutWarning, false)
    web = (path, body) => {
      assert.equal(path, '/api/wcs/auth/sso/logout')
      assert.deepEqual(body, {})
      return reply({ status })
    }
    location.assign = () => assert.fail('no browser redirect')
    await classic.signOutEverywhere()
    assert.equal(auth.token, '')
    assert.equal(auth.isSso, false)
    assert.equal(location.hash, '#/login')
    assert.equal(storage.has('cayleywcs_sso_session'), false)
    assert.equal(auth.ssoLogoutWarning, status === 'LOCAL_ONLY')
  }
  assert.deepEqual(calls, ['/api/wcs/auth/sso/logout', '/api/wcs/auth/sso/logout'])
})

test('failed global logout and a changed login cannot discard another identity', async () => {
  restore(token(800))
  auth.setSsoSession({ ...grant(), user_id: 7, tenant_id: 2, auth_source: 'SSO' })
  web = () => reply(null, 503)
  await assert.rejects(enabled.signOutEverywhere(), { status: 503 })
  assert.equal(auth.isSso, true)
  web = () => {
    auth.setSession('other-local-access', 'Another')
    return reply({ status: 'LOCAL_ONLY' })
  }
  await assert.rejects(enabled.signOutEverywhere())
  assert.equal(auth.token, 'other-local-access')
  assert.equal(auth.isSso, false)
  assert.equal(auth.ssoLogoutWarning, false)
})

test('only exact true opts in and failed login never falls back', async () => {
  for (const old of [classic, wrongFlag]) {
    api = config => {
      assert.equal(config.headers.Authorization, undefined)
      return { access_token: 'classic', user_name: 'Alice' }
    }
    await old.signIn('Alice', 'unit-only')
    assert.equal(auth.token, 'classic')
    api = config => {
      assert.equal(config.headers.Authorization, 'Bearer classic')
      return true
    }
    await old.signOut()
  }
  web = () => reply(null, 404)
  await assert.rejects(enabled.signIn('Alice', 'unit-only'), error => error.status === 404)
  assert.deepEqual(calls, ['/login', '/logout', '/login', '/logout', '/api/wcs/auth/v2/login'])
  assert.equal(auth.token, '')
})

test('V2 login stores only access and display information; classic sessions stay classic', async () => {
  web = (path, body) => {
    assert.equal(path, '/api/wcs/auth/v2/login')
    assert.deepEqual(Object.keys(body).sort(), ['password', 'user_name'])
    return reply(grant())
  }
  await enabled.signIn('Alice', 'unit-only')
  assert.equal(auth.localProjectScope, '2:7')
  assert.equal(auth.userName, 'Alice')
  assert.deepEqual([...storage.keys()].sort(), ['cayley.wcs.browser.v2', 'cayleywcs_token', 'cayleywcs_user'])
  assert.ok(!JSON.stringify([...storage]).includes('unit-only'))
  auth.setSession('classic', 'Alice')
  api = config => assert.equal(config.headers.Authorization, 'Bearer classic')
  await enabled.post('/program/list')
  assert.deepEqual(calls, ['/api/wcs/auth/v2/login', '/program/list'])
})

test('restored V2 renews once before concurrent calls even after the flag is switched off', async () => {
  const renewed = token(870)
  restore(token(-60))
  web = (_, body) => {
    assert.deepEqual(body, {})
    return reply(grant(renewed))
  }
  api = config => assert.ok(config.headers.Authorization === 'Bearer ' + renewed)
  await Promise.all([classic.post('/program/list'), classic.post('/program/save')])
  assert.ok(auth.token === renewed)
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh', '/program/list', '/program/save'])
  await classic.post('/monitor/ws-ticket')
  assert.equal(calls.length, 4)
})

test('a browser renewal switches the same session to RSA before submitting a single write', async () => {
  restore(token(-60))
  const renewed = token(900, sid, 7, true)
  web = () => reply(grant(renewed))
  api = config => assert.equal(config.headers.Authorization, 'Bearer ' + renewed)
  await enabled.post('/program/save')
  assert.equal(auth.localProjectScope, '2:7')
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh', '/program/save'])
})

test('only 401 clears current login and no submitted write gets replayed', async () => {
  for (const status of [403, 409, 503, 401]) {
    const current = token(900)
    restore(current)
    api = config => { throw { response: { status }, config } }
    await assert.rejects(enabled.post('/program/save'))
    assert.ok(auth.token === (status === 401 ? '' : current))
  }
  assert.deepEqual(calls, Array(4).fill('/program/save'))
})

test('refresh failures block submission; only a terminal 401 logs out', async () => {
  for (const status of [403, 409, 503, 401]) {
    const current = token(5)
    restore(current)
    web = () => reply(null, status)
    await assert.rejects(enabled.post('/program/save'), error => error.status === status)
    assert.ok(auth.token === (status === 401 ? '' : current))
    if (status !== 401) assert.ok(auth.notice)
  }
  assert.deepEqual(calls, Array(4).fill('/api/wcs/auth/v2/refresh'))
})

test('late refresh cannot overwrite a new login or send the previous action', async () => {
  const pending = Promise.withResolvers()
  const started = Promise.withResolvers()
  web = () => { started.resolve(); return pending.promise }
  restore(token(5))
  const action = enabled.post('/program/save')
  await started.promise
  const bob = token(900, 'b2.' + 'B'.repeat(43), 8)
  auth.setSession(bob, 'Bob')
  pending.resolve(reply(grant()))
  await assert.rejects(action)
  assert.ok(auth.token === bob && auth.userName === 'Bob')
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh'])
})

test('stale responses do not displace newer credentials or expose data across logins', async () => {
  const current = token(900), rotated = token(1000)
  restore(current)
  api = config => {
    storage.set('cayleywcs_token', rotated)
    throw { response: { status: 401 }, config }
  }
  await assert.rejects(enabled.post('/program/save'))
  assert.ok(auth.token === rotated)
  api = () => {
    auth.setSession(token(900, 'b2.' + 'B'.repeat(43), 8), 'Bob')
    return { result: true }
  }
  await assert.rejects(enabled.post('/program/list'))
  assert.equal(auth.userName, 'Bob')
})

test('V2 logout is immediate, skips refresh, and surfaces failure', async () => {
  restore(token(-900))
  web = () => reply(null, 503)
  const signout = classic.signOut()
  assert.equal(auth.token, '')
  assert.equal(location.hash, '#/login')
  await assert.rejects(signout)
  assert.deepEqual(calls, ['/api/wcs/auth/v2/logout'])
})

test('a restored V2 access token is never sent to a different site', async () => {
  restore(token(900))
  await assert.rejects(remote.post('/program/list'))
  assert.ok(auth.isAuthed)
  assert.deepEqual(calls, [])
})

test('reloading the store restores a browser login without a saved refresh token', async () => {
  const access = token(-10)
  restore(access)
  const { auth: restored } = await import('../src/store/auth.ts?reload')
  assert.equal(restored.isAuthed, true)
  assert.equal(restored.localProjectScope, '2:7')
  assert.ok(restored.token === access)
  assert.deepEqual(calls, [])
})

test('a lost refresh response retries the same exchange and never submits the write on failure', async () => {
  restore(token(5))
  const attempts = []
  web = (_, __, request) => { attempts.push(request); throw new TypeError('offline') }
  await assert.rejects(enabled.post('/program/save'), error => error.status === 0)
  assert.equal(attempts.length, 2)
  assert.match(attempts[0], /^[a-f0-9]{32}$/)
  assert.equal(attempts[0], attempts[1])
  assert.ok(auth.isAuthed && auth.notice)
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh', '/api/wcs/auth/v2/refresh'])
})

test('signing out during a refresh cancels the waiting write and does not restore the login', async () => {
  const pending = Promise.withResolvers()
  const started = Promise.withResolvers()
  restore(token(5))
  web = path => {
    if (path.endsWith('/logout')) return reply(true)
    started.resolve()
    return pending.promise
  }
  const action = enabled.post('/program/save')
  await started.promise
  await enabled.signOut()
  pending.resolve(reply(grant()))
  await assert.rejects(action)
  assert.equal(auth.isAuthed, false)
  assert.equal(storage.has('cayleywcs_token'), false)
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh', '/api/wcs/auth/v2/logout'])
})

test('insecure browser login has no legacy fallback', async () => {
  globalThis.isSecureContext = false
  try {
    await assert.rejects(enabled.signIn('Alice', 'unit-only'), error => error.code === 'browser_unsupported')
    assert.equal(auth.isAuthed, false)
    assert.deepEqual(calls, [])
  } finally { globalThis.isSecureContext = true }
})

test('only trusted direct user actions send one activity hint, never polling or classic logins', async () => {
  restore(token(900))
  const headers = []
  api = config => { headers.push(config.headers.get('X-Session-Activity')); return true }
  for (const type of ['click', 'submit', 'change', 'keydown']) {
    await gesture(type, () => enabled.post('/program/list'), { key: 'Enter' })
  }
  await gesture('click', () => enabled.post('/program/save'), { isTrusted: false })
  await gesture('keydown', () => enabled.post('/program/list'), { key: 'Enter', repeat: true })
  await gesture('keydown', () => enabled.post('/program/list'), { key: 'a' })
  await gesture('click', () => enabled.post('/monitor/ws-ticket'))
  gesture('click', () => {})
  await new Promise(resolve => setTimeout(resolve, 0))
  await enabled.post('/program/list')
  auth.setSession('classic', 'Alice')
  await gesture('click', () => classic.post('/program/save'))
  assert.deepEqual(headers, ['user', 'user', 'user', 'user', ...Array(6).fill(undefined)])
})

test('an asynchronous confirmation counts only the confirmed submission, never cancellation or its reload', async () => {
  restore(token(900))
  const entries = []
  api = config => { entries.push([config.url, config.headers.get('X-Session-Activity')]); return true }
  async function publish() {
    if (!await confirmAction('publish?')) return
    await enabled.post('/program/task/publish')
    await enabled.post('/program/task/list')
  }
  const accepted = gesture('click', publish)
  await enabled.post('/program/runs')
  gesture('click', () => finishConfirmation(true))
  await accepted
  const cancelled = gesture('click', publish)
  gesture('click', () => finishConfirmation(false))
  await cancelled
  await enabled.post('/program/list')
  assert.deepEqual(entries, [['/program/runs', undefined], ['/program/task/publish', 'user'],
    ['/program/task/list', undefined], ['/program/list', undefined]])
})

test('file reads and binding validation carry a one-use hint without marking concurrent timers', async () => {
  restore(token(900))
  const entries = []
  api = config => { entries.push([config.url, config.headers.get('X-Session-Activity')]); return true }
  const hint = gesture('change', captureUserActivity)
  await enabled.post('/binding/check')
  await new Promise(resolve => setTimeout(resolve, 0))
  await enabled.post('/telemetry/latest')
  await enabled.post('/binding/grant', {}, undefined, hint)
  await enabled.post('/binding/grant', {}, undefined, hint)
  const old = gesture('click', captureUserActivity)
  auth.setSession(token(900, 'b2.' + 'q'.repeat(43)), 'new')
  assert.equal(old(), false)
  assert.deepEqual(entries, [['/binding/check', undefined], ['/telemetry/latest', undefined],
    ['/binding/grant', 'user'], ['/binding/grant', undefined]])
})

test('preflight renewal never inherits the gesture and the protected write is sent once', async () => {
  restore(token(5))
  web = () => reply(grant())
  const previous = globalThis.fetch
  globalThis.fetch = async (url, options) => {
    assert.equal(options.headers['X-Session-Activity'], undefined)
    return previous(url, options)
  }
  api = config => { assert.equal(config.headers.get('X-Session-Activity'), 'user'); return true }
  await gesture('click', () => enabled.post('/program/save'))
  assert.deepEqual(calls, ['/api/wcs/auth/v2/refresh', '/program/save'])
})

const tabStorage = new Map()
Object.defineProperty(globalThis, 'sessionStorage', { value: {
  getItem: key => tabStorage.get(key) ?? null,
  setItem: (key, value) => tabStorage.set(key, String(value)),
  removeItem: key => tabStorage.delete(key),
} })
globalThis.history = {
  replaceState(_data, _title, href) {
    const url = new URL(href, origin)
    Object.assign(location, { href: url.href, pathname: url.pathname, hash: url.hash })
  },
}

async function callbackAttempt(client, result) {
  tabStorage.clear()
  history.replaceState(null, '', '/#/login')
  const iss = 'https://id.verify.invalid/realms/wcs'
  const state = 'a'.repeat(43)
  const redirect = origin + '/callback'
  const target = new URL(iss + '/protocol/openid-connect/auth')
  target.search = new URLSearchParams({ state, nonce: 'nonce', code_challenge: 'challenge',
    code_challenge_method: 'S256', response_type: 'code', redirect_uri: redirect })
  let requested, tab
  location.assign = value => { requested = value }
  web = (path, body, requestId) => {
    if (path === '/api/wcs/auth/sso/start') {
      assert.deepEqual(body, {})
      tab = requestId
      return reply({ authorization_url: target.href, expires_in: 300 })
    }
    assert.equal(path, '/api/wcs/auth/sso/complete')
    assert.equal(requestId, tab)
    assert.deepEqual(body, { iss, state, code: 'test_code_only' })
    assert.equal(location.href, origin + '/#/login')
    return reply(result)
  }
  await client.startSso()
  assert.equal(requested, target.href)
  history.replaceState(null, '', redirect + '?' + new URLSearchParams({ iss, state, code: 'test_code_only' }))
  const entry = await import('../src/sso-callback.ts?test=' + Math.random())
  assert.equal(entry.callbackPending(), true)
  assert.equal(entry.takeCallback(), true)
  assert.equal(entry.takeCallback(), false)
  assert.equal(location.href, origin + '/#/login')
  assert.equal(tabStorage.size, 0)
}

test('the classic and V2 builds both complete SSO with a browser grant and the existing project scope', async () => {
  for (const client of [classic, enabled]) {
    const active = token(900, sid, 7, true)
    await callbackAttempt(client, { ...grant(active), tenant_id: 2, user_id: 7 })
    assert.equal(await client.completeSso(), true)
    assert.equal(auth.token, active)
    assert.equal(auth.localProjectScope, '2:7')
    assert.ok(!JSON.stringify([...storage]).includes('test_code_only'))
    await assert.rejects(client.completeSso(), error => error.status === 401)
    auth.logout()
    storage.clear()
  }
  assert.deepEqual(calls, Array(2).fill(['/api/wcs/auth/sso/start', '/api/wcs/auth/sso/complete']).flat())
})

test('pending SSO creates no session and an inconsistent user profile cannot select a project', async () => {
  await callbackAttempt(classic, { status: 'PENDING' })
  assert.equal(await classic.completeSso(), false)
  assert.equal(storage.size, 0)
  await callbackAttempt(classic, { ...grant(), user_id: 9, tenant_id: 2 })
  await assert.rejects(classic.completeSso(), /账号信息不一致/)
  assert.equal(auth.token, '')
  assert.equal(auth.localProjectScope, '')
})

test('runtime policy lookup is independent of stored credentials and the password build flag', async () => {
  restore(token(-60))
  web = (path, body) => {
    assert.equal(path, '/api/wcs/auth/options')
    assert.deepEqual(body, {})
    return reply({ mode: 'SSO_ONLY', local: false, sso: true })
  }
  for (const client of [classic, enabled]) assert.equal((await client.loginOptions()).local, false)
  web = () => reply({ mode: 'SSO_ONLY', local: true, sso: true })
  await assert.rejects(enabled.loginOptions())
  assert.deepEqual(calls, Array(3).fill('/api/wcs/auth/options'))
  assert.ok(auth.token)
})

test('a malformed SSO return is scrubbed before the router and never triggers an exchange', async () => {
  tabStorage.clear()
  history.replaceState(null, '', '/sso/return?code=malformed')
  const callback = await import('../src/sso-callback.ts?test=' + Math.random())
  assert.ok(callback.takeCallback())
  assert.equal(location.href, origin + '/sso/return')
  await assert.rejects(classic.completeSso())
  assert.deepEqual(calls, [])
  assert.equal(auth.token, '')
})

test('a late SSO callback response cannot overwrite a newer local login', async () => {
  await callbackAttempt(classic, { ...grant(), tenant_id: 2, user_id: 7 })
  const previous = web
  web = (...args) => {
    auth.setSession('newer-login', 'Bob')
    return previous(...args)
  }
  await assert.rejects(classic.completeSso(), /登录会话已变更/)
  assert.equal(auth.token, 'newer-login')
  assert.equal(auth.userName, 'Bob')
})
