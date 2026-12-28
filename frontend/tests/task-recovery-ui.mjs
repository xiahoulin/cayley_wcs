// Run after npm run build. Replay only browser fixtures, never a live program.
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const { chromium } = createRequire(import.meta.url)(process.env.CAYLEY_PLAYWRIGHT_MODULE || 'playwright')
const browser = await chromium.launch({ channel: process.env.CAYLEY_BROWSER_CHANNEL })
try {
  const page = await browser.newPage({ serviceWorkers: 'block' })
  page.setDefaultTimeout(6000)
  const origin = 'http://wcs.test'
  const errors = []
  const children = [
    { id: 'nav', label: '去LM7', type: 'PROTOCOL', operation: 'execute', inputs: { station: 'LM7' } },
    { id: 'lift', label: '顶升', type: 'PROTOCOL', operation: 'execute' },
  ]
  const program = { id: 'demo', name: '新程序', definition: { nodes: [{ id: 'root', type: 'TASK', label: '循环测试', children }] } }
  const op = { nodeId: 'nav', phase: 'WAITING_RECOVERY', reason: 'RM_NAV_PREVIOUS_ARRIVAL',
    timeoutMs: 60000, rmRecovery: { action: 'navigate', inputs: { station: 'LM7' } } }
  const wait = { id: 'run', program_id: program.id, state: 'waiting_recovery', message: 'waiting_recovery',
    current_node: 'nav', current_stack: ['nav'], protocol_operation: op }
  let current = wait
  page.on('pageerror', error => errors.push(error.message))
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
    if (path === '/api/program/list') data = [program]
    if (['/api/program/current', '/api/program/detail'].includes(path)) data = current
    if (['/api/program/start', '/api/program/control'].includes(path)) errors.push(path)
    return route.fulfill({ json: { isSuccess: true, code: 0, data } })
  })

  const open = () => page.goto(origin + '/#/task?programId=demo')
  const status = page.locator('.run-message')
  await open()
  await page.locator('.tree-row.current .step-badge').filter({ hasText: '等待异常恢复' }).waitFor()
  assert.match(await status.innerText(), /LM7.*本次导航.*60 秒.*RM_NAV_PREVIOUS_ARRIVAL/)
  assert.doesNotMatch(await page.locator('body').innerText(), /waiting_recovery/)
  assert.ok(await page.getByRole('button', { name: '运行程序', exact: true }).isDisabled())
  current = { ...wait, state: 'running', current_node: 'lift', current_stack: ['lift'], message: '等待 RM 确认顶升到位' }
  await page.locator('.tree-row.current').filter({ hasText: '顶升' }).waitFor()
  assert.doesNotMatch(await status.innerText(), /LM7|RM_NAV_PREVIOUS_ARRIVAL/)

  current = { ...wait, protocol_operation: { ...op, reason: 'RM_INVALID_FEEDBACK' } }
  await page.reload()
  await status.filter({ hasText: '有效反馈' }).waitFor()
  current = { ...current, state: 'failed', error_code: 'PROTOCOL_EXCEPTION_TIMEOUT', error_source: 'rm',
    message: 'RM链路或原操作的连续异常已超时，禁止重发' }
  await page.getByRole('alert').filter({ hasText: '禁止重发' }).waitFor()
  assert.match(await status.innerText(), /有效反馈.*等待超时.*禁止重发.*RM_INVALID_FEEDBACK.*PROTOCOL_EXCEPTION_TIMEOUT/)
  assert.doesNotMatch(await page.locator('body').innerText(), /waiting_recovery|RM链路或原操作/)
  assert.deepEqual(errors, [])
  console.log('PASS task recovery status, next step, legacy timeout, no start or control requests')
} finally { await browser.close() }
