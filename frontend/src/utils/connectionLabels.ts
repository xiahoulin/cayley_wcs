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
  DEGRADED: '通信异常',
  OFFLINE: '通信中断',
  STOPPED: '通信已停用',
  DRAINING: '等待通信就绪',
  UNKNOWN: '通信状态未知',
}

export const connectionStateLabel = (state?: string) => communicationLabels[state ?? 'UNKNOWN'] ?? '通信状态未知'
