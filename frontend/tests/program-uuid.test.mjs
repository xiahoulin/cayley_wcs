import assert from 'node:assert/strict'
import test from 'node:test'
import { makeNode } from '../src/program/model.ts'
import { uuidV4 } from '../src/utils/uuid.ts'

const v4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

test('uses the native UUID method when available', t => {
  const native = t.mock.method(crypto, 'randomUUID')
  assert.match(uuidV4(), v4)
  assert.equal(native.mock.callCount(), 1)
})

test('the task tree gets unique UUIDs on HTTP without randomUUID', t => {
  const original = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
  const fill = crypto.getRandomValues.bind(crypto)
  Object.defineProperty(globalThis, 'crypto', { configurable: true, value: { getRandomValues: fill } })
  t.after(() => Object.defineProperty(globalThis, 'crypto', original))

  const nodes = ['TASK', 'PROTOCOL', 'WAIT', 'WAIT'].map(makeNode)
  for (const node of nodes) assert.match(node.id, v4)
  assert.equal(new Set(nodes.map(node => node.id)).size, nodes.length)
  assert.deepEqual(nodes[0].children, [])
})
