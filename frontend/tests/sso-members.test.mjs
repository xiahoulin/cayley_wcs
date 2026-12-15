import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { parse } from 'vue/compiler-sfc'
import { createMembers, memberStatus, trustedSite, userId } from '../src/store/ssoMembers.ts'

const read = file => readFileSync(new URL(file, import.meta.url), 'utf8')
const template = parse(read('../src/components/SsoMembers.vue')).descriptor.template.content
const pending = { id: 41, version: 1, user_id: null, issuer: 'https://issuer.test/realms/wcs',
  subject: 'external-id', username: 'admin', status: 'PENDING' }
const bound = { ...pending, version: 2, user_id: 19, status: 'BOUND' }
const disabled = { ...pending, version: 3, status: 'DISABLED' }
const list = '/auth/sso/members'

async function render(members) {
  const context = {}
  const app = createSSRApp({ template, setup: () => ({
    members, state: members.state, memberStatus, userId, auth: { localProjectScope: '1:7' },
  }) })
  app.directive('modal', {})
  const text = await renderToString(app, context)
  return text + (context.teleports?.body || '')
}

function fixture(row = pending, command = async () => {}, allowed = () => true) {
  const requests = []
  const members = createMembers(async (url, data) => {
    requests.push([url, data])
    if (url === list) return [row]
    return command(url, data)
  }, allowed)
  return { members, state: members.state, requests }
}

test('ordinary HTML has no control flag and the management site requires same-origin TLS', () => {
  assert.doesNotMatch(read('../index.html'), /cayley-sso-management/)
  assert.match(read('../src/layout/MainLayout.vue'), /managementSite && auth.managementAdmin/)
  const head = {querySelector: key => key === 'meta[name="cayley-sso-management"][content="enabled"]'}
  const page = 'https://ops.test/console'
  assert.equal(trustedSite(head, page, '/api/wcs'), true)
  assert.equal(trustedSite({querySelector: () => null}, page, '/api/wcs'), false)
  assert.equal(trustedSite(head, 'http://ops.test', '/api/wcs'), false)
  assert.equal(trustedSite(head, page, 'https://other.test/api/wcs'), false)
  assert.equal(trustedSite(head, page, 'https://user@ops.test/api/wcs'), false)
})

test('only a WCS admin role with a session displays the entry, never the username alone', async () => {
  const values = new Map()
  globalThis.localStorage = {getItem: key => values.get(key), setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key)}
  const { auth } = await import('../src/store/auth.ts')
  function jwt(header, body) {
    return [header, body].map(item => Buffer.from(JSON.stringify(item)).toString('base64url')).join('.') + '.sig'
  }
  const header = { typ: 'JWT', alg: 'HS256' }
  const claim = { sub: 42, user_role: 'admin', tenant_id: 3, sid: 's'.repeat(64),
    token_use: 'access', iss: 'cayley-wcs', aud: 'wcs-admin' }
  for (const change of [{ user_role: 'operator' },{ user_role: 'Admin' },{ iss: 'cayley-wms' }]) {
    auth.setSession(jwt(header, { ...claim, ...change }), 'admin')
    assert.equal(auth.managementAdmin, false)
  }
  auth.setSession(jwt(header, { sub: 42, tenant_id: 3, user_role: 'admin' }), 'admin')
  assert.equal(auth.managementAdmin, false)
  auth.setSession(jwt(header, claim), 'unrelated-name')
  assert.equal(auth.managementAdmin, true)
  auth.setSession(jwt({ ...header, alg: 'RS256', kid: 'wcs-new' },
    { ...claim, sub: '42', user_id: 42, sid: 'b2.' + 's'.repeat(43) }), 'unrelated-name')
  assert.equal(auth.managementAdmin, true)
})

