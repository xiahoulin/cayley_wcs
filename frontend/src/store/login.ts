import { reactive } from 'vue'

type LoginOptions = { mode: 'LOCAL' | 'HYBRID' | 'SSO_ONLY'; local: boolean; sso: boolean }
type Phase = 'idle' | 'options' | 'password' | 'redirect' | 'callback'
type LoginApi = {
  loginOptions(): Promise<LoginOptions>
  login(userName: string, password: string): Promise<void>
  startSso(): Promise<void>
  completeSso(): Promise<boolean>
}

function message(failure: unknown, password = false) {
  const error = failure as { status?: number; code?: string | number; response?: { status?: number } } | null
  const status = error?.response?.status ?? error?.status ?? error?.code
  // Identity providers may return credentials or private account details in their message.
  if (error?.code === 'WCS_LOGIN_PROTOCOL') return '登录协议不匹配，请联系管理员（WCS_LOGIN_PROTOCOL）'
  if (error?.code === 'WCS_SSO_IDENTITY') return '统一登录返回的账号信息不一致，请重新登录（WCS_SSO_IDENTITY）'
  if (error?.code === 'browser_unsupported') return '请使用支持安全会话的浏览器，通过本站 HTTPS 入口登录（WCS_BROWSER_UNSUPPORTED）'
  if (status === 403) return '当前登录方式或账号未获授权，请联系管理员（WCS_LOGIN_FORBIDDEN）'
  if (status === 409) return '登录状态已变更，请重新登录（WCS_LOGIN_CHANGED）'
  if (status === 503) return '登录服务暂不可用，请稍后重试（WCS_LOGIN_UNAVAILABLE）'
  if (['ERR_NETWORK', 'transport_failed', 'ECONNABORTED', 'ETIMEDOUT'].includes(String(error?.code)))
    return '登录请求未完成，请检查网络和登录服务（WCS_LOGIN_CONNECTION）'
  if (password) return '登录失败，请核对账号和密码后重试（WCS_LOGIN_FAILED）'
  return '统一登录未完成，请重新发起登录（WCS_SSO_INCOMPLETE）'
}

/** One flow per mounted login page. Only an explicit action starts an interactive login. */
export function createLoginFlow(api: LoginApi, onSuccess: () => void) {
  const state = reactive({
    options: null as LoginOptions | null,
    phase: 'idle' as Phase,
    pending: false,
    optionsFailed: false,
    error: '',
  })

  async function loadOptions() {
    if (state.phase !== 'idle') return
    state.phase = 'options'
    state.options = null
    state.optionsFailed = false
    try {
      const options = await api.loginOptions()
      if (!['LOCAL', 'HYBRID', 'SSO_ONLY'].includes(options.mode)
          || options.local !== (options.mode !== 'SSO_ONLY') || options.sso !== (options.mode !== 'LOCAL')) {
        throw new Error('Invalid login policy')
      }
      state.options = options
    } catch {
      state.optionsFailed = true
    } finally {
      state.phase = 'idle'
    }
  }

  let initialized = false
  async function initialize(callback: boolean) {
    if (initialized) return
    initialized = true
    if (callback) {
      state.phase = 'callback'
      try {
        if (await api.completeSso()) {
          onSuccess()
          return
        }
        state.pending = true
      } catch (error) {
        state.error = message(error)
      } finally {
        state.phase = 'idle'
      }
    }
    await loadOptions()
  }

  async function password(userName: string, secret: string) {
    if (!state.options?.local || state.phase !== 'idle') return
    state.error = ''
    state.phase = 'password'
    try {
      await api.login(userName, secret)
      onSuccess()
    } catch (error) {
      state.error = message(error, true)
    } finally {
      state.phase = 'idle'
    }
  }

  async function start() {
    if (!state.options?.sso || state.phase !== 'idle') return
    state.error = ''
    state.phase = 'redirect'
    try {
      await api.startSso()
    } catch (error) {
      state.error = message(error)
    } finally {
      state.phase = 'idle'
    }
  }

  return { state, initialize, loadOptions, password, start }
}
