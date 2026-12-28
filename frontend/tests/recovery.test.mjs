import test from 'node:test'
import assert from 'node:assert/strict'
import { recoveryNotice, runNotice } from '../src/program/recovery.ts'

const op = {
  phase: 'WAITING_RECOVERY', nodeId: 'nav', timeoutMs: 60000,
  reason: 'RM_NAV_PREVIOUS_ARRIVAL', rmRecovery: { action: 'navigate', inputs: { station: 'LM7' } },
}
const wait = { state: 'waiting_recovery', current_node: 'nav', message: 'waiting_recovery', protocol_operation: op }
const timeout = { ...wait, state: 'failed', error_source: 'rm', error_code: 'PROTOCOL_EXCEPTION_TIMEOUT' }

test('LM7 feedback explains the actual blocker, RM source and device evidence', () => {
  const reason = 'RM_STATION_WARNING'
  const rmError = { code: reason, source: 'rm', reason: '到站核对时车辆存在警告', suggestion: '请核对实时告警',
    sent: false, original_source: 'seer', original_code: 54231, original_message: 'robot is blocked' }
  const protocol_operation = { ...op, reason, rmError }
  const pending = runNotice({ ...wait, protocol_operation })
  assert.match(pending.text, /LM7.*尚未下发.*车辆存在警告.*请核对实时告警.*60 秒/)
  assert.match(pending.codes, /rm.*RM_STATION_WARNING/)
  assert.match(pending.original, /seer.*54231.*robot is blocked/)
  const expired = runNotice({ ...timeout, protocol_operation })
  assert.match(expired.text, /LM7.*车辆存在警告.*等待超时.*禁止重发/)
  assert.match(expired.codes, /RM_STATION_WARNING.*PROTOCOL_EXCEPTION_TIMEOUT/)

  const sent = runNotice({ ...timeout, protocol_operation: { ...protocol_operation,
    reason: 'RM_LIFT_MOVING', rmError: { ...rmError, sent: true } } })
  assert.match(sent.text, /指令已下发.*禁止重发/)
  assert.doesNotMatch(sent.text, /未下发/)
})

test('terminal errors show device codes verbatim without assuming a cause or leaking previous steps', () => {
  const rmError = { source: 'rm', code: 'RM_NATIVE_FAILURE', reason: '设备拒绝了导航',
    suggestion: '请核对设备日志', original_source: 'device', original_code: 'VND-003.2', original_message: 'vendor refusal' }
  const failed = { ...timeout, error_code: 'RM_NATIVE_FAILURE', protocol_operation: { ...op, phase: 'FAILED', rmError } }
  const report = runNotice(failed)
  assert.match(report.text, /LM7.*设备拒绝.*核对设备日志/)
  assert.equal(report.codes, 'rm · RM_NATIVE_FAILURE')
  assert.match(report.original, /device.*VND-003.2.*vendor refusal/)
  assert.doesNotMatch(report.text, /等待超时|顶升|回零/)
  assert.doesNotMatch(JSON.stringify(runNotice({ ...failed, current_node: 'lift' })), /LM7|VND-|vendor refusal/)
  assert.doesNotMatch(JSON.stringify(runNotice({ ...failed, state: 'completed', message: '已完成' })), /RM_|VND-/)
})

test('legacy and unknown codes, redacted evidence and task failures retain useful summaries', () => {
  for (const reason of ['RM_STATION_PATH_PENDING', 'RM_STATION_POSITION_UNCONFIRMED','RM_NAV_NO_EXECUTION_EVIDENCE','RM_STATION_SAMPLE_STALE']) {
    const rendered = runNotice({ ...timeout, protocol_operation: { ...op, reason } })
    assert.match(rendered.text, /LM7.*请核对.*禁止重发/)
    assert.ok(rendered.codes.includes(reason))
  }
  const rmError = { code: 'NATIVE_UNKNOWN', message: 'Bearer private', reason: '<img onerror="private">', original_code: -17,
    original_message: 'client_secret=private', suggestion: 'permit: private', permit: 'private' }
  const hidden = runNotice({ ...wait, protocol_operation: { ...op, reason: 'NATIVE_UNKNOWN', rmError } })
  assert.doesNotMatch(JSON.stringify(hidden), /private|<img/)
  assert.match(hidden.original, /-17/)
  const local = runNotice({ state: 'failed', error_source: 'engine', error_code: 'STEP_ACCESS_REVOKED', message: '任务调用应用不可用' })
  assert.match(local.text, /任务调用应用不可用.*权限/)
  assert.match(local.codes, /engine.*STEP_ACCESS_REVOKED/)
})

