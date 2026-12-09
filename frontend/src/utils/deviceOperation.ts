import type { ApplicationState, StatePoint } from '../api/deviceState'
import { pointQuality, qualityLabel } from './statePoints'
import { deviceFaults } from './deviceFaults'

export interface DeviceOperation {
  code: string
  label: string
  tone: 'ok' | 'warn' | 'err' | 'muted'
  detail: string
}

const operation = (code: string, label: string, tone: DeviceOperation['tone'], detail: string): DeviceOperation =>
  ({ code, label, tone, detail })
const unknown = (detail: string) => operation('UNKNOWN', '未知', 'muted', detail)
const number = (value: unknown): number | undefined =>
  typeof value === 'number' && Number.isFinite(value) ? value : undefined

/** Display only: use readable, fresh device feedback, never commands, task leases or application workMode. */
export function deviceOperation(state: ApplicationState, fetchedAt: number, now: number): DeviceOperation {
  if (!state.enabled || state.desiredState !== 'open' || !['RUNNING', 'ONLINE', 'DEGRADED'].includes(state.state))
    return unknown('当前没有可用的实时设备反馈')
  if (state.adapterType === 'robot_manager' && state.deviceConnection?.state !== 'CONNECTED')
    return unknown(state.deviceConnection?.message || 'RM平台已连接，目标机器人尚未在线')

  const faults = deviceFaults(state, fetchedAt, now)
  if (faults.critical.length) return operation('FAULT', '故障', 'err', faults.detail)
  if (faults.supported && !faults.fresh) return unknown('实时故障反馈缺失或已过期')
  if (faults.unconfigured.length) return unknown(`设备反馈码待配置：${faults.unconfigured.join('、')}`)

  const serverNow = state.serverTime + Math.max(0, now - fetchedAt)
  const fresh = (point: StatePoint) => point.readable && point.receivedAt != null
    && Number.isFinite(point.receivedAt) && point.receivedAt <= serverNow + 1000
    && pointQuality(point, state, fetchedAt, now) === 'GOOD'
  const points = new Map<string, StatePoint>()
  for (const point of state.points) {
    if (!points.has(point.field) || point.protocolId === state.protocolId) points.set(point.field, point)
  }
  const value = (field: string): unknown => {
    const point = points.get(field)
    return point && fresh(point) ? point.value : undefined
  }

  if (state.adapterType === 'seer_agv' || state.adapterType === 'robot_manager') {
    if (!faults.supported) return unknown('尚未提供实时故障反馈')
    // Older published contracts contain packet points instead of scalar fields.
    const packets = new Map<number, Record<string, unknown>>()
    const seer = (api: number, field: string): unknown => {
      const scalar = value(`${api === 1005 ? 'speed' : 'nav'}_${field}`)
      if (scalar != null) return scalar
      if (!packets.has(api)) {
        const packetField = api === 1005 ? 'seer_speed' : 'seer_navigation'
        const packetValue = value(packetField)
        try {
          const packet = typeof packetValue === 'string' ? JSON.parse(packetValue) : undefined
          const received = typeof packet?.receivedAt === 'string' ? Date.parse(packet.receivedAt) : NaN
          if (packet?.api === api && Number.isFinite(received) && received <= serverNow + 1000
            && serverNow - received <= (points.get(packetField)?.staleAfterMs ?? state.staleAfterMs) && packet.payload && typeof packet.payload === 'object'
            && !Array.isArray(packet.payload) && (packet.payload.ret_code == null || packet.payload.ret_code === 0))
            packets.set(api, packet.payload)
        } catch { /* Unrecognized packet feedback stays unknown. */ }
      }
      return packets.get(api)?.[field]
    }
    const task = number(seer(1020, 'task_status'))
    const velocities = ['vx', 'vy', 'w'].map(field => number(seer(1005, field)))
    const moving = velocities.some(speed => speed != null && Math.abs(speed) > 0.001)
    const stopped = seer(1005, 'is_stop') === true && velocities.every(speed => speed != null && Math.abs(speed) <= 0.001)
    if (moving) return operation('RUNNING', '运行中', 'warn', '设备实际速度反馈表明车辆正在运动')
    if (task === 2) return operation('RUNNING', '运行中', 'warn', stopped ? '导航任务执行中，车辆当前停止' : '设备反馈导航任务正在执行')
    if (task === 3) return operation('PAUSED', '已暂停', 'warn', '设备反馈导航任务已暂停')
    if (task === 1) return operation('WAITING', '等待执行', 'warn', '设备反馈导航任务等待执行')
    if (task != null && [0, 4, 5, 6].includes(task) && stopped)
      return operation('IDLE', '空闲', 'ok', `${task === 4 ? '导航已完成' : task === 5 ? '上次导航失败，当前实时故障已解除' : task === 6 ? '导航已取消' : '无导航任务'}，实际速度反馈已停稳`)
    return unknown('导航状态或实际速度反馈缺失、过期或未确认停稳')
  }

  if (state.adapterType === 'dr164_sensor') {
    const kind = state.sensorKind ?? state.deviceType
    if(kind==='sensor_gateway') {
      const selected = state.points.filter(p => p.collected !== false && p.readable)
      const valid = selected.filter(p => fresh(p) && p.value != null)
      if (valid.length && valid.length === selected.length) return operation('MEASURING','采集中','ok','本轮所选测量均有效')
      const pending = selected.filter(p => !valid.includes(p))
      const quality = (p: StatePoint) => pointQuality(p, state, fetchedAt, now)
      if (pending.length === 1 && pending[0].field === 'infrared_temperature') {
        const ir = quality(pending[0])
        if (ir === 'WARMUP_UNKNOWN' || ir === 'WARMING_UP')
          return operation('WARMING_UP',ir === 'WARMUP_UNKNOWN' ? '红外供电待确认' : '红外预热中','warn',
            `红外已应答，温度有效性待确认。其余有效点位 ${valid.length} 项。`)
      }
      if (valid.length || pending.some(p => quality(p) === 'PARTIAL'))
        return operation('MEASURING','部分采集','warn',pending.map(p => p.label+'（'+qualityLabel(quality(p))+'）').join('、'))
      return unknown('尚未收到有效的本轮测量反馈')
    }
    const measurements = state.points.filter(point => point.collected !== false && point.readable && point.scope === 'business'
      && (kind === 'vibration_sensor' ? point.field.startsWith('vibration_')
        : kind === 'noise_sensor' ? point.field === 'noise' : kind === 'infrared_sensor' && point.field === 'infrared_temperature'))
    const received = measurements.filter(point => point.receivedAt != null
      && point.receivedAt <= serverNow + 1000 && serverNow - point.receivedAt <= (point.staleAfterMs ?? state.staleAfterMs))
    const good = measurements.filter(point => fresh(point) && number(point.value) != null)
    if (received.some(point => point.quality === 'OUT_OF_RANGE'))
      return operation('MEASUREMENT_ABNORMAL', '测量超量程', 'warn', '传感器返回的测量值超出已配置量程')
    if (good.length) return operation('MEASURING', good.length === measurements.length ? '采集中' : '部分采集',
      good.length === measurements.length ? 'ok' : 'warn', `${good.length}/${measurements.length} 项测量反馈有效；不据此推断被测设备的作业状态`)
    if (received.some(point => point.quality === 'WARMING_UP'))
      return operation('WARMING_UP', '预热中', 'warn', '测量反馈处于已确认的预热阶段')
    return unknown('没有有效测量反馈，或传感器预热状态尚未确认')
  }

  // These are the published numeric feedback contracts shared by standard transport adapters.
  if (!['standard', undefined].includes(state.adapterType)
    || !['stacker', 'palletizer', 'conveyor', 'lift', 'auto_door'].includes(state.deviceType))
    return unknown('该设备尚未提供可识别的作业状态反馈')

  const stacker = ['stacker', 'palletizer'].includes(state.deviceType)
  if (!faults.supported) return unknown('尚未提供实时故障反馈')

  if (state.deviceType === 'auto_door') {
    const door = number(value('status_DoorState'))
    if (door === 2 || door === 3) return operation('RUNNING', door === 2 ? '开门中' : '关门中', 'warn', '依据设备门状态反馈')
    if (door === 0 || door === 1) return operation('IDLE', '空闲', 'ok', door === 0 ? '门已关闭，无故障反馈' : '门已开启，无故障反馈')
    return unknown('门状态反馈缺失、过期或枚举无法识别')
  }

  const speeds = stacker ? ['Walk', 'Lift', 'Fork'].map(axis => number(value(`status_Speed_${axis}`))) : []
  if (speeds.some(speed => speed != null && speed !== 0))
    return operation('RUNNING', '运行中', 'warn', '设备实际速度反馈表明机构正在运动')
  const task = number(value('status_Task'))
  if (task === 1) return operation('RUNNING', '运行中', 'warn', '设备反馈正在执行任务（status_Task=1）')
  if (task === 2) return operation('COMPLETED', '已完成', 'ok', '设备反馈任务已完成（status_Task=2），等待握手复位')
  if (task === 0) {
    if (stacker && speeds.some(speed => speed == null)) return unknown('设备无任务，但机构速度反馈缺失或过期')
    if (stacker && number(value('status_Mode')) === 0) return operation('POWERED_OFF', '已断电', 'muted', 'PLC 运行模式反馈断电且无任务、无运动')
    if (stacker && number(value('status_Mode')) === 3) return operation('MAINTENANCE', '维护中', 'warn', 'PLC 运行模式反馈维护且无任务、无运动')
    return operation('IDLE', '空闲', 'ok', '设备反馈无任务且无故障')
  }
  return unknown('设备任务状态反馈缺失、过期或枚举无法识别')
}
