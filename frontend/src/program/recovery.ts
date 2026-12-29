import type { ProtocolOperation, Run } from './model'
import { displayCode, displayText, explain } from '../utils/diagnostic.ts'

const admissionReasons: Record<string,string> = {
  RM_LIFT_NOT_HOME: '顶升机构未回零，当前授权要求导航前回零。请核对任务顺序和 RM 应用授权',
  RM_LIFT_HEIGHT_INVALID: '顶升高度反馈无效，请核对顶升高度和采集状态',
  RM_LIFT_MOVING: '顶升机构尚未停稳，请核对顶升动作是否完成',
  RM_LIFT_SPEED_INVALID: '顶升速度反馈无效，请核对顶升速度和采集状态',
  RM_CHASSIS_MOVING: '底盘尚未停稳，请核对车辆当前动作',
  RM_CHASSIS_FEEDBACK_INVALID: '无法确认底盘停稳，请核对速度和停车反馈',
  RM_LOCALIZATION_INVALID: '定位置信度无效，请核对车辆定位状态',
  RM_NAVIGATION_ACTIVE: '已有导航任务在等待、执行或暂停，请核对该任务状态',
  RM_NAVIGATION_FEEDBACK_INVALID: '导航状态反馈无效，请核对车辆任务和采集状态',
  RM_NAVIGATION_CHANGING: '连续两次导航反馈不一致，请核对车辆当前任务',
  RM_ADMISSION_NOT_READY: '未满足首次下发条件，请核对导航状态、底盘是否停稳、顶升反馈及导航前是否要求回零',
}

const reasons: Record<string,string> = {
  RM_NAV_RECONNECTING: '导航连接中断，RM 正在核对最后一次有效指令，请等待核对结果',
  RM_NAV_RETRY_PENDING: '已确认上次导航未写出，RM 将在重新核对下发条件后自动重发一次，无需手动操作',
  RM_NAV_EXECUTION_UNKNOWN: '尚不能确认车辆是否执行了导航，请按原请求号核对设备任务，确认前勿手动补发',
  RM_NAV_RETRY_EXHAUSTED: '导航尝试次数已达上限，请检查设备连接并核对原操作记录',
  RM_NAV_ATTEMPT_MISMATCH: '导航反馈与最新尝试序号不符，请按原请求号核对 RM 的尝试序号和到站记录',
  RM_NAV_PREVIOUS_ARRIVAL: '到站状态与发令前相同，尚未确认本次导航完成',
  RM_INVALID_FEEDBACK: '尚未取得能确认本次动作的有效反馈',
  RM_NAV_ADMISSION_DEADLINE: '未能在时限内完成状态采样或下发许可检查，请核对 RM 通信和设备反馈',
  RM_RESPONSE_UNAVAILABLE: '未收到 RM 对原操作的有效响应',
  RM_ACTION_IDENTITY_UNCERTAIN: '重连后无法确认反馈属于本次动作',
  RM_DEVICE_OFFLINE: '设备连接已关闭',
  AGV_OBSTACLE_BLOCKED: '车辆遇到障碍物',
  CONNECTION_UNAVAILABLE: '应用连接未就绪或配置已变化',
  RM_STATION_WARNING: '车辆存在警告，请核对当前设备告警',
  RM_SAMPLE_SESSION_MISMATCH: '采样期间设备连接已切换，请核对设备身份和最新状态',
  RM_STATION_PATH_PENDING: '导航仍有未完成的路径，请核对当前路线和任务',
  RM_STATION_TARGET_MISMATCH: '导航目标与请求站点不符，请核对目标站点及当前任务',
  RM_STATION_TASK_UNCONFIRMED: '无法确认导航已结束，请核对当前导航任务状态',
  RM_STATION_POSITION_UNCONFIRMED: '无法确认车辆已在目标站，请核对定位和当前站点',
  RM_STATION_TASK_CHANGED: '核对到站时导航任务发生变化，请核对车辆当前任务',
  RM_STATION_SAMPLE_STALE: '到站采样已过期，请核对设备连接和反馈时间',
  RM_STATION_HEIGHT_CHANGED: '到站采样期间顶升高度变化，请核对机构是否停稳',
  RM_FAULT_FEEDBACK_INVALID: '故障反馈无效，请核对车辆告警与采集状态',
  RM_EMERGENCY_FEEDBACK_INVALID: '急停反馈无效，请核对急停状态与采集连接',
  RM_OBSTACLE_FEEDBACK_INVALID: '障碍物反馈无效，请核对避障状态和采集连接',
  RM_JACK_FEEDBACK_INVALID: '顶升反馈无效，请核对机构状态和采集连接',
  RM_NAV_NO_EXECUTION_EVIDENCE: '尚未确认本次导航开始执行，请核对原操作和导航状态',
  RM_ROBOT_BUSY: '设备有在途动作或待核对的写入，请核对原操作和当前设备状态',
  RM_RECOVERY_NOT_APPROVED: '设备未登记异常恢复的现场签收，请核对 RM 设备配置和签收记录',
}

