import type { ApplicationState } from '../api/deviceState'

export function deviceFaults(state: ApplicationState, fetchedAt: number, now: number) {
  const feedback = state.faults
  const serverNow = state.serverTime + Math.max(0, now - fetchedAt)
  const fresh = !!feedback?.supported && feedback.quality === 'GOOD' && feedback.receivedAt != null
    && serverNow - feedback.receivedAt <= state.staleAfterMs && feedback.receivedAt <= serverNow + 1000
    && state.enabled && state.desiredState === 'open' && (['RUNNING', 'ONLINE', 'DEGRADED'].includes(state.state)
      || (state.sensorKind === 'sensor_gateway' && ['AWAITING_REPLY','NO_RESPONSE','OFFLINE','PROTOCOL_ERROR'].includes(state.state)))
  const active = fresh ? feedback!.active.filter(fault => fault.known) : []
  const unconfigured = fresh ? feedback!.unconfiguredCodes : []
  const critical = active.filter(fault => ['fatal', 'error'].includes(fault.level))
  const detail = active.map(fault => `${fault.code} ${fault.name}：${fault.message}${fault.suggestion ? `；${fault.suggestion}` : ''}`).join('\n')
  return {
    supported: !!feedback?.supported, fresh, active, critical, unconfigured,
    label: critical.length ? `故障 ${critical.length} 项` : active.length ? `告警 ${active.length} 项`
      : unconfigured.length ? '设备码待配置' : fresh ? '无活动故障' : feedback?.supported ? '未知' : '未提供',
    tone: critical.length ? 'err' : active.length || unconfigured.length ? 'warn' : fresh ? 'ok' : 'muted',
    detail: detail || (unconfigured.length ? `请在该应用的故障码维护中配置：${unconfigured.join('、')}`
      : fresh ? '本次有效设备反馈没有已配置的活动故障' : '当前没有可用的实时故障反馈'),
  }
}
