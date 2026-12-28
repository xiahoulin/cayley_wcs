import type { Run } from './model'

const reasons: Record<string,string> = {
  RM_NAV_PREVIOUS_ARRIVAL: '到站状态与发令前相同，尚未确认本次导航完成',
  RM_INVALID_FEEDBACK: '尚未取得能确认本次动作的有效反馈',
  RM_RESPONSE_UNAVAILABLE: '未收到 RM 对原操作的有效响应',
  RM_ACTION_IDENTITY_UNCERTAIN: '重连后无法确认反馈属于本次动作',
  RM_ADMISSION_NOT_READY: '设备尚未满足首次下发条件',
  RM_DEVICE_OFFLINE: '设备连接已关闭',
  AGV_OBSTACLE_BLOCKED: '车辆遇到障碍物',
  CONNECTION_UNAVAILABLE: '应用连接未就绪或配置已变化',
}

// Use the server's state and configured limit. A local clock cannot determine the result.
export function recoveryNotice(run: Run) {
  const waiting = run.state === 'waiting_recovery'
  const timeout = run.state === 'failed' && run.error_source === 'rm' &&
    run.error_code === 'PROTOCOL_EXCEPTION_TIMEOUT'
  if (!waiting && !timeout) return
  const op = run.protocol_operation
  if (op?.phase !== 'WAITING_RECOVERY' || !op.nodeId || op.nodeId !== run.current_node) {
    if (waiting && (!run.message || run.message === 'waiting_recovery')) return { text: '等待异常恢复' }
    return
  }

  const reason = typeof op.reason === 'string' && /^[A-Z0-9_-]{1,96}$/.test(op.reason) ? op.reason : ''
  const station = op.rmRecovery?.action === 'navigate' ? op.rmRecovery.inputs?.station : undefined
  const target = typeof station === 'string' && station.trim() ? `目标站点 ${station.trim()}，` : ''
  const limit = typeof op.timeoutMs === 'number' && Number.isFinite(op.timeoutMs) && op.timeoutMs > 0
    ? `${op.timeoutMs / 1000} 秒` : ''
  const detail = reasons[reason] || (reason ? `等待原因 ${reason}` : '等待设备反馈')
  const code = reasons[reason] ? reason : undefined
  if (waiting) return { text: target + detail + (limit ? `。连续异常超时限值为 ${limit}` : ''), code }
  const late = run.message?.includes('截止后才收到') ? '，截止后才收到原操作反馈' : ''
  return { text: `${target}${detail}。等待超时${limit ? '（' + limit + '）' : ''}${late}，禁止重发`, code }
}
