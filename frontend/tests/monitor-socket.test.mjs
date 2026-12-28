import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { monitorConnector } from '../src/api/monitorSocket.ts'

const gateway = '/api/wcs/ws/monitor'
const current = () => true
const issued = async () => ({ ticket: 'c'.repeat(43), expiresAtMillis: Date.now() + 30000 })
let sockets
beforeEach(() => {
  globalThis.location = new URL('https://wcs.example.invalid:9443/?test=value#/dashboard')
  sockets = []
  globalThis.WebSocket = class {
    constructor(url) { sockets.push(new URL(url)) }
  }
})

test('default direct deployments preserve their path and the current device port', async () => {
  await monitorConnector()(issued, current)
  await monitorConnector('/api/wcs')(issued, current)
  location.protocol = 'http:'
  await monitorConnector('/api', '/ws/monitor')(issued, current)
  assert.deepEqual(sockets.map(url => url.origin + url.pathname), [
    'wss://wcs.example.invalid:9443/ws/monitor',
    'wss://wcs.example.invalid:9443/ws/monitor',
    'ws://wcs.example.invalid:9443/ws/monitor',
  ])
})

test('explicit gateway mode stays on the current HTTPS site with a single ticket parameter', async () => {
  for (const base of ['/api/wcs', location.origin + '/api/wcs/']) {
    await monitorConnector(base, gateway)(issued, current)
    const url = sockets.at(-1)
    assert.equal(url.origin, 'wss://wcs.example.invalid:9443')
    assert.equal(url.pathname, gateway)
    assert.deepEqual([...url.searchParams.keys()], ['ticket'])
    assert.equal(url.hash, '')
  }
})

test('wrong destinations cannot obtain a connector or trigger a fallback', () => {
  for (const path of ['//other.invalid/ws/monitor', 'wss://other.invalid/ws/monitor',
    '/api/wcs/../ws/monitor', '/api/wcs/ws/monitor?extra=1', '/ws/monitor#extra', '/ws/other']) {
    assert.equal(monitorConnector('/api/wcs', path), null)
  }
  for (const base of ['https://other.invalid/api/wcs', '//other.invalid/api/wcs',
    'https://user@wcs.example.invalid:9443/api/wcs', '/api/wcs?x=1', '/api/wcs#fragment', '/api']) {
    assert.equal(monitorConnector(base, gateway), null)
  }
  assert.equal(monitorConnector('https://other.invalid/api'), null)
  location.protocol = 'http:'
  assert.equal(monitorConnector('/api/wcs', gateway), null)
  assert.equal(sockets.length, 0)
})

test('late tickets and malformed tickets never open a socket', async () => {
  const open = monitorConnector('/api/wcs', gateway)
  await open(issued, () => false)
  for (const ticket of ['header.payload.signature', 's'.repeat(42), 's'.repeat(42) + '&', undefined]) {
    await assert.rejects(open(async () => ({ ticket }), current), /WCS_MONITOR_TICKET/)
  }
  assert.equal(sockets.length, 0)
})

test('an upgrade failure never reuses the ticket on the direct path', async () => {
  let count = 0
  globalThis.WebSocket = class {
    constructor(url) { sockets.push(new URL(url).pathname); throw new Error('upgrade failed') }
  }
  await assert.rejects(monitorConnector('/api/wcs', gateway)(() => { count++; return issued() }, current), /WCS_MONITOR_CONNECT/)
  assert.deepEqual(sockets, [gateway])
  assert.equal(count, 1)
})
