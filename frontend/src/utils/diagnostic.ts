export interface Diagnostic {
  code?: string | number
  reason?: string
  suggestion?: string
}

export interface RmDiagnostic extends Diagnostic {
  source?: string
  message?: string
  sent?: boolean
  original_code?: string | number
  original_message?: string
  original_source?: string
}

// Only display named scalar fields. Never stringify response bodies, transport errors or request headers.
export function displayText(value: unknown): string {
  if (typeof value !== 'string') return ''
  const text = value.trim().replace(/\s+/g, ' ')
  if (/(?:authorization|cookie|token|secret|(?:app|api)[_-]?key|password|passwd|permit|密钥|口令|密码)\s*["']?\s*[:=：]|\bbearer\s+\S+|\beyJ[\w-]+\.[\w-]+\.[\w-]+|:\/\/[^/\s]+@/i.test(text)) return ''
  if (/^\{|^\[\s*(?:\{|")|<\/?[a-z][^>]*>|jdbc:|Exception:|(?:select|insert|delete|update)\b.{1,100}\b(?:from|into|set)\b/i.test(text)) return ''
  return text.length > 240 ? text.slice(0, 240) + '…' : text
}

export function displayCode(value: unknown): string {
  if (typeof value === 'number' && Number.isSafeInteger(value)) return String(value)
  return typeof value === 'string' && /^[A-Za-z0-9_.-]{1,96}$/.test(value) && displayText(value) ? value : ''
}

export function explain(reason: string, suggestion = '') {
  if (!suggestion || reason.includes(suggestion)) return reason
  return reason + (/[。！？.!?]$/.test(reason) ? '' : '。') + suggestion
}

export function localIssue(code: string, reason: string, suggestion = '') {
  return `${explain(reason, suggestion)}（WCS_UI_${code}）`
}

export function formError(error: unknown, code: string, suggestion: string) {
  if (error instanceof SyntaxError) return localIssue('JSON_INVALID', 'JSON 格式错误，请核对引号、逗号和括号')
  const message = error instanceof Error ? error.message : ''
  if (message.includes('（WCS_') || (error instanceof Error && ['ApiError', 'AxiosError', 'BrowserSessionError'].includes(error.name))) return message
  if (error instanceof DOMException) {
    if (error.name === 'NotAllowedError') return localIssue('FILE_PERMISSION', '缺少本机文件权限，请核对浏览器目录授权')
    if (error.name === 'QuotaExceededError') return localIssue('STORAGE_FULL', '本机存储空间不足，请检查磁盘和浏览器存储配额')
  }
  const reason = displayText(message)
  return localIssue(code, reason || '操作未完成', reason.includes('请') ? '' : suggestion)
}

const httpErrors: Record<number, [string, string]> = {
  400: ['请求格式错误', '请核对必填项和参数类型'],
  401: ['登录凭据无效', '请核对当前登录状态'],
  403: ['操作未获授权', '请核对当前账号与应用权限'],
  404: ['找不到请求的资源', '请刷新列表，核对资源是否已移除'],
  409: ['当前状态不允许此操作', '请先核对最新状态和操作记录'],
  413: ['提交内容过大', '请核对文件大小和服务端上传限制'],
  422: ['请求参数不符合要求', '请核对输入格式和取值范围'],
  429: ['请求过于频繁', '请稍后查看原请求的处理结果'],
  500: ['服务处理异常', '请联系管理员核对服务日志和原请求结果'],
  502: ['网关未收到有效响应', '请检查后端连接，核对原请求结果'],
  503: ['服务暂不可用', '请检查服务状态，核对原请求结果'],
  504: ['网关等待响应超时', '请核对原请求结果，禁止重发设备动作'],
  4223: ['参数不符合要求', '请核对协议和输入参数'],
}

export function apiFailure(payload: { code?: unknown; errorMessage?: unknown; diagnostic?: Diagnostic; data?: unknown } | null, status?: number) {
  const data = payload?.data
  const rm = data && typeof data === 'object' && 'rmError' in data && data.rmError && typeof data.rmError === 'object'
    ? data.rmError as RmDiagnostic : undefined
  const rmCode = displayCode(rm?.code)
  const source = displayCode(rm?.source) || 'rm'
  const apiCode = displayCode(payload?.code)
  const specific = displayCode(payload?.diagnostic?.code)
  const info = httpErrors[Number(apiCode)] ?? httpErrors[status ?? 0]
  const reason = displayText(rm?.reason) || displayText(payload?.diagnostic?.reason) || displayText(rm?.message)
    || displayText(payload?.errorMessage) || info?.[0] || '请求未完成'
  const suggestion = displayText(rm?.suggestion) || displayText(payload?.diagnostic?.suggestion)
    || (reason.includes('请') ? '' : info?.[1] || '请核对操作记录和服务日志')
  let text = explain(reason, suggestion)
  if ([specific, rmCode].includes('PROTOCOL_EXCEPTION_TIMEOUT') && !text.includes('重发') && !text.includes('补发'))
    text = explain(text, '请按原请求号核对设备状态，确认结果前勿手动补发')
  const codes = [rmCode && source + ' · ' + rmCode, specific !== rmCode && specific,
    apiCode !== specific && apiCode !== rmCode && apiCode, status && String(status) !== apiCode && 'HTTP ' + status].filter(Boolean)
  const originalCode = displayCode(rm?.original_code)
  const originalSource = displayCode(rm?.original_source)
  const originalMessage = displayText(rm?.original_message) || displayText(rm?.message)
  const original = [originalSource, originalCode, originalMessage && !text.includes(originalMessage) ? originalMessage : ''].filter(Boolean)
  return `${text}（${codes.join(' · ') || 'WCS_RESPONSE_INVALID'}）` + (original.length ? ' 原始反馈 ' + original.join(' · ') : '')
}

export function transportFailure(code: unknown) {
  if (code === 'ETIMEDOUT' || code === 'ECONNABORTED')
    return '请求超时，请核对网络和原操作结果，禁止重发设备动作（WCS_REQUEST_TIMEOUT）'
  return '未收到服务响应，请检查网络和服务连接，核对原操作结果，禁止重发设备动作（WCS_NETWORK_ERROR）'
}