test('approval is click-only, displays the external identity, and requires a manually validated target', async () => {
  const { members, requests, state } = fixture({ ...pending, username: '<script>test</script>' })
  assert.match(await render(members), /data-testid="sso-management"/)
  assert.deepEqual(requests, [])
  await members.open()
  const html = await render(members)
  assert.match(html, /data-testid="sso-member" data-status="PENDING"/)
  assert.match(html, /external-id/)
  assert.match(html, /issuer.test/)
  assert.doesNotMatch(html, /<script>/)
  assert.equal(state.ids[pending.id], undefined)
  for (const invalid of ['', '0', '01', '1.0', ' 41', '1e2', '-2', '+8', '9007199254740992', 'admin']) {
    state.ids[pending.id] = invalid
    members.review(state.rows[0], 'bind')
    assert.equal(state.decision, null)
  }
  assert.deepEqual(requests, [[list, {}]])
  assert.equal(userId('9007199254740991'), Number.MAX_SAFE_INTEGER)
})

for (const [row, action, label] of [[pending,'bind','绑定'], [pending,'disable','拒绝申请'],
  [bound,'disable','停用'], [disabled,'bind','重新授权']]) {
  test(label + ' requires a second click, carries the displayed version, then reads back once', async () => {
    const { members, state, requests } = fixture(row)
    await members.open()
    if (action === 'bind') state.ids[row.id] = '19'
    members.review(state.rows[0], action)
    assert.equal(state.decision.label, label)
    assert.match(await render(members), /data-testid="sso-confirm"/)
    assert.deepEqual(requests, [[list, {}]])
    state.decision = null
    await members.confirm()
    assert.equal(requests.length, 1)
    members.review(state.rows[0], action)
    state.ids[row.id] = '70'
    const command = { id: row.id, version: row.version }
    if (action === 'bind') command.user_id = 19
    await Promise.all([members.confirm(), members.confirm()])
    assert.deepEqual(requests, [[list, {}], ['/auth/sso/' + action, command], [list, {}]])
    assert.deepEqual(state.ids, {})
    assert.equal(state.decision, null)
  })
}

test('conflicts invalidate the decision and drafts before reading the new version, without replay', async () => {
  const calls = []
  const members = createMembers(async url => {
    calls.push(url)
    if (url === list) return calls.length === 1 ? [pending] : [bound]
    throw { response: { status: 409 }, message: 'Bearer private' }
  }, () => true)
  const { state } = members
  await members.open()
  state.ids[41] = '11'
  members.review(state.rows[0], 'bind')
  await members.confirm()
  assert.deepEqual(calls, [list, '/auth/sso/bind', list])
  assert.equal(state.rows[0].status, 'BOUND')
  assert.match(state.error, /重新核对/)
  assert.doesNotMatch(await render(members), /Bearer|private/)
  assert.deepEqual(state.ids, {})
  assert.equal(state.decision, null)
  members.review(state.rows[0], 'bind')
  assert.equal(state.decision, null)
})

test('a different session cannot accept a pending confirmation or inherit late results', async () => {
  let authorized = false
  const { members, requests, state } = fixture(pending, undefined, () => authorized)
  await members.open()
  assert.deepEqual(requests, [])
  authorized = true
  await members.open()
  members.review(state.rows[0], 'disable')
  authorized = false
  await members.confirm()
  assert.equal(state.open, false)
  assert.deepEqual(requests, [[list, {}]])

  const late = Promise.withResolvers()
  const panel = createMembers(() => late.promise, () => true)
  const started = panel.open()
  panel.close()
  late.resolve([pending])
  await started
  assert.deepEqual(panel.state.rows, [])
  assert.equal(panel.state.open, false)
})

test('bad server IDs, duplicate rows and forbidden replies never leave an actionable roster', async () => {
  for (const bad of [[{...pending,id:2 ** 53}], [pending,pending], [{...bound,user_id:null}], [{...pending,status:'NEW'}]]) {
    const panel = createMembers(async () => bad, () => true)
    await panel.open()
    assert.deepEqual(panel.state.rows, [])
    assert.ok(panel.state.error)
  }
  const { members, state, requests } = fixture(bound, async () => { throw {response:{status:403}} })
  await members.open()
  members.review(state.rows[0],'disable')
  await members.confirm()
  assert.equal(requests.length, 2)
  assert.deepEqual(state.rows, [])
  assert.match(state.error,/权限/)
})
