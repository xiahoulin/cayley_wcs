import axios from 'axios'
import { apiFailure, transportFailure, type Diagnostic } from '../utils/diagnostic.ts'
import { auth, sameSession } from '../store/auth.ts'
import { captureUserActivity, type UserActivity } from '../utils/userActivity.ts'
import { BrowserSessionError, browserSession, browserExpiresSoon, isBrowserAccess } from '../browser-session.ts'

export interface ApiResponse<T> {
  isSuccess: boolean
  code: number
  errorMessage: string
  diagnostic?: Diagnostic
  data: T
}

export interface PageData<T> {
  rows: T[]
  totals: number
}

const base = import.meta.env.VITE_BASE_API || '/api'
const useBrowserLogin = import.meta.env.VITE_BROWSER_SESSION_V2 === 'true'
const http = axios.create({ baseURL: base, timeout: 15000 })

function changed(): never {
  throw new Error('登录会话已变更，请核对当前账号和操作记录（WCS_SESSION_CHANGED）')
}

function syncCurrent(expected: string) {
  auth.syncStorage()
  if (!sameSession(auth.token, expected)) changed()
  return auth.token
}

// Only called before sending a protected request. Background polling never records human activity.
async function renew(access: string) {
  try {
    const grant = await browserSession(base).refresh(access)
    const current = syncCurrent(access)
    if (current !== access) return current
    if (!sameSession(access, grant.access_token)) changed()
    auth.setSession(grant.access_token, grant.user_name, grant.auth_source === 'SSO')
    return grant.access_token
  } catch (error) {
    auth.syncStorage()
    if (auth.token === access) {
      if (error instanceof BrowserSessionError && error.status === 401) auth.logout()
      else auth.notice = error instanceof BrowserSessionError ? error.message : '无法续签登录，请稍后重试（WCS_SESSION_RENEWAL）'
    }
    throw error
  }
}

http.interceptors.request.use(async config => {
  if (config.url === '/login' || config.url === '/logout') return config
  // Capture the originating login in post(), before Axios schedules this interceptor.
  const previous = config.headers.Authorization
  let access = syncCurrent(typeof previous === 'string' ? previous.slice(7) : auth.token)
  if (access && isBrowserAccess(access)) {
    const target = new URL(http.getUri(config), location.href)
    if (location.protocol !== 'https:' || target.origin !== location.origin || target.username || target.password) {
      auth.notice = 'Web 会话仅支持同源 HTTPS 站点（WCS_SESSION_ORIGIN）'
      throw new Error(auth.notice)
    }
    if (browserExpiresSoon(access)) access = syncCurrent(await renew(access))
  }
  if (access) config.headers.Authorization = `Bearer ${access}`
  return config
})

http.interceptors.response.use(
  resp => {
    const header = resp.config.headers.Authorization
    if (resp.config.url !== '/logout' && typeof header === 'string') syncCurrent(header.slice(7))
    return resp
  },
  error => {
    const header = error?.config?.headers?.Authorization
    const status = error?.response?.status
    auth.onAuthFailure(status, header)
    if (auth.token && header === `Bearer ${auth.token}` && isBrowserAccess(auth.token)) {
      if (status === 403) auth.notice = '当前操作未获授权，登录仍然有效，请核对权限（HTTP 403）'
      if (status === 503) auth.notice = '服务暂时不可用，请核对原操作结果（HTTP 503）'
      if (error?.code === 'ECONNABORTED') auth.notice = transportFailure(error.code)
    }
    // Keep Axios status and cancellation semantics. A failed write must never be replayed.
    if (axios.isAxiosError(error) && !axios.isCancel(error)) {
      error.message = status ? apiFailure(error.response?.data, status) : transportFailure(error.code)
    }
    return Promise.reject(error)
  },
)

export class ApiError extends Error {
  readonly code: number
  constructor(code: number, message: string) { super(message); this.name = 'ApiError'; this.code = code }
}

export async function post<T>(url: string, body?: unknown, signal?: AbortSignal, activity?: UserActivity): Promise<T> {
  const headers: Record<string, string> = url === '/login' ? {} : { Authorization: auth.token ? `Bearer ${auth.token}` : '' }
  if (url !== '/login' && url !== '/logout' && url !== '/monitor/ws-ticket' && isBrowserAccess(auth.token)
      && (activity ?? captureUserActivity())?.()) headers['X-Session-Activity'] = 'user'
  const resp = await http.post<ApiResponse<T>>(url, body ?? {}, { signal, headers })
  const payload = resp.data
  if (!payload || typeof payload.isSuccess !== 'boolean')
    throw new Error('服务响应格式异常，请核对后端版本和原操作结果（WCS_RESPONSE_INVALID）')
  if (!payload.isSuccess) throw new ApiError(payload.code, apiFailure(payload))
  return payload.data
}

// These calls use the browser protocol independently of the password-login build flag.
export function loginOptions() {
  return browserSession(base).options()
}

export function startSso() {
  return browserSession(base).startSso()
}

export async function completeSso(): Promise<boolean> {
  const prior = auth.storedToken()
  const revision = auth.revision
  const result = await browserSession(base).completeSso()
  if (auth.revision !== revision || auth.storedToken() !== prior) changed()
  if (result === null) return false
  auth.setSsoSession(result)
  return true
}

export async function signIn(userName: string, password: string) {
  const prior = auth.storedToken()
  const revision = auth.revision
  const result = useBrowserLogin
    ? await browserSession(base).login(userName, password)
    : await post<{ access_token: string; user_name: string }>('/login', { user_name: userName, password })
  if (auth.revision !== revision || auth.storedToken() !== prior) changed()
  if (!result?.access_token || isBrowserAccess(result.access_token) !== useBrowserLogin)
    throw Object.assign(new Error('登录协议不匹配，请联系管理员（WCS_LOGIN_PROTOCOL）'), { code: 'WCS_LOGIN_PROTOCOL' })
  auth.setSession(result.access_token, result.user_name)
}

export async function signOutEverywhere() {
  auth.syncStorage()
  const access = auth.token
  if (!auth.isSso) changed()
  const status = await browserSession(base).logoutSso(access)
  auth.syncStorage()
  const stored = auth.storedToken()
  if ((stored && !sameSession(stored, access)) || (auth.token && !sameSession(auth.token, access))) changed()
  auth.logout()
  auth.ssoLogoutWarning = status === 'LOCAL_ONLY'
}

export async function signOut() {
  auth.syncStorage()
  const token = auth.token
  if (!token) return
  auth.logout()
  if (isBrowserAccess(token)) return browserSession(base).logout(token)
  const resp = await http.post<ApiResponse<boolean>>('/logout', {}, {
    headers: { Authorization: `Bearer ${token}` },
  })
  if (!resp.data?.isSuccess || !resp.data.data) throw new Error('无法确认服务端退出，请关闭浏览器并联系管理员（WCS_LOGOUT_UNKNOWN）')
}

export default http
