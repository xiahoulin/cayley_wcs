import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { parse } from 'vue/compiler-sfc'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createLoginFlow } from '../src/store/login.ts'

const source = readFileSync(new URL('../src/views/LoginView.vue', import.meta.url), 'utf8')
const template = parse(source).descriptor.template.content

function render(flow, logoutWarning = false) {
  const app = createSSRApp({
    template,
    components: { DesignIcon: { render: () => null } },
    setup: () => ({ flow, logoutWarning, state: flow.state, loading: flow.state.phase !== 'idle', userName: '', password: '' }),
  })
  return renderToString(app)
}

function fixture(mode, overrides = {}) {
  const calls = []
  const flow = createLoginFlow({
    loginOptions: async () => {
      calls.push('options')
      return { mode, local: mode !== 'SSO_ONLY', sso: mode !== 'LOCAL' }
    },
    login: async () => { calls.push('local') },
    startSso: async () => { calls.push('start') },
    completeSso: async () => { calls.push('complete'); return true },
    ...overrides,
  }, () => calls.push('dashboard'))
  return { flow, calls }
}

test('an unconfirmed SSO logout explicitly warns on the login page', async () => {
  const { flow } = fixture('HYBRID')
  await flow.initialize(false)
  assert.doesNotMatch(await render(flow), /sso-logout-warning/)
  const html = await render(flow, true)
  assert.match(html, /data-testid="sso-logout-warning"/)
  assert.match(html, /已退出 WCS。未收到 Keycloak 的退出确认，其他系统可能仍然在线/)
})

test('the rendered WCS login form exposes only the configured methods', async () => {
  for (const mode of ['LOCAL', 'HYBRID', 'SSO_ONLY']) {
    const { flow, calls } = fixture(mode)
    await flow.initialize(false)
    assert.deepEqual(calls, ['options'])
    const html = await render(flow)
    assert.equal(html.includes('aria-label="密码"'), mode !== 'SSO_ONLY')
    assert.equal(html.includes('aria-label="用户名"'), mode !== 'SSO_ONLY')
    assert.equal(html.includes('统一登录'), mode !== 'LOCAL')
    await flow.password('user', 'unit-only')
    await flow.start()
    assert.equal(calls.includes('local'), mode !== 'SSO_ONLY')
    assert.equal(calls.includes('start'), mode !== 'LOCAL')
  }
})

test('options failures, including conflicting flags, do not display a fallback login', async () => {
  let attempt = 0
  const { flow, calls } = fixture('LOCAL', {
    loginOptions: async () => {
      if (++attempt === 1) throw new Error('sensitive network diagnostic')
      return { mode: 'SSO_ONLY', local: attempt === 2, sso: true }
    },
  })
  await flow.initialize(false)
  for (let index = 0; index < 2; index++) {
    const html = await render(flow)
    assert.match(html, /重新获取登录方式/)
    assert.doesNotMatch(html, /密码|sensitive network diagnostic|统一登录/)
    await flow.password('x', 'y')
    await flow.start()
    assert.deepEqual(calls, [])
    await flow.loadOptions()
  }
  assert.match(await render(flow), /统一登录/)
})

test('callback completion is single use, takes precedence and never triggers password login', async () => {
  const { flow, calls } = fixture('HYBRID')
  await Promise.all([flow.initialize(true), flow.initialize(true), flow.password('old', 'old')])
  assert.deepEqual(calls, ['complete', 'dashboard'])
  assert.equal(flow.state.pending, false)
})

test('a pending account can start a fresh attempt and is never granted a dashboard', async () => {
  const { flow, calls } = fixture('SSO_ONLY', { completeSso: async () => { calls.push('complete'); return false } })
  await flow.initialize(true)
  assert.deepEqual(calls, ['complete', 'options'])
  const html = await render(flow)
  assert.match(html, /请等待 WCS 管理员授权/)
  assert.doesNotMatch(html, /密码/)
  await flow.start()
  assert.deepEqual(calls, ['complete', 'options', 'start'])
})

test('a failed callback and a failed redirect redact diagnostics and never run the other protocol', async () => {
  const failed = async () => { throw new Error('provider code should remain private') }
  const { flow, calls } = fixture('HYBRID', { completeSso: failed, startSso: failed })
  await flow.initialize(true)
  assert.deepEqual(calls, ['options'])
  await flow.start()
  assert.deepEqual(calls, ['options'])
  const html = await render(flow)
  assert.match(html, /统一登录未完成/)
  assert.doesNotMatch(html, /provider code/)
})

test('double clicks cannot start two identity exchanges', async () => {
  const { flow, calls } = fixture('HYBRID')
  await flow.initialize(false)
  await Promise.all([flow.start(), flow.start(), flow.password('other', 'other')])
  assert.deepEqual(calls, ['options', 'start'])
})
