import { reactive } from 'vue'

type Status = 'PENDING' | 'BOUND' | 'DISABLED'
type Action = 'bind' | 'disable'
export interface SsoMember {
  id: number
  version: number
  status: Status
  user_id: number | null
  issuer: string
  subject: string
  username: string
}
type Decision = {
  row: SsoMember
  action: Action
  label: string
  target: number | null
}

export const memberStatus = { PENDING: '待审批', BOUND: '已绑定', DISABLED: '已停用' } as const

// Presentation only. The server checks the live grant, tenant, current role and membership version.
export function trustedSite(head: ParentNode, page: string, base: string) {
  if (!head.querySelector('meta[name="cayley-sso-management"][content="enabled"]')) return false
  try {
    const here = new URL(page)
    const api = new URL(base, here)
    return here.protocol === 'https:' && here.origin === api.origin && !api.username && !api.password
  } catch { return false }
}

function positive(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0
}

export function userId(value?: string) {
  if (!value || !/^[1-9][0-9]{0,15}$/.test(value)) return null
  const id = Number(value)
  return positive(id) ? id : null
}

function valid(row: SsoMember) {
  return row && positive(row.id) && positive(row.version) && Object.hasOwn(memberStatus, row.status)
    && (row.status === 'BOUND' ? positive(row.user_id) : row.user_id === null)
    && typeof row.issuer === 'string' && !!row.issuer && typeof row.subject === 'string' && !!row.subject
    && typeof row.username === 'string'
}

function statusOf(error: unknown) {
  const e = error as { code?: unknown; response?: { status?: number } }
  return e?.response?.status ?? e?.code
}

type Request = (url: string, data: object) => Promise<unknown>
export function createMembers(post: Request, allowed: () => boolean) {
  const state = reactive({
    open: false, busy: false, notice: '', error: '',
    rows: [] as SsoMember[], ids: {} as Record<number, string>,
    decision: null as Decision | null,
  })
  let generation = 0

  function close() {
    generation++
    Object.assign(state, { open: false, busy: false, notice: '', error: '', rows: [], ids: {}, decision: null })
  }

  function current(run: number) {
    if (generation !== run || !state.open) return false
    if (allowed()) return true
    close()
    return false
  }

  async function load(run: number) {
    state.ids = {}
    state.rows = []
    try {
      const rows = await post('/auth/sso/members', {})
      if (!current(run)) return
      if (!Array.isArray(rows) || !rows.every(valid) || new Set(rows.map(row => row.id)).size !== rows.length) {
        throw new Error('invalid_member_list')
      }
      state.rows = rows
    } catch (error) {
      if (!current(run)) return
      state.error = statusOf(error) === 403 ? '当前账号没有管理此站点的权限，请联系管理员（WCS_MEMBERS_FORBIDDEN）' : '无法获取成员列表，请稍后刷新（WCS_MEMBERS_UNAVAILABLE）'
    } finally {
      if (generation === run) state.busy = false
    }
  }

  async function open() {
    if (state.busy || state.decision || !allowed()) return
    close()
    state.open = state.busy = true
    await load(generation)
  }

  function review(row: SsoMember, action: Action) {
    if (!current(generation) || state.busy || state.decision || !state.rows.includes(row)) return
    const bind = action === 'bind'
    if (bind && row.status === 'BOUND' || !bind && row.status === 'DISABLED') return
    const target = bind ? userId(state.ids[row.id]) : row.user_id
    if (bind && !target) return
    state.notice = state.error = ''
    const label = bind ? (row.status === 'DISABLED' ? '重新授权' : '绑定')
      : (row.status === 'PENDING' ? '拒绝申请' : '停用')
    state.decision = { row: { ...row }, action, label, target }
  }

  async function confirm() {
    const run = generation
    if (!current(run) || state.busy || !state.decision) return
    const { row, action, label, target } = state.decision
    const data = { id: row.id, version: row.version }
    state.busy = true
    state.decision = null
    try {
      if (action === 'bind') await post('/auth/sso/bind', { ...data, user_id: target })
      else await post('/auth/sso/disable', data)
      if (!current(run)) return
      state.notice = '成员 ' + row.id + ' 已完成' + label + '。'
    } catch (error) {
      if (!current(run)) return
      const code = statusOf(error)
      if (code === 401 || code === 403) {
        state.rows = []
        state.ids = {}
        state.error = '没有操作权限，请核实当前登录和管理员权限（WCS_MEMBER_FORBIDDEN）'
        state.busy = false
        return
      }
      state.error = code === 409 ? '成员已变更或目标账号不可用，请重新核对后再操作（WCS_MEMBER_CONFLICT）'
        : '无法确认操作结果，请核对最新状态，切勿重复提交（WCS_MEMBER_RESULT_UNKNOWN）'
    }
    // Refresh state after a decision or a lost reply. Never replay a write.
    await load(run)
  }

  return { state, open, close, review, confirm }
}
