// Web V2 is opt-in. The browser alone owns both HttpOnly cookies.
// The JWT payload is used for scheduling and detecting stale tabs, never for authorization.
const app = 'wcs'
const key = 'cayley.' + app + '.browser.v2'
const suffix = '/auth/v2/'
const clients = new Map<string, BrowserSession>()

export interface BrowserGrant {
  access_token: string
  expire: number
  session_version: 2
  auth_source?: 'SSO'
  generation: number
  idle_expires_at: number
  absolute_expires_at: number
  user_name: string
  user_num: string
  user_id: number
  tenant_id: number
  user_role: string
  userrole_id: number
  [name: string]: any
}

export class BrowserSessionError extends Error {
  readonly status: number
  readonly code: string
  constructor(status: number, code: string) {
    super(status === 401 ? '登录已失效，请重新登录'
      : status === 403 ? '访问来源或权限不允许本次请求'
      : status === 409 ? '登录状态已变更，请稍后重试'
      : status === 503 ? '登录服务暂不可用，请稍后重试'
      : status === 404 ? '当前站点未启用浏览器会话'
      : code === 'browser_unsupported' ? '请使用支持安全会话的浏览器并通过本站 HTTPS 入口登录'
      : '登录请求未完成，请稍后重试')
    this.name = 'BrowserSessionError'
    this.message += `（WCS_SESSION_${status || 'FAILED'}）`
    this.status = status
    this.code = code
  }
}

function payload(token: string): { sid?: unknown; exp?: unknown } {
  try {
    if (!token || token.length > 16384) return {}
    const parts = token.split('.')
    if (parts.length !== 3 || !parts[1]) return {}
    const value = JSON.parse(atob(parts[1].replace(/-/g, '+').replace(/_/g, '/')))
    return value && typeof value === 'object' ? value : {}
  } catch {
    return {}
  }
}

export function browserSid(token: string): string {
  const sid = payload(token).sid
  return typeof sid === 'string' && /^b2[.][A-Za-z0-9_-]{43}$/.test(sid) ? sid : ''
}

export function isBrowserAccess(token: string): boolean {
  return !!browserSid(token)
}

export function browserExpiresSoon(token: string): boolean {
  const exp = payload(token).exp
  return typeof exp !== 'number' || !Number.isFinite(exp) || exp * 1000 <= Date.now() + 30000
}

function randomId(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('')
}

// Only non-credential metadata crosses tabs. Web Locks serialize Set-Cookie operations
// for this application. A following tab fetches the same grant with the same request ID.
interface Marker {
  sid: string
  request?: string
  until?: number
}

function marker(sid: string): Marker {
  let current: Marker | null
  try {
    current = JSON.parse(localStorage.getItem(key) || 'null')
  } catch {
    throw new BrowserSessionError(0, 'browser_unsupported')
  }
  if (!sid || !current || current.sid !== sid) throw new BrowserSessionError(401, 'session_replaced')
  return current
}

function write(value: Marker): void {
  try {
    localStorage.setItem(key, JSON.stringify(value))
  } catch {
    throw new BrowserSessionError(0, 'browser_unsupported')
  }
}

async function exclusive<T>(base: string, job: (prefix: string) => Promise<T>): Promise<T> {
  try {
    const url = new URL(base || '/', location.origin)
    if (url.protocol !== 'https:' || url.origin !== location.origin || url.username || url.password ||
        url.search || url.hash || !navigator.locks || !globalThis.isSecureContext) {
      throw new BrowserSessionError(0, 'browser_unsupported')
    }
    return await navigator.locks.request(key, () => job(url.href.replace(/\/+$/, '') + suffix))
  } catch (error) {
    if (error instanceof BrowserSessionError) throw error
    throw new BrowserSessionError(0, 'browser_unsupported')
  }
}

async function send(prefix: string, op: 'login' | 'refresh' | 'logout' | 'sso/start' | 'sso/complete' | 'sso/logout' | 'options', request: string,
                    body: object, sid?: string): Promise<any> {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 8000)
  try {
    const response = await fetch(prefix + op, {
      method: 'POST', redirect: 'error', credentials: 'same-origin', mode: 'same-origin',
      cache: 'no-store', signal: controller.signal,
      headers: { 'Content-Type': 'application/json', 'X-Session-Request': request,
        ...(sid ? { 'X-Session-Sid': sid } : {}) },
      body: JSON.stringify(body),
    })
    if (!response.ok) throw new BrowserSessionError(response.status, 'browser_' + op + '_failed')
    const doc = await response.json()
    if (!(doc?.isSuccess === true)) throw new BrowserSessionError(0, 'invalid_response')
    return doc.data
  } catch (error) {
    if (error instanceof BrowserSessionError) throw error
    throw new BrowserSessionError(0, 'transport_failed')
  } finally {
    clearTimeout(timer)
  }
}