function targetOf(op?: ProtocolOperation) {
  if (op?.rmRecovery?.action !== 'navigate') return ''
  const station = displayText(op.rmRecovery.inputs?.station)
  // An attempt includes connection setup. It is not a count of commands received by the vehicle.
  const attempt = typeof op.attempt === 'number' && Number.isSafeInteger(op.attempt) && op.attempt > 0
    ? `第 ${op.attempt} 次尝试，` : ''
  return (station ? `目标站点 ${station}，` : '') + attempt
}

function navigationStatus(code: unknown) {
  switch (code) {
    case 'RM_NAV_RECONNECTING': return '正在核对导航'
    case 'RM_NAV_RETRY_PENDING': return '等待自动重发'
    case 'RM_NAV_EXECUTION_UNKNOWN': return '导航结果待确认'
    case 'RM_NAV_RETRY_EXHAUSTED': return '已达尝试上限'
  }
}

export function navigationLabel(run?: Run) {
  const op = run?.protocol_operation
  if (!run || !op?.nodeId || op.nodeId !== run.current_node || op.rmRecovery?.action !== 'navigate' ||
      run.state !== 'waiting_recovery' || op.phase !== 'WAITING_RECOVERY') return
  return navigationStatus(op.reason || op.rmError?.code)
}

function known(code: string) {
  if (Object.hasOwn(admissionReasons, code)) return admissionReasons[code]
  if (Object.hasOwn(reasons, code)) return reasons[code]
}

function explanation(rm: ProtocolOperation['rmError'], code: string, fallback: string) {
  const reason = displayText(rm?.reason) || known(code) || known(displayCode(rm?.code)) || displayText(rm?.message) || fallback
  return explain(reason, displayText(rm?.suggestion))
}

// Use the server's state and configured limit. A local clock cannot determine the result.
export function recoveryNotice(run: Run) {
  const waiting = run.state === 'waiting_recovery'
  const timeout = run.state === 'failed' && run.error_source === 'rm' &&
    run.error_code === 'PROTOCOL_EXCEPTION_TIMEOUT'
  if (!waiting && !timeout) return
  const op = run.protocol_operation
  if (!op?.nodeId || op.nodeId !== run.current_node || (op.phase !== 'WAITING_RECOVERY' && !op.rmError)) {
    if (waiting && (!run.message || run.message === 'waiting_recovery')) return { text: '等待异常恢复' }
    return
  }

  const reason = displayCode(op.reason) || displayCode(op.rmError?.code)
  const navigation = op.rmRecovery?.action === 'navigate'
  const target = targetOf(op)
  const limit = typeof op.timeoutMs === 'number' && Number.isFinite(op.timeoutMs) && op.timeoutMs > 0
    ? `${op.timeoutMs / 1000} 秒` : ''
  const admission = op.rmError?.sent === false || (op.rmError?.sent !== true && Object.hasOwn(admissionReasons, reason))
  const detail = explanation(op.rmError, reason, reason ? `等待原因 ${reason}，请核对原操作和设备反馈` : '等待设备反馈')
  const code = reason || undefined
  // RM persists sent before writing. A missing reply cannot prove delivery or non-execution.
  const sent = admission ? '指令尚未下发。' : op.rmError?.sent === true ? '已尝试发送。' : ''
  if (waiting) {
    const warning = !navigation && op.rmError?.sent === true ? '结果未确认前禁止重发。' : ''
    return { text: target + sent + warning + (limit ? explain(detail, `连续异常超时限值为 ${limit}`) : detail), code }
  }
  const late = run.message?.includes('截止后才收到') ? '，截止后才收到原操作反馈' : ''
  // An admission reason describes the last observation, not a final send receipt.
  const lastCheck = admission ? '，最近一次检查时指令尚未下发' : op.rmError?.sent === true ? '，已尝试发送' : ''
  const advice = navigation ? '本步骤已结束，请按原请求号核对车辆任务和当前位置' : '结果未确认前禁止重发'
  const timeoutText = `等待超时${limit ? '（' + limit + '）' : ''}${lastCheck}${late}。${advice}`
  // Never turn a pending status from the last poll into a promise of a future retry.
  const previous = navigation && (navigationStatus(op.rmError?.original_code) || navigationStatus(reason))
  const summary = previous ? `超时前状态为“${previous}”` : detail
  return { text: target + explain(summary, timeoutText), code }
}

