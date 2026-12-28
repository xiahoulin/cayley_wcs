// Run after npm run build. All traffic stays in the browser fixture.
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const { chromium } = createRequire(import.meta.url)(process.env.CAYLEY_PLAYWRIGHT_MODULE || 'playwright')
const browser = await chromium.launch({ channel: process.env.CAYLEY_BROWSER_CHANNEL })
try {
  const page = await browser.newPage({ serviceWorkers: 'block' })
  page.setDefaultTimeout(6000)
  const errors = [], saves = [], starts = []
  const origin = 'http://wcs.test'
  const v4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
  let failExport = true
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
    if (path === '/api/program/list') data = saves.slice(-1)
    if (path === '/api/program/save') {
      data = { ...route.request().postDataJSON(), id: 'fixture' }
      saves.push(data)
    }
    if (path === '/api/program/export') {
      if (failExport) {
        failExport = false
        return route.fulfill({ json: { isSuccess: false, code: 409, errorMessage: 'fixture' } })
      }
      data = { name: 'example.zip', content: Buffer.from('fixture').toString('base64') }
    }
    if (path === '/api/program/start') {
      starts.push(route.request().postDataJSON())
      data = { id: 'run' }
    }
    if (path === '/api/program/detail') data = { id: 'run', program_id: 'fixture', state: 'completed' }
    return route.fulfill({ json: { isSuccess: true, code: 0, data } })
  })
  const button = name => page.getByRole('button', { name, exact: true })
  await page.goto(origin + '/#/task')
  assert.equal(await page.evaluate(() => isSecureContext), false)
  await page.getByText('程序步骤', { exact: true }).waitFor()
  assert.equal(await button('选择保存目录').count(), 0)
  await page.getByLabel('节点类型', { exact: true }).selectOption('WAIT')
  await button('添加节点').click()
  await button('添加节点').click()
  await button('保存并下载 ZIP *').click()
  await page.getByText(/ZIP 下载失败/).waitFor()
  const [download] = await Promise.all([page.waitForEvent('download'), button('导出').click()])
  assert.equal(download.suggestedFilename(), 'example.zip')
  assert.equal(await page.getByText(/ZIP 下载失败/).count(), 0)
  assert.equal(saves.length, 1)
  const root = saves[0].definition.nodes[0]
  const ids = [root.id, ...root.children.map(node => node.id)]
  assert.equal(new Set(ids).size, 3)
  for (const id of ids) assert.match(id, v4)
  await button('运行程序').click()
  await page.waitForFunction(() => document.body.innerText.includes('程序已完成'))
  assert.equal(starts.length, 1)
  assert.match(starts[0].requestId, v4)
  assert.deepEqual(errors, [])
  console.log('PASS HTTP task editor, unique steps, save, ZIP retry and simulated run')
} finally { await browser.close() }
