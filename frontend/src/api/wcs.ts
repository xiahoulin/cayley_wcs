import { post, type PageData } from './client'
import type { UserActivity } from '../utils/userActivity'

// ===== 类型 =====
export interface Protocol {
  function_api?:number; superseded?:boolean
  id?: number
  app_id?: number
  legacy_template?: boolean
  protocol_code: string
  protocol_name: string
  timeout_ms?: number
  target_system: string
  protocol_type: string
  data_format?: unknown
  transport_template?: unknown
  status?: string
  remark?: string
  lifecycle_state?: 'draft' | 'published' | 'retired'
  row_version?: number
}

export interface ProtocolPoint {
  id?: number
  protocol_id: number
  field_name: string
  symbol_name: string
  address: string
  data_type: string
  value_range: string
  sort?: number
  description?: string
  template_code?: string
  template_version?: number
  operation?: string
  direction?: 'request' | 'response'
  point_scope?: 'business' | 'internal'
  logical_type?: string
  required?: boolean
  nullable?: boolean
  default_value?: unknown
  constraints?: Record<string, unknown>
  scale?: number | string
  row_version?: number
}



export interface GatewayEndpoint {
  host: string
  port: number | null
  version: number
}

export interface Application {
  id?: number
  app_code: string
  app_name: string
  app_key?: string
  app_secret?: string
  protocol_id?: number | null
  direction: string
  device_type?: string
  adapter_type?: string
  work_mode?: string
  dispatch_strategy?: string
  failure_policy?: string
  desired_state?: string
  conn_params?: unknown
  gateway_endpoint?: GatewayEndpoint
  heartbeat_interval_ms?: number
  enabled?: boolean
  status?: string
  remark?: string
}

export interface ApplicationAdapterOption { code: string; name: string; protocolType: string; deviceTypes: string[] }
export const applicationAdapterOptions = () => post<ApplicationAdapterOption[]>('/application/adapter/options')

export interface DictType {
  id?: number
  type_code: string
  type_name: string
  sort?: number
  remark?: string
}

export interface DictItem {
  id?: number
  type_code: string
  item_code: string
  item_name: string
  item_value: string
  sort?: number
  remark?: string
}

export interface FaultCode {
  id?: number
  protocol_id?: number
  app_id?: number
  source_ref?: string
  code: number
  level: string
  name: string
  message: string
  suggestion: string
}

export interface Webhook {
  id?: number
  name: string
  url: string
  secret?: string
  event_types: string[]
  scope_app_ids: number[]
  enabled?: boolean
  remark?: string
}

export interface MatchDifference {
  field: string
  direction: string
  reason: string
  expected?: unknown
  actual?: unknown
}
export interface BindingMatch {
  compatible: boolean
  fingerprint?: string
  upstreamProtocolId?: number
  downstreamProtocolId?: number
  differences: MatchDifference[]
}

export interface PointResult {
  payload: Record<string, unknown>
  quality: string
  capturedAt: number | string
  error?: string
}

export interface WebhookDelivery {
  id: number
  webhook_id: number
  event_type: string
  biz_id: number
  status: string
  attempts: number
  next_retry_time: string
  last_response: string
  payload: string
}

export interface TaskSummary {
  total: number; completed: number; failed: number; cancelled: number
  inFlight: number; pending: number; completionRate: number; avgExecMillis: number
  failTop: { errorCode: number; count: number }[]
}
export interface DeviceUtilization { appId: number; appCode: string; runningMillis: number; windowMillis: number; utilization: number }
export interface AlarmTop { faultCode: number; count: number; level: string; latestMessage: string }

export interface AppBinding {
  id?: number
  upstream_app_id: number
  downstream_app_id: number
  scope?: string
  enabled?: boolean
  remark?: string
}

export interface ConnectionSnapshot {
  appId: number
  appCode: string
  appName: string
  deviceType: string
  protocolType: string
  state: string
  lastHeartbeatAt: number
  retryCount: number
  payload: Record<string, unknown>
  quality?: string
  capturedAt?: number | string
  protocolId?: number
}