const taskAdvice: Record<string,string> = {
  STEP_ACCESS_REVOKED: '请核对调用应用的启用状态和设备权限',
  STEP_PROTOCOL_CHANGED: '请核对当前协议及任务点位映射',
  OPERATION_OWNER_LOST: '请核对运行记录和设备占用，确认结果前勿手动补发',
  PROTOCOL_EXCEPTION_TIMEOUT: '请按原操作号核对设备状态，确认结果前勿手动补发',
}

function label(source: unknown, value: unknown) {
  const code = displayCode(value)
  const origin = displayCode(source)
  return code && code !== '0' ? (origin ? `${origin} · ${code}` : code) : ''
}

export function runNotice(run: Run) {
  const failed = run.state === 'failed' || run.state === 'interrupted'
  const waiting = run.state === 'waiting_recovery'
  const op = run.protocol_operation?.nodeId && run.protocol_operation.nodeId === run.current_node
    ? run.protocol_operation : undefined
  if (!failed && !waiting) {
    if (run.state === 'waiting_navigation' && op?.phase === 'IN_PROGRESS' && op.rmRecovery?.action === 'navigate') {
      return { text: targetOf(op) + '导航执行中，等待确认到站后继续下一步' }
    }
    return { text: displayText(run.message) }
  }
  const fault = failed && (!run.fault?.step?.nodeId || !run.current_node || run.fault.step.nodeId === run.current_node ||
    run.fault.step.nodeId === 'TASK') ? run.fault : undefined
  const rm = fault?.rmError ?? op?.rmError
  const notice = recoveryNotice(op && fault?.rmError ? { ...run, protocol_operation: { ...op, rmError: rm } } : run)
  const failureCode = displayCode(run.error_code) || displayCode(fault?.code)
  const diagnostic = fault?.diagnostic
  const rmCode = displayCode(rm?.code)
  const message = displayText(run.message) || displayText(fault?.message)
  let text = notice?.text || message
  if (failed && !notice) {
    const fallback = message || (run.state === 'interrupted' ? '程序运行中断' : '程序执行失败')
    const reason = rm ? explanation(rm, rmCode || failureCode, fallback)
      : displayText(diagnostic?.reason) || message || known(failureCode) || fallback
    const advice = Object.hasOwn(taskAdvice, failureCode) ? taskAdvice[failureCode] : '请核对当前步骤和原操作记录'
    const suggestion = displayText(rm?.suggestion) ? '' : displayText(diagnostic?.suggestion) || (reason.includes('请') ? '' : advice)
    text = targetOf(op) + explain(reason, suggestion)
  }
  const codes = new Set<string>()
  if (notice?.code && ![rmCode, failureCode].includes(notice.code) && !text.includes(notice.code)) codes.add(notice.code)
  if (rmCode) codes.add(label(rm?.source || 'rm', rmCode))
  const source = run.error_source || fault?.source
  const specific = displayCode(diagnostic?.code)
  if (specific && ![rmCode, failureCode].includes(specific)) codes.add(label(source, specific))
  if (failed && failureCode) codes.add(label(source, failureCode))
  codes.delete('')
  if (failed && !codes.size) codes.add(run.state === 'interrupted' ? 'WCS_RUN_INTERRUPTED' : 'WCS_RUN_FAILED')

  const original = label(rm?.original_source ?? (rm?.original_code == null ? source : undefined), rm?.original_code ?? fault?.rawCode)
  const originalMessage = displayText(rm?.original_message) || displayText(rm?.message) || displayText(rm?.reason) || displayText(fault?.message)
  const raw = [original && !codes.has(original) ? original : '', originalMessage && !text.includes(originalMessage) ? originalMessage : ''].filter(Boolean)
  return { text, codes: [...codes].join(' / '), original: raw.length ? '原始反馈 ' + raw.join(' · ') : '' }
}