function grant(data: any, expected?: string): BrowserGrant {
  const sid = browserSid(data?.access_token)
  if (!sid || data.session_version !== 2 || data.expire !== 15 ||
      !Number.isSafeInteger(data.generation) || data.generation < 1 ||
      !Number.isSafeInteger(data.idle_expires_at) || !Number.isSafeInteger(data.absolute_expires_at)
      || 'refresh_token' in data || browserExpiresSoon(data.access_token)) {
    throw new BrowserSessionError(0, 'invalid_response')
  }
  if (expected && sid !== expected) throw new BrowserSessionError(401, 'session_replaced')
  return data
}

export interface LoginOptions {
  mode: 'LOCAL' | 'HYBRID' | 'SSO_ONLY'
  local: boolean
  sso: boolean
}

const ticketKey = key + '.oidc'
interface SsoTicket {
  state: string
  iss: string
  redirect: string
  tab: string
  expires: number
  marker: string
  back: string
}
let completion: { ticket: SsoTicket; code: string } | null = null

// Run before the router, analytics or business requests. No code or token goes into storage.
export function captureSso(): boolean {
  const url = new URL(location.href)
  const params = url.searchParams
  const response = params.has('code') || params.has('error')
  const endpoint = url.pathname.endsWith('/sso/return') || params.has('iss')
  if (!endpoint && !(params.has('state') && response)) return false
  if (!response && !params.has('state')) return false
  completion = null
  history.replaceState(null, '', url.pathname)
  try {
    const ticket: SsoTicket = JSON.parse(sessionStorage.getItem(ticketKey) || 'null')
    if (!ticket || ticket.redirect !== url.origin + url.pathname || ticket.state !== params.get('state')) return true
    sessionStorage.removeItem(ticketKey)
    const back = new URL(ticket.back, url.origin)
    if (back.origin === url.origin && !back.search && !back.username && !back.password) {
      history.replaceState(null, '', back.href)
    }
    const allowed = ['state', 'code', 'iss', 'session_state']
    let valid = !url.hash
    params.forEach((_, name) => {
      if (!allowed.includes(name) || params.getAll(name).length !== 1) valid = false
    })
    const code = params.get('code') || ''
    if (valid && params.get('iss') === ticket.iss && /^[A-Za-z0-9._~-]{1,2048}$/.test(code)) {
      completion = { ticket, code }
    }
  } catch { /* Invalid or inaccessible tab state is a failed login. */ }
  return true
}

export class BrowserSession {
  private readonly base: string
  private readonly pending = new Map<string, Promise<BrowserGrant>>()
  private revision = 0
  constructor(base: string) { this.base = base }

  async options(): Promise<LoginOptions> {
    const url = new URL(this.base || '/', location.origin)
    if (!['http:', 'https:'].includes(url.protocol) || url.origin !== location.origin ||
        url.search || url.hash || url.username || url.password) {
      throw new BrowserSessionError(0, 'invalid_origin')
    }
    const prefix = url.href.replace(/\/+$/, '') + suffix.slice(0, -3)
    const policy = await send(prefix, 'options', randomId(), {})
    if (!policy || !['LOCAL', 'HYBRID', 'SSO_ONLY'].includes(policy.mode) ||
        policy.local !== (policy.mode !== 'SSO_ONLY') || policy.sso !== (policy.mode !== 'LOCAL')) {
      throw new BrowserSessionError(0, 'invalid_policy')
    }
    return policy
  }

  startSso(): Promise<void> {
    const revision = ++this.revision
    return exclusive(this.base, async prefix => {
      const tab = randomId()
      const data = await send(prefix.slice(0, -3), 'sso/start', tab, {})
      const target = new URL(data?.authorization_url)
      const params = target.searchParams
      const state = params.get('state') || ''
      const redirect = new URL(params.get('redirect_uri') || '')
      const path = '/protocol/openid-connect/auth'
      if (target.protocol !== 'https:' || target.username || target.password || target.hash ||
          !target.pathname.endsWith(path) || params.get('response_type') !== 'code' ||
          params.get('code_challenge_method') !== 'S256' || !params.get('code_challenge') ||
          !/^[A-Za-z0-9_-]{43}$/.test(state) || !params.get('nonce') ||
          redirect.origin !== location.origin || redirect.username || redirect.password ||
          redirect.search || redirect.hash || data.expires_in !== 300 || revision !== this.revision) {
        throw new BrowserSessionError(0, 'invalid_sso_start')
      }
      const ticket: SsoTicket = {
        tab, state, iss: target.origin + target.pathname.slice(0, -path.length), redirect: redirect.href,
        expires: Date.now() + 300000, marker: localStorage.getItem(key) || '',
        back: location.origin + location.pathname + (location.hash || '').split('?')[0],
      }
      sessionStorage.setItem(ticketKey, JSON.stringify(ticket))
      location.assign(target.href)
    })
  }