export interface SlotUsage { max: number; used: number }
export interface ConnectionStatus { connections: ConnectionSnapshot[]; slots: SlotUsage }

export interface Alarm {
  id: number
  app_id: number
  fault_code: number
  level: string
  message: string
  suggestion: string
  status: string
  raised_time: string
}

// ===== 认证 =====
export { signIn as login, loginOptions, startSso, completeSso } from './client'

// ===== 字典 =====
export const dictItems = (typeCode: string) => post<DictItem[]>('/dict/item/list-by-type', { typeCode })

// ===== 协议 =====
export const protocolList = (pageIndex = 1, pageSize = 50) =>
  post<PageData<Protocol>>('/protocol/list', { pageIndex, pageSize })
export const protocolAll = () => post<Protocol[]>('/protocol/all')
export const protocolTemplates = () => post<Protocol[]>('/protocol/templates')
export const protocolDetail = (id: number) => post<Protocol>('/protocol/detail', { id })
function protocolFields(p:Protocol) {
  const {id,app_id,protocol_code,protocol_name,target_system,protocol_type,data_format,transport_template,status,remark,row_version,function_api,timeout_ms}=p
  return {id,app_id,protocol_code,protocol_name,target_system,protocol_type,data_format,transport_template,status,remark,row_version,function_api,timeout_ms}
}
export const protocolCreate = (p: Protocol) => post<Protocol>('/protocol/create', protocolFields(p))
export const protocolUpdate = (p: Protocol) => post<Protocol>('/protocol/update', protocolFields(p))
export const protocolDelete = (id: number) => post<boolean>('/protocol/delete', { id })
export const protocolPoints = (id: number) => post<ProtocolPoint[]>('/protocol/point/list', { id })
export const protocolPointCreate = (p: ProtocolPoint) => post<ProtocolPoint>('/protocol/point/create', p)
export const protocolPointUpdate = (p: ProtocolPoint) => post<ProtocolPoint>('/protocol/point/update', p)
export const protocolPointDelete = (id: number, row_version: number) => post<boolean>('/protocol/point/delete', { id, row_version })
export const protocolClone = (id: number, app_id?: number) => post<Protocol>('/protocol/clone', { id, app_id })
export const protocolTypeOptions = (protocol_type: string) => post<string[]>('/protocol/type/options', { protocol_type })

// ===== 应用 =====
export const applicationList = (pageIndex = 1, pageSize = 50) =>
  post<PageData<Application>>('/application/list', { pageIndex, pageSize })
export const applicationAll = (signal?: AbortSignal) => post<Application[]>('/application/all', {}, signal)
export const applicationDetail = (id: number) => post<Application>('/application/detail', { id })
export const applicationCreate = (a: Application) => post<Application>('/application/create', a)
export const applicationUpdate = (a: Application) => post<Application>('/application/update', a)
export const applicationDelete = (id: number) => post<boolean>('/application/delete', { id })
export const applicationResetSecret = (id: number) => post<Application>('/application/reset-secret', { id })

// ===== 连接治理 =====
export const connectionStatus = (signal?: AbortSignal) => post<ConnectionStatus>('/connection/status', {}, signal)
export const connectionOpen = (id: number) => post<ConnectionSnapshot>('/connection/open', { id })
export const connectionClose = (id: number) => post<boolean>('/connection/close', { id })
export const connectionReconnect = (id: number) => post<ConnectionSnapshot>('/connection/reconnect', { id })
export const connectionRead = (appId: number, payload: Record<string, null>) => post<PointResult>('/connection/read', { appId, payload })
export const connectionWrite = (appId: number, payload: Record<string, unknown>) => post<PointResult>('/connection/write', { appId, payload })

// ===== 上下位绑定授权 =====
export const bindingAll = () => post<AppBinding[]>('/binding/all')
export const bindingCreate = (b: AppBinding, activity?: UserActivity) => post<AppBinding>('/binding/create', b, undefined, activity)
export const bindingUpdate = (b: AppBinding, activity?: UserActivity) => post<AppBinding>('/binding/update', b, undefined, activity)
export const bindingDelete = (id: number) => post<boolean>('/binding/delete', { id })
export const bindingCheck = (upstream_app_id: number, downstream_app_id: number) =>
  post<BindingMatch>('/binding/check', { upstream_app_id, downstream_app_id })
