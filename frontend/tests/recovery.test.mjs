import test from 'node:test'
import assert from 'node:assert/strict'
import { navigationLabel, recoveryNotice, runNotice } from '../src/program/recovery.ts'

const op = {
  phase: 'WAITING_RECOVERY', nodeId: 'nav', timeoutMs: 60000,
  reason: 'RM_NAV_PREVIOUS_ARRIVAL', rmRecovery: { action: 'navigate', inputs: { station: 'LM7' } },
}
const wait = { state: 'waiting_recovery', current_node: 'nav', message: 'waiting_recovery', protocol_operation: op }
const timeout = { ...wait, state: 'failed', error_source: 'rm', error_code: 'PROTOCOL_EXCEPTION_TIMEOUT' }

test('only RM can confirm a retry, and attempts do not imply delivery', () => {
  for (const [reason, label, summary] of [
    ['RM_NAV_RECONNECTING', '正在核对导航', /核对最后一次有效指令/],
    ['RM_NAV_RETRY_PENDING', '等待自动重发', /确认上次导航未写出.*核对下发条件后自动重发/],
    ['RM_NAV_EXECUTION_UNKNOWN', '导航结果待确认', /不能确认车辆是否执行.*原请求号/],
    ['RM_NAV_RETRY_EXHAUSTED', '已达尝试上限', /次数已达上限.*检查设备连接/],
  ]) {
    const protocol_operation = { ...op, attempt: 2, reason, rmError: { code: reason, sent: reason !== 'RM_NAV_RETRY_PENDING',
      original_source: 'seer', original_code: 123, original_message: '原始错误' } }
    const current = { ...wait, protocol_operation }
    assert.equal(navigationLabel(current), label)
    const report = runNotice(current)
    assert.match(report.text, /LM7.*第 2 次尝试/)
    assert.match(report.text, summary)
    assert.doesNotMatch(report.text, /已下发|禁止重发|已接收/)
    if (reason !== 'RM_NAV_RETRY_PENDING') assert.doesNotMatch(report.text, /自动重发/)
    assert.ok(report.codes.includes(reason))
    assert.match(report.original, /seer.*123.*原始错误/)
    const failed = { ...timeout, protocol_operation }
    assert.equal(navigationLabel(failed), undefined)
    const expired = runNotice(failed)
    assert.match(expired.text, /超时前.*等待超时.*已结束.*原请求号/)
    assert.doesNotMatch(expired.text, /将.*重发|禁止重发|指令已下发/)
    assert.ok(expired.codes.includes(reason) && expired.codes.includes(timeout.error_code))
    assert.match(expired.original, /seer.*123.*原始错误/)
    assert.equal(navigationLabel({ ...current, current_node: 'lift' }), undefined)
  }
})

test('active navigation clears stale warnings and never labels a lift or another step as a navigation retry', () => {
  const protocol_operation = { ...op, attempt: 2, reason: 'RM_NAV_RETRY_PENDING', phase: 'IN_PROGRESS' }
  const current = { ...wait, state: 'waiting_navigation', protocol_operation }
  const progress = runNotice(current)
  assert.equal(navigationLabel(current), undefined)
  assert.match(progress.text, /LM7.*第 2 次尝试.*导航执行中.*确认到站后继续下一步/)
  assert.doesNotMatch(JSON.stringify(progress), /重发|RM_NAV_RETRY_PENDING/)
  for (const attempt of [0, -2, 1.5, 'raw', Infinity, Number.MAX_SAFE_INTEGER + 1]) {
    assert.doesNotMatch(runNotice({ ...current, protocol_operation: { ...protocol_operation, attempt } }).text, /次尝试|raw/)
  }
  const lift = { ...op, attempt: 1, reason: 'RM_INVALID_FEEDBACK', rmError: { sent: true }, rmRecovery: { action: 'lift' } }
  for (const run of [wait, timeout]) {
    const text = runNotice({ ...run, protocol_operation: lift }).text
    assert.match(text, /已尝试发送.*结果未确认前禁止重发/)
    assert.doesNotMatch(text, /次尝试|LM7|自动重发|已下发/)
  }
})

test('a failed retry is terminal even if the last poll was still pending', () => {
  const protocol_operation = { ...op, phase: 'FAILED', attempt: 2, reason: 'RM_NAV_RETRY_PENDING' }
  const failed = { ...timeout, protocol_operation }
  for (const [code, detail] of [['RM_NAV_RETRY_EXHAUSTED', /次数已达上限/], ['RM_NAV_ATTEMPT_MISMATCH', /序号不符/]]) {
    const notice = runNotice({ ...failed, error_code: code, fault: { rmError: { code, source: 'rm' } } })
    assert.match(notice.text, detail)
    assert.match(notice.text, /第 2 次尝试.*请.*核对/)
    assert.equal(notice.codes, 'rm · ' + code)
    assert.doesNotMatch(notice.text, /将.*重发|正在核对|禁止重发/)
  }
  const rmError = { code: timeout.error_code, source: 'rm', original_code: 'RM_NAV_RETRY_PENDING',
    reason: '已确认写入未发生', suggestion: 'RM 将重新获取许可后重发' }
  const notice = runNotice({ ...failed, fault: { rmError } })
  assert.match(notice.text, /超时前状态.*本步骤已结束/)
  assert.doesNotMatch(notice.text, /RM 将/)
  assert.match(notice.codes, /RM_NAV_RETRY_PENDING.*PROTOCOL_EXCEPTION_TIMEOUT/)
  assert.match(notice.original, /已确认写入未发生/)
})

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
  assert.match(expired.text, /LM7.*车辆存在警告.*等待超时.*原请求号/)
  assert.match(expired.codes, /RM_STATION_WARNING.*PROTOCOL_EXCEPTION_TIMEOUT/)

  const sent = runNotice({ ...timeout, protocol_operation: { ...protocol_operation,
    reason: 'RM_LIFT_MOVING', rmError: { ...rmError, sent: true } } })
  assert.match(sent.text, /已尝试发送.*原请求号/)
  assert.doesNotMatch(sent.text, /未下发|已下发|禁止重发/)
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
    assert.match(rendered.text, /LM7.*请核对.*原请求号/)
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
  assert.match(failure.text, /等待超时.*最近一次检查时指令尚未下发.*原请求号/)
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
    assert.doesNotMatch(notice.text, /未下发|已下发|禁止重发/)
    assert.match(notice.text, /原请求号/)
  }
})

test('same-station waiting and timeout explain the missing proof of arrival', () => {
  const pending = recoveryNotice(wait)
  assert.match(pending.text, /LM7.*发令前.*本次导航.*60 秒/)
  assert.equal(pending.code, op.reason)
  const failure = recoveryNotice(timeout)
  assert.match(failure.text, /LM7.*本次导航.*等待超时.*原请求号/)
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
