import { post } from './client'

/** 设备端点：host/port/超时；租户由所属应用带出，界面不维护。 */
export interface DeviceEndpoint {
  id: number
  ref: string
  host: string
  port: number
  timeout_ms: number
}

export interface ProbeResult {
  reachable: boolean
  latencyMs: number
  message: string
}

export const endpointList = () => post<DeviceEndpoint[]>('/endpoint/list', {})

export const endpointSave = (payload: { id?: number; ref: string; host: string; port: number; timeoutMs: number }) =>
  post<DeviceEndpoint>('/endpoint/save', payload)

/** 只做 TCP 连通性探测，不向设备发送报文。 */
export const endpointTest = (payload: { host: string; port: number; timeoutMs?: number }) =>
  post<ProbeResult>('/endpoint/test', payload)