test('a terminal fault can carry native evidence even without a live protocol operation', () => {
  const fault = { code: 'DEVICE_FAULT', rawCode: 'VENDOR-88', source: 'application', message: 'native hardware response',
    diagnostic: { code: 'DEVICE_FAULT', reason: '设备返回故障码', suggestion: '请核对实时告警' }, step: {nodeId:'nav'} }
  const report = runNotice({ state: 'failed', current_node: 'nav', fault })
  assert.match(report.text, /设备返回故障码.*核对实时告警/)
  assert.match(report.codes, /application.*DEVICE_FAULT/)
  assert.match(report.original, /application.*VENDOR-88.*native hardware response/)
  assert.doesNotMatch(JSON.stringify(runNotice({ state: 'failed', current_node: 'lift', fault })), /VENDOR-88/)
})

test('AP2 after lifting explains the RM home requirement in both waiting and timeout notices', () => {
  const protocol_operation = { ...op, reason: 'RM_LIFT_NOT_HOME', rmRecovery: { action: 'navigate', inputs: { station: 'AP2' } } }
  const pending = recoveryNotice({ ...wait, protocol_operation })
  const failure = recoveryNotice({ ...timeout, protocol_operation })
  for (const notice of [pending, failure]) {
    assert.equal(notice.code, protocol_operation.reason)
    assert.match(notice.text, /AP2.*顶升机构未回零.*导航前回零.*任务顺序.*RM 应用授权.*60 秒/)
    assert.doesNotMatch(notice.text, /取消授权|关闭|绕过|LM7/)
  }
  assert.match(pending.text, /指令尚未下发/)
  assert.match(failure.text, /等待超时.*最近一次检查时指令尚未下发.*禁止重发/)
})

test('first-send checks distinguish motion, feedback and unclassified legacy reasons', () => {
  const cases = {
    RM_LIFT_HEIGHT_INVALID: /顶升高度反馈无效/,
    RM_LIFT_SPEED_INVALID: /顶升速度反馈无效/,
    RM_LIFT_MOVING: /顶升机构尚未停稳/,
    RM_CHASSIS_MOVING: /底盘尚未停稳/,
    RM_CHASSIS_FEEDBACK_INVALID: /无法确认底盘停稳/,
    RM_LOCALIZATION_INVALID: /定位置信度无效/,
    RM_NAVIGATION_ACTIVE: /已有导航任务.*暂停/,
    RM_NAVIGATION_FEEDBACK_INVALID: /导航状态反馈无效/,
    RM_NAVIGATION_CHANGING: /连续两次导航反馈不一致/,
    RM_ADMISSION_NOT_READY: /首次下发条件.*导航状态.*底盘.*顶升反馈.*是否要求回零/,
  }
  for (const [reason, expected] of Object.entries(cases)) {
    for (const run of [wait, timeout]) {
      const notice = recoveryNotice({ ...run, protocol_operation: { ...op, reason } })
      assert.equal(notice.code, reason)
      assert.match(notice.text, expected)
      assert.match(notice.text, /尚未下发/)
      assert.doesNotMatch(notice.text, /未回零/)
    }
  }
  for (const reason of ['RM_RESPONSE_UNAVAILABLE', 'RM_NAV_PREVIOUS_ARRIVAL', 'UNKNOWN_REASON']) {
    const notice = recoveryNotice({ ...timeout, protocol_operation: { ...op, reason } })
    assert.doesNotMatch(notice.text, /未下发/)
    assert.match(notice.text, /禁止重发/)
  }
})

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
  assert.match(show('RM_NAV_ADMISSION_DEADLINE'), /状态采样.*许可检查/)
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