  completeSso(): Promise<BrowserGrant | null> {
    const saved = completion
    completion = null
    const revision = ++this.revision
    return exclusive(this.base, async prefix => {
      if (!saved || !Number.isSafeInteger(saved.ticket.expires) || saved.ticket.expires <= Date.now() ||
          saved.ticket.expires > Date.now() + 300000 || !/^[a-f0-9]{32}$/.test(saved.ticket.tab)) {
        throw new BrowserSessionError(401, 'sso_expired')
      }
      if (revision !== this.revision || saved.ticket.marker !== (localStorage.getItem(key) || '')) {
        throw new BrowserSessionError(409, 'superseded')
      }
      const { tab, iss, state } = saved.ticket
      const result = await send(prefix.slice(0, -3), 'sso/complete', tab, { code: saved.code, iss, state })
      if (revision !== this.revision) throw new BrowserSessionError(409, 'superseded')
      if (result?.status === 'PENDING' && Object.keys(result).length === 1) return null
      const active = grant(result)
      write({ sid: browserSid(active.access_token) })
      return active
    })
  }


  login(userName: string, password: string): Promise<BrowserGrant> {
    const revision = ++this.revision
    return exclusive(this.base, async prefix => {
      const result = grant(await send(prefix, 'login', randomId(), { user_name: userName, password }))
      if (this.revision !== revision) throw new BrowserSessionError(409, 'superseded')
      write({ sid: browserSid(result.access_token) })
      return result
    })
  }

  refresh(access: string): Promise<BrowserGrant> {
    const sid = browserSid(access)
    const pending = this.pending.get(sid)
    if (pending) return pending
    const revision = this.revision
    const job = exclusive(this.base, async prefix => {
      const current = marker(sid)
      if (this.revision !== revision) throw new BrowserSessionError(409, 'superseded')
      const now = Date.now()
      const reuse = !!current.request && /^[a-f0-9]{32}$/.test(current.request)
        && !!current.until && current.until > now && current.until <= now + 15000
      const request = reuse ? current.request! : randomId()
      const until = reuse ? current.until! : now + 15000
      write({ sid, request, until })
      let data: any
      try {
        data = await send(prefix, 'refresh', request, {}, sid)
      } catch (error) {
        if (!(error instanceof BrowserSessionError) || error.code !== 'transport_failed'
            || Date.now() >= until || revision !== this.revision) throw error
        marker(sid)
        data = await send(prefix, 'refresh', request, {}, sid)
      }
      marker(sid)
      if (revision !== this.revision) throw new BrowserSessionError(409, 'superseded')
      return grant(data, sid)
    }).finally(() => this.pending.delete(sid))
    this.pending.set(sid, job)
    return job
  }

  logoutSso(access: string): Promise<'NOTIFIED' | 'LOCAL_ONLY'> {
    const revision = ++this.revision
    const sid = browserSid(access)
    return exclusive(this.base, async prefix => {
      marker(sid)
      if (revision !== this.revision) throw new BrowserSessionError(409, 'superseded')
      const result = await send(prefix.slice(0, -3), 'sso/logout', randomId(), {}, sid)
      if (!result || (result.status !== 'NOTIFIED' && result.status !== 'LOCAL_ONLY')
          || Object.keys(result).length !== 1) throw new BrowserSessionError(0, 'invalid_response')
      marker(sid)
      write({ sid: '' })
      return result.status
    })
  }

  logout(access: string): Promise<void> {
    ++this.revision
    const sid = browserSid(access)
    return exclusive(this.base, async prefix => {
      marker(sid)
      write({ sid: '' })
      if (await send(prefix, 'logout', randomId(), {}, sid) !== true) throw new BrowserSessionError(0, 'invalid_response')
    })
  }
}

export function browserSession(base: string): BrowserSession {
  const path = base.replace(/\/+$/, '')
  let client = clients.get(path)
  if (!client) {
    client = new BrowserSession(path)
    clients.set(path, client)
  }
  return client
}