// 按应用授权：查/设 某上位侧应用可指挥的下位侧应用集合
export const bindingGranted = (upstreamAppId: number) =>
  post<number[]>('/binding/granted', { upstreamAppId })
export const bindingGrant = (upstreamAppId: number, downstreamAppIds: number[], scope = 'dispatch', activity?: UserActivity) =>
  post<number[]>('/binding/grant', { upstreamAppId, downstreamAppIds, scope }, undefined, activity)

// ===== 报警 =====
export const alarmActive = (signal?: AbortSignal) => post<Alarm[]>('/alarm/active', {}, signal)
export const alarmList = (pageIndex = 1, pageSize = 100) =>
  post<PageData<Alarm>>('/alarm/list', { pageIndex, pageSize })
export const alarmAck = (id: number, ackBy = 'admin') => post<Alarm>('/alarm/ack', { id, ackBy })
export const alarmClear = (id: number) => post<boolean>('/alarm/clear', { id })
export const alarmResetFault = (appId: number) => post<boolean>('/alarm/reset-fault', { id: appId })

// ===== 字典 =====
export const dictTypeList = () => post<DictType[]>('/dict/type/list', {})
export const dictTypeCreate = (t: DictType) => post<DictType>('/dict/type/create', t)
export const dictTypeUpdate = (t: DictType) => post<DictType>('/dict/type/update', t)
export const dictTypeDelete = (id: number) => post<boolean>('/dict/type/delete', { id })
export const dictItemCreate = (i: DictItem) => post<DictItem>('/dict/item/create', i)
export const dictItemUpdate = (i: DictItem) => post<DictItem>('/dict/item/update', i)
export const dictItemDelete = (id: number) => post<boolean>('/dict/item/delete', { id })

// ===== 故障码 =====
export const faultCodeList = (protocolId: number) => post<FaultCode[]>('/fault-code/list', { id: protocolId })
export const applicationFaultCodes = (appId: number) => post<FaultCode[]>('/fault-code/application/list', { id: appId })
export const faultCodeCreate = (f: FaultCode) => post<FaultCode>('/fault-code/create', f)
export const faultCodeUpdate = (f: FaultCode) => post<FaultCode>('/fault-code/update', f)
export const faultCodeDelete = (id: number) => post<boolean>('/fault-code/delete', { id })

export const monitorWsTicket = (signal?: AbortSignal) =>
  post<{ ticket: string; expiresAtMillis: number }>('/monitor/ws-ticket', {}, signal)

// ===== 统计 =====
export const statsTaskSummary = (appId: number | null, fromMillis = 0, toMillis = 0) =>
  post<TaskSummary>('/stats/task-summary', { appId, fromMillis, toMillis })
export const statsDeviceUtilization = (appId: number | null, fromMillis = 0, toMillis = 0) =>
  post<DeviceUtilization[]>('/stats/device-utilization', { appId, fromMillis, toMillis })
export const statsAlarmTop = (appId: number | null, fromMillis = 0, toMillis = 0, topN = 10) =>
  post<AlarmTop[]>('/stats/alarm-top', { appId, fromMillis, toMillis, topN })

// ===== Webhook =====
export const webhookList = (pageIndex = 1, pageSize = 100) =>
  post<PageData<Webhook>>('/webhook/list', { pageIndex, pageSize })
export const webhookDetail = (id: number) => post<Webhook>('/webhook/detail', { id })
export const webhookCreate = (w: Webhook) => post<Webhook>('/webhook/create', w)
export const webhookUpdate = (w: Webhook) => post<Webhook>('/webhook/update', w)
export const webhookDelete = (id: number) => post<boolean>('/webhook/delete', { id })
export const webhookDeliveries = (webhookId: number, limit = 50) =>
  post<WebhookDelivery[]>('/webhook/deliveries', { webhookId, limit })
