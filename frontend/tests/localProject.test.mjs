import assert from 'node:assert/strict'
import test from 'node:test'
import { directoryAllowsWrite, supportsLocalDirectory, waitForDirectoryAccess, localProjectName } from '../src/program/localProject.ts'

test('directory mode requires both a secure context and the native picker', t => {
  globalThis.window = { isSecureContext: false, showDirectoryPicker() {} }
  t.after(() => { delete globalThis.window })
  assert.equal(supportsLocalDirectory(), false)
  window.isSecureContext = true
  assert.equal(supportsLocalDirectory(), true)
  delete window.showDirectoryPicker
  assert.equal(supportsLocalDirectory(), false)
})

test('reuses a remembered directory only when the browser reports a write grant', async () => {
  assert.equal(await directoryAllowsWrite({ queryPermission: async ({ mode }) => mode === 'readwrite' ? 'granted' : 'denied' }), true)
  assert.equal(await directoryAllowsWrite({ queryPermission: async () => 'prompt' }), false)
  assert.equal(await directoryAllowsWrite({}), false)
})

test('ends a stalled directory picker at its deadline', async () => {
  await assert.rejects(waitForDirectoryAccess(() => new Promise(() => {}), new AbortController(), 5), /等待本机保存目录超时.*WCS_UI_DIRECTORY_TIMEOUT/)
})

test('invalid local project names have a specific UI code', () => {
  assert.throws(() => localProjectName('a/b'), /WCS_UI_PROJECT_FILENAME/)
})

test('cancelling a directory wait ignores a delayed picker result', async () => {
  const controller = new AbortController()
  const permission = Promise.withResolvers()
  const pending = waitForDirectoryAccess(() => permission.promise, controller)
  controller.abort()
  await assert.rejects(pending, { name: 'AbortError' })
  permission.resolve({ name: 'Late folder' })
  await assert.rejects(pending, { name: 'AbortError' })
})
