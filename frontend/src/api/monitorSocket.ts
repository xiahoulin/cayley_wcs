type Ticket = { ticket: string; expiresAtMillis: number }

/** Resolve once, before obtaining a ticket. A failed upgrade never tries another path or origin. */
export function monitorConnector(apiBase?: string, configuredPath?: string) {
  const path = configuredPath || '/ws/monitor'
  const gateway = path === '/api/wcs/ws/monitor'
  if (!gateway && path !== '/ws/monitor') return null
  if (location.protocol !== 'https:' && (location.protocol !== 'http:' || gateway)) return null
  let api: URL
  try { api = new URL(apiBase || '/api', location.href) } catch { return null }
  if (api.origin !== location.origin || api.username || api.password || api.search || api.hash) return null
  if (gateway && api.pathname.replace(/\/$/, '') !== '/api/wcs') return null
  const target = new URL(path, location.origin)
  target.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
  return async (issue: () => Promise<Ticket>, current: () => boolean) => {
    const result = await issue()
    if (!current()) return
    if (typeof result?.ticket !== 'string' || !/^[A-Za-z0-9_-]{43}$/.test(result.ticket)) {
      throw new Error('监控票据无效，请核对监控服务和登录状态（WCS_MONITOR_TICKET）')
    }
    const url = new URL(target)
    url.searchParams.set('ticket', result.ticket)
    try { return new WebSocket(url.href) }
    catch { throw new Error('监控连接建立失败，请核对 WebSocket 配置（WCS_MONITOR_CONNECT）') }
  }
}
