// Shared communication labels; device task and motion states use their own protocol fields.
const communicationLabels: Record<string, string> = {
  NEW: '尚未连接',
  CONNECTING: '正在连接',
  CONNECTED: '连接已建立',
  RUNNING: '通信正常',
  DISCONNECTED: '通信中断',
  RECONNECTING: '正在重连',
  FAILED: '连接失败',
  CLOSED: '通信已关闭',
  UNCONFIGURED: '通信未配置',
  ONLINE: '通信正常',
  DEGRADED: '部分异常',
  AWAITING_REPLY: '等待总线应答',
  NO_RESPONSE: '总线连续无应答',
  PROTOCOL_ERROR: '应答帧异常',
  OFFLINE: '通信中断',
  STOPPED: '通信已停用',
  DRAINING: '等待通信就绪',
  UNKNOWN: '通信状态未知',
}

export const connectionStateLabel = (state?: string) => communicationLabels[state ?? 'UNKNOWN'] ?? '通信状态未知'

const robotCommunicationLabels: Record<string,string> = {CONNECTED:'在线',DISCONNECTED:'离线',FAILED:'离线',CONNECTING:'等待设备连接',UNAVAILABLE:'设备不可用'}
export const robotConnectionLabel = (state?: string) => robotCommunicationLabels[state ?? ''] ?? '状态未知'
