import { reactive } from 'vue'
import { browserSid, type BrowserGrant } from '../browser-session.ts'

const TOKEN_KEY = 'cayleywcs_token'
const USER_KEY = 'cayleywcs_user'
const SSO_KEY = 'cayleywcs_sso_session'

// Client-only routing and stale-response checks. Only the server can authorize a request.
function projectScope(token: string): string {
  try {
    if (!token || token.length > 8192) return ''
    const parts = token.split('.')
    if (parts.length !== 3 || !parts[2]) return ''
    const decode = (part: string) => JSON.parse(atob(part.replace(/-/g, '+').replace(/_/g, '/')))
    const { alg, typ, kid } = decode(parts[0])
    const { sub, user_id, tenant_id, sid, iss, aud, token_use, jti } = decode(parts[1])
    if (typ !== 'JWT' || !Number.isSafeInteger(tenant_id) || tenant_id <= 0) return ''
    if (sid === undefined) {
      // The earliest WCS access tokens had only a numeric subject and no session claims.
      if (alg !== 'HS256' || [iss, aud, token_use, jti].some(value => value !== undefined)) return ''
    } else if (typeof sid !== 'string' || !/^(?:b2[.][A-Za-z0-9_-]{43}|[A-Za-z0-9_-]{64})$/.test(sid)
        || iss !== 'cayley-wcs' || aud !== 'wcs-admin' || token_use !== 'access') return ''

    if (alg === 'RS256') {
      if (typeof kid !== 'string' || !/^wcs-[A-Za-z0-9][A-Za-z0-9_-]{0,59}$/.test(kid)
          || !Number.isSafeInteger(user_id) || user_id <= 0 || sub !== String(user_id)) return ''
      return `${tenant_id}:${user_id}`
    }
    if (alg !== 'HS256' || kid !== undefined || user_id !== undefined || !Number.isSafeInteger(sub) || sub <= 0) return ''
    return `${tenant_id}:${sub}`
  } catch { return '' }
}

export function sameSession(first: string, second: string): boolean {
  if (first === second) return true
  const sid = browserSid(first)
  if (!sid || sid !== browserSid(second)) return false
  const scope = projectScope(first)
  return !!scope && scope === projectScope(second)
}

export const auth = reactive({
  notice: '',
  ssoLogoutWarning: false,
  revision: 0,
  token: localStorage.getItem(TOKEN_KEY) || '',
  userName: localStorage.getItem(USER_KEY) || '',

  ssoSid: localStorage.getItem(SSO_KEY) || '',

  // Visibility only. The server checks the current grant and its server-side identity source.
  get isSso(): boolean {
    return !!this.ssoSid && this.ssoSid === browserSid(this.token) && !!projectScope(this.token)
  },

  get isAuthed(): boolean {
    return !!this.token
  },

  // This is a visibility hint. The backend rechecks the live session and local role for every decision.
  get managementAdmin(): boolean {
    if (!projectScope(this.token)) return false
    try {
      const claim = JSON.parse(atob(this.token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')))
      return !!claim.sid && claim.user_role === 'admin'
    } catch { return false }
  },

  // Used only to segregate local browser file records. The server authorizes every API request.
  get localProjectScope(): string {
    return projectScope(this.token)
  },

  storedToken() {
    return localStorage.getItem(TOKEN_KEY) || ''
  },

  syncStorage() {
    const stored = this.storedToken()
    if (!this.token || stored === this.token) return
    if (sameSession(this.token, stored)) {
      this.ssoSid = localStorage.getItem(SSO_KEY) || ''
      this.token = stored
    }
    else this.logout()
  },

  setSession(token: string, userName: string, sso = false) {
    this.ssoSid = sso ? browserSid(token) : ''
    if (this.ssoSid) localStorage.setItem(SSO_KEY, this.ssoSid)
    else localStorage.removeItem(SSO_KEY)
    localStorage.setItem(USER_KEY, userName)
    localStorage.setItem(TOKEN_KEY, token)
    this.revision++
    this.notice = ''
    this.ssoLogoutWarning = false
    this.token = token
    this.userName = userName
  },

  setSsoSession(grant: BrowserGrant) {
    if (grant.session_version !== 2 || !browserSid(grant.access_token) || !grant.user_name
        || !Number.isSafeInteger(grant.tenant_id) || !Number.isSafeInteger(grant.user_id)
        || projectScope(grant.access_token) !== `${grant.tenant_id}:${grant.user_id}`) {
      throw Object.assign(new Error('统一登录返回的账号信息不一致，请重新登录（WCS_SSO_IDENTITY）'), { code: 'WCS_SSO_IDENTITY' })
    }
    this.setSession(grant.access_token, grant.user_name, true)
  },

  onAuthFailure(status: number, authorization?: string) {
    if (status !== 401 || !this.token || authorization !== `Bearer ${this.token}`) return
    this.syncStorage()
    if (this.token && authorization === `Bearer ${this.token}`) this.logout()
  },

  logout() {
    this.revision++
    this.notice = ''
    // A second tab might already have logged in as a different user.
    if (localStorage.getItem(TOKEN_KEY) === this.token) {
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(USER_KEY)
      localStorage.removeItem(SSO_KEY)
    }
    this.ssoSid = ''
    this.token = ''
    this.userName = ''
    if (location.hash !== '#/login') {
      location.hash = '#/login'
    }
  },
})

if (typeof window !== 'undefined') {
  window.addEventListener('storage', event => {
    if (event.key === TOKEN_KEY || event.key === null) auth.syncStorage()
  })
}
