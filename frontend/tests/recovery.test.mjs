import test from 'node:test'
import assert from 'node:assert/strict'
import { recoveryNotice } from '../src/program/recovery.ts'

const op = {
  phase: 'WAITING_RECOVERY', nodeId: 'nav', timeoutMs: 60000,
  reason: 'RM_NAV_PREVIOUS_ARRIVAL', rmRecovery: { action: 'navigate', inputs: { station: 'LM7' } },
}
const wait = { state: 'waiting_recovery', current_node: 'nav', message: 'waiting_recovery', protocol_operation: op }
const timeout = { ...wait, state: 'failed', error_source: 'rm', error_code: 'PROTOCOL_EXCEPTION_TIMEOUT' }

test('same-station waiting and timeout explain the missing proof of arrival', () => {
  const pending = recoveryNotice(wait)
  assert.match(pending.text, /LM7.*发令前.*本次导航.*60 秒/)
  assert.equal(pending.code, op.reason)
  const failure = recoveryNotice(timeout)
  assert.match(failure.text, /LM7.*本次导航.*等待超时.*禁止重发/)
  assert.equal(failure.code, op.reason)
})

test('legacy feedback, late responses and unavailable RM have distinct messages', () => {
  const show = reason => recoveryNotice({ ...timeout, protocol_operation: { ...op, reason } }).text
  assert.match(show('RM_INVALID_FEEDBACK'), /有效反馈/)
  assert.doesNotMatch(show('RM_INVALID_FEEDBACK'), /发令前|未收到 RM/)
  assert.match(show('RM_RESPONSE_UNAVAILABLE'), /未收到 RM/)
  assert.match(recoveryNotice({ ...timeout, message: '截止后才收到原操作反馈' }).text, /截止后才收到/)
  assert.equal(recoveryNotice({ ...wait, protocol_operation: null }).text, '等待异常恢复')
})

test('never show an old navigation reason on another step, a success or a different error', () => {
  assert.equal(recoveryNotice({ ...wait, current_node: 'lift' }).text, '等待异常恢复')
  assert.equal(recoveryNotice({ ...timeout, current_node: 'lift' }), undefined)
  assert.equal(recoveryNotice({ ...timeout, error_source: 'engine' }), undefined)
  assert.equal(recoveryNotice({ ...timeout, error_code: 'RM_REJECTED' }), undefined)
  for (const state of ['running', 'completed', 'cancelled', 'paused']) {
    assert.equal(recoveryNotice({ ...wait, state }), undefined)
  }
})

test('only display the selected target, configured limit and a well-formed reason code', () => {
  const lift = { ...op, timeoutMs: 1250, reason: 'NATIVE_21', rmRecovery: { ...op.rmRecovery, action: 'lift' } }
  const text = recoveryNotice({ ...wait, protocol_operation: lift }).text
  assert.match(text, /NATIVE_21.*1.25 秒/)
  assert.doesNotMatch(text, /LM7/)
  const malformed = { ...lift, reason: 'raw body', timeoutMs: -1 }
  assert.doesNotMatch(recoveryNotice({ ...wait, protocol_operation: malformed }).text, /raw body|秒/)
})
