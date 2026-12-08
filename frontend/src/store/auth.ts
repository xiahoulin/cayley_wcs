import { reactive } from 'vue'

const TOKEN_KEY = 'cayleywcs_token'
const USER_KEY = 'cayleywcs_user'

export const auth = reactive({
  token: localStorage.getItem(TOKEN_KEY) || '',
  userName: localStorage.getItem(USER_KEY) || '',

  get isAuthed(): boolean {
    return !!this.token
  },

  // Used only to segregate local browser file records. The server authorizes every API request.
  get localProjectScope(): string {
    try {
      const payload = this.token.split('.')[1]
      if (!payload) return ''
      const { tenant_id, sub } = JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/')))
      return [tenant_id, sub].every(id => Number.isSafeInteger(id) && id > 0) ? `${tenant_id}:${sub}` : ''
    } catch { return '' }
  },

  setSession(token: string, userName: string) {
    this.token = token
    this.userName = userName
    localStorage.setItem(TOKEN_KEY, token)
    localStorage.setItem(USER_KEY, userName)
  },

  logout() {
    this.token = ''
    this.userName = ''
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
    if (location.hash !== '#/login') {
      location.hash = '#/login'
    }
  },
})
