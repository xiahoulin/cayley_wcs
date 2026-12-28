// Run after npm run build. Browser requests never leave this fixture.
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const { chromium } = createRequire(import.meta.url)(process.env.CAYLEY_PLAYWRIGHT_MODULE || 'playwright')
const browser = await chromium.launch({ channel: process.env.CAYLEY_BROWSER_CHANNEL })
try {
  const page = await browser.newPage({ serviceWorkers: 'block' })
  page.setDefaultTimeout(6000)
  const origin = 'http://wcs.test'
  const saves = [], errors = []
  let callers = []
  page.on('pageerror', e => errors.push(e.message))
  await page.addInitScript(() => localStorage.setItem('cayleywcs_token', 'fixture'))
  await page.route('**/*', async route => {
    const url = new URL(route.request().url())
    if (url.origin !== origin) return route.abort()
    const path = url.pathname
    if (path === '/' || path.startsWith('/assets/')) {
      const file = new URL('../dist' + (path === '/' ? '/index.html' : path), import.meta.url)
      return route.fulfill({ path: fileURLToPath(file) })
    }
    let data = []
    if (path === '/api/program/task/applications') {
      if (!callers) return route.fulfill({ json: { isSuccess: false, code: 403, errorMessage: '仅管理员可维护任务协议与发布' } })
      data = callers
    }
    if (path === '/api/program/task/contract/list' && route.request().postDataJSON().appId === 7) {
      data = [{ code: 'DEMO', name: '测试协议', points: [] }]
    }
    if (path === '/api/program/list') data = saves.slice(-1)
    if (path === '/api/program/current') data = {}
    if (path === '/api/program/save') {
      data = { ...route.request().postDataJSON(), id: 'fixture' }
      saves.push(data)
    }
    if (path === '/api/program/task/publish') errors.push('保存时不应自动发布任务')
    return route.fulfill({ json: { isSuccess: true, code: 0, data } })
  })

  const button = name => page.getByRole('button', { name, exact: true })
  const editor = page.getByRole('region', { name: '节点编辑区域' })
  const mode = editor.getByLabel('调用方式', { exact: true })
  const caller = editor.getByLabel('调用应用', { exact: true })
  const protocol = editor.getByLabel('任务协议', { exact: true })
  const code = editor.getByLabel('对外任务编码')
  const save = async () => {
    await button('保存 *').click()
    await page.getByText('工程已保存到 WCS。', { exact: true }).waitFor()
    return saves.at(-1).definition.nodes[0]
  }
  await page.goto(origin + '/#/task')
  assert.equal(await mode.inputValue(), 'internal')
  await mode.selectOption('external')
  await editor.getByText(/暂无可用的上位应用/).waitFor()
  await editor.getByRole('link', { name: /应用管理/ }).waitFor()
  await editor.getByLabel('节点类型', { exact: true }).selectOption('WAIT')
  await button('添加节点').click()
  await button('保存 *').click()
  const missingCaller = page.getByRole('alert').filter({ hasText: '选择调用应用' })
  await missingCaller.waitFor()
  assert.equal(saves.length, 0)
  await page.getByRole('treeitem').first().locator('button.node').click()
  assert.equal(await mode.inputValue(), 'external')

  callers = null
  await button('刷新应用').click()
  await editor.getByText(/上位应用加载失败/).waitFor()
  assert.match(await editor.innerText(), /仅管理员可维护任务协议与发布/)
  assert.doesNotMatch(await editor.innerText(), /暂无可用的上位应用/)
  callers = [{ id: 7, app_name: '仓储管理', app_code: 'WMS' }, { id: 8, app_name: '测试应用', app_code: 'OTHER' }]
  await button('刷新应用').click()
  await caller.selectOption('7')
  await missingCaller.waitFor({ state: 'hidden' })
  await code.fill('TRANSFER')
  await protocol.selectOption('task/DEMO')
  const external = await save()
  assert.equal(external.ownerAppId, 7)
  assert.equal(external.protocolAppId, 7)
  assert.equal(external.taskCode, 'TRANSFER')
  assert.equal(external.protocolCode, 'DEMO')

  await page.reload()
  await code.waitFor()
  assert.equal(await mode.inputValue(), 'external')
  await caller.locator('option[value="7"]').waitFor({ state: 'attached' })
  assert.equal(await caller.inputValue(), '7')
  assert.equal(await code.inputValue(), 'TRANSFER')
  await mode.selectOption('internal')
  assert.equal(await caller.count(), 0)
  const internal = await save()
  assert.equal(internal.ownerAppId, undefined)
  assert.equal(internal.protocolAppId, 7)
  assert.equal(internal.protocolCode, 'DEMO')
  await mode.selectOption('external')
  assert.equal(await caller.inputValue(), '')
  await mode.selectOption('internal')
  await editor.getByLabel(/协议所属应用/).selectOption('8')
  const changed = await save()
  assert.equal(changed.ownerAppId, undefined)
  assert.equal(changed.protocolAppId, 8)
  assert.equal(changed.protocolCode, undefined)
  assert.equal(saves.length, 3)
  assert.deepEqual(errors, [])
  console.log('PASS task calling mode, unavailable callers, refresh, save, reload and internal protocol owner')
} finally { await browser.close() }
