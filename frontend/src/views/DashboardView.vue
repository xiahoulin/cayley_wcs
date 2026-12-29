<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  connectionStatus, alarmActive,
  monitorWsTicket, type ConnectionSnapshot, type SlotUsage, type Alarm,
} from '../api/wcs'
import {ApiError,post} from '../api/client'
import { monitorConnector } from '../api/monitorSocket'
import {terminal,type Run} from '../program/model'
import {navigationLabel,runNotice} from '../program/recovery'
import { auth } from '../store/auth'
import { dashboardDevices, saveDashboardSelection, type DashboardDevice } from '../api/dashboard'
import DesignIcon from '../components/DesignIcon.vue'
import DashboardDeviceCard from '../components/DashboardDeviceCard.vue'
import { pointDisplayName } from '../utils/pointLabels'

const conns = ref<ConnectionSnapshot[]>([])
const slots = ref<SlotUsage>({ max: 0, used: 0 })
const alarms = ref<Alarm[]>([])
const programRuns = ref<Run[]>([])
const devices = ref<DashboardDevice[]>([]), deviceError = ref(''), devicesFetchedAt = ref(Date.now()), clockNow = ref(Date.now())
const editing = ref<DashboardDevice>(), selectedFields = ref<string[]>([]), saving = ref(false), editError = ref('')
let devicesPending = false, devicesVersion = 0
const wsConnected = ref(false)
const monitorError = ref('')
const disconnected = '实时监控已断开，正在轮询。请核对网络和监控服务（WCS_MONITOR_DISCONNECTED）'
const openMonitor = monitorConnector(import.meta.env.VITE_BASE_API, import.meta.env.VITE_WCS_MONITOR_PATH)
let timer: number | undefined
let reconnectTimer: number | undefined
let ws: WebSocket | undefined
let stopped = false
let connecting = false
let epoch = 0
let frameVersion = 0
let lastFrameAt = 0
let wsOpenedAt = 0
let lastCalibrationAt = 0
let reconnectAttempts = 0
let connectionsPending = false
let alarmsPending = false
let programsPending = false
const requests = new Set<AbortController>()
const FRAME_STALE_MS = 5000
const WS_RECONNECT_SILENCE_MS = 12_000
const FRAME_CLOCK_SKEW_MS = 30_000
const REST_CALIBRATION_MS = 30_000

const programNames = ref<Record<string,string>>({})
const normalCommunicationCount = computed(() => conns.value.filter((c) => c.state === 'RUNNING').length)
const runningPrograms = computed(() => programRuns.value.filter((c) => !terminal(c.state)))
function programSummary(run: Run) {
  const {text,codes}=runNotice(run)
  return (text || '准备中') + (codes ? `（${codes}）` : '')
}

function levelClass(l: string) {
  return l === 'warn' ? 'warn' : l === 'info' ? 'muted' : 'err'
}
function programStateClass(s: string) {
  if (s === 'completed') return 'ok'
  if (s === 'failed') return 'err'
  if (s === 'running' || s === 'pause_unconfirmed') return 'warn'
  return 'muted'
}

function wsHealthy() {
  return ws?.readyState === WebSocket.OPEN && lastFrameAt > 0
    && performance.now() - lastFrameAt <= FRAME_STALE_MS
}

async function request<T>(call: (signal: AbortSignal) => Promise<T>): Promise<T> {
  const controller = new AbortController()
  requests.add(controller)
  try {
    return await call(controller.signal)
  } finally {
    requests.delete(controller)
  }
}

async function loadDevices(force = false) {
  if (devicesPending && !force) return
  const version = ++devicesVersion
  devicesPending = true
  try {
    const states = await request(dashboardDevices)
    if (stopped || version !== devicesVersion) return
    devices.value = [...states].sort((a,b) => a.appId - b.appId); devicesFetchedAt.value = Date.now(); deviceError.value = ''
  } catch (e) { if (!stopped && version === devicesVersion) deviceError.value = e instanceof Error ? e.message : '点位状态更新失败' }
  finally { if (version === devicesVersion) devicesPending = false }
}
function editDisplay(device: DashboardDevice) {
  editing.value = device; selectedFields.value = [...device.selectedFields]; editError.value = ''
}
function closeEditor() { if (!saving.value) editing.value = undefined }
async function saveDisplay() {
  if (!editing.value || saving.value) return
  saving.value = true; editError.value = ''
  try {
    await saveDashboardSelection(editing.value.appId, editing.value.protocolId, selectedFields.value)
    if (stopped) return
    editing.value = undefined
    await loadDevices(true)
  } catch (e) { editError.value = e instanceof Error ? e.message : '保存失败' }
  finally { saving.value = false }
}

async function loadConnections() {
  if (connectionsPending) return
  connectionsPending = true
  const requestEpoch = epoch
  const requestFrameVersion = frameVersion
  try {
    const st = await request(connectionStatus)
    if (stopped || requestEpoch !== epoch || requestFrameVersion !== frameVersion) return
    conns.value = st.connections
    slots.value = st.slots
  } catch { /* ignore transient */ }
  finally { connectionsPending = false }
}

async function loadAlarms() {
  if (alarmsPending) return
  alarmsPending = true
  const requestEpoch = epoch
  const requestFrameVersion = frameVersion
  try {
    const rows = await request(alarmActive)
    if (stopped || requestEpoch !== epoch || requestFrameVersion !== frameVersion) return
    alarms.value = rows
  } catch { /* ignore transient */ }
  finally { alarmsPending = false }
}

async function loadPrograms() {
  if (programsPending) return
  programsPending = true
  try {
    const rows = await request((signal) => post<Run[]>('/program/runs',{},signal))
    if (!stopped) programRuns.value = rows
  } catch { /* ignore transient */ }
  finally { programsPending = false }
}

function refresh() {
  clockNow.value = Date.now()
  wsConnected.value = wsHealthy()
  const now = performance.now()
  if (ws?.readyState === WebSocket.OPEN && now - Math.max(lastFrameAt, wsOpenedAt) > WS_RECONNECT_SILENCE_MS) {
    ws.close()
  }
  if (!wsConnected.value || now - lastCalibrationAt >= REST_CALIBRATION_MS) {
    if (wsConnected.value) lastCalibrationAt = now
    void loadConnections()
    void loadAlarms()
  }
  void loadPrograms()
  void loadDevices()
}

interface MonitorFrame {
  type: 'monitor'
  seq: number
  ts: number
  connections: ConnectionSnapshot[]
  slots: SlotUsage
  alarms: Alarm[]
}

function validFrame(value: unknown): value is MonitorFrame {
  if (!value || typeof value !== 'object') return false
  const frame = value as Partial<MonitorFrame>
  const now = Date.now()
  return frame.type === 'monitor' && Number.isSafeInteger(frame.seq) && (frame.seq ?? -1) >= 0
    && typeof frame.ts === 'number' && Math.abs(now - frame.ts) <= FRAME_CLOCK_SKEW_MS
    && Array.isArray(frame.connections) && Array.isArray(frame.alarms)
    && !!frame.slots && typeof frame.slots.max === 'number' && typeof frame.slots.used === 'number'
}

function scheduleReconnect() {
  if (stopped || reconnectTimer !== undefined || !auth.token) return
  const delay = Math.min(30_000, 1000 * (2 ** Math.min(reconnectAttempts++, 5)))
  reconnectTimer = window.setTimeout(() => {
    reconnectTimer = undefined
    void connectWs()
  }, delay)
}

async function connectWs() {
  if (!openMonitor || stopped || connecting || ws?.readyState === WebSocket.OPEN
    || ws?.readyState === WebSocket.CONNECTING || !auth.token) return
  connecting = true
  const session = ++epoch
  lastFrameAt = 0
  wsOpenedAt = 0
  wsConnected.value = false
  try {
    const socket = await openMonitor(() => request(monitorWsTicket), () => !stopped && session === epoch)
    if (!socket) return
    if (stopped || session !== epoch) { socket.close(); return }
    ws = socket
    let lastSeq = -1
    socket.onopen = () => {
      if (ws === socket && epoch === session) {
        wsOpenedAt = performance.now()
        reconnectAttempts = 0
      }
    }
    socket.onclose = () => {
      if (ws !== socket || epoch !== session || stopped) return
      ws = undefined
      wsConnected.value = false
      monitorError.value = disconnected
      scheduleReconnect()
    }
    socket.onerror = () => {
      if (ws !== socket || epoch !== session || stopped) return
      wsConnected.value = false
      socket.close()
      scheduleReconnect()
    }
    socket.onmessage = (ev) => {
      if (ws !== socket || epoch !== session || stopped) return
      try {
        const msg: unknown = JSON.parse(ev.data)
        if (!validFrame(msg) || msg.seq <= lastSeq) return
        lastSeq = msg.seq
        frameVersion++
        lastFrameAt = performance.now()
        wsConnected.value = true
        monitorError.value = ''
        conns.value = msg.connections
        slots.value = msg.slots
        alarms.value = msg.alarms
      } catch { /* ignore */ }
    }
  } catch (error) {
    if (stopped || session !== epoch) return
    monitorError.value = error instanceof ApiError || (error instanceof Error && /（WCS_MONITOR_(TICKET|CONNECT)）$/.test(error.message))
      ? error.message : disconnected
    scheduleReconnect()
  }
  finally { connecting = false }
}

onMounted(() => {
  void post<{id:string;name:string}[]>('/program/list').then(ps=>{programNames.value=Object.fromEntries(ps.map(p=>[p.id,p.name]))}).catch(()=>{})
  refresh()
  timer = window.setInterval(refresh, 2000)
  void connectWs()
})
onUnmounted(() => {
  stopped = true
  epoch++
  if (timer) clearInterval(timer)
  if (reconnectTimer !== undefined) clearTimeout(reconnectTimer)
  for (const controller of requests) controller.abort()
  ws?.close()
})
</script>

<template>
  <div>
    <div class="dashboard-live"><span :class="['live-dot',wsConnected?'online':'']"></span><span>{{wsConnected?'实时数据已连接':'状态轮询中'}}</span><span class="spacer"/><span>连接槽 {{slots.used}} / {{slots.max}}</span></div>
    <p v-if="!openMonitor" class="tag err" role="alert">监控连接配置无效，请核对站点地址和监控路径（WCS_MONITOR_CONFIG）</p>
    <p v-else-if="monitorError" class="tag err" role="alert">{{monitorError}}</p>
    <div class="cards">
      <div class="panel stat"><div class="stat-label">设备应用<DesignIcon name="dashboard/imgFrame14" /></div><div class="n">{{devices.length||conns.length}}</div></div>
      <div class="panel stat"><div class="stat-label">通信正常<DesignIcon name="dashboard/imgFrame15" /></div><div class="n" style="color:var(--ok)">{{normalCommunicationCount}}</div></div>
      <div class="panel stat"><div class="stat-label">进行中任务<DesignIcon name="dashboard/imgFrame16" /></div><div class="n" style="color:var(--primary-text)">{{runningPrograms.length}} / 10</div></div>
      <div class="panel stat"><div class="stat-label">活动报警<DesignIcon name="dashboard/imgFrame17" /></div><div class="n" :style="{color:alarms.length?'var(--err)':'var(--text)'}">{{alarms.length}}</div></div>
    </div>
    <div class="layout">
      <div class="devices">
        <p v-if="deviceError" class="tag err device-error" role="alert">{{ deviceError }}</p>
        <DashboardDeviceCard v-for="device in devices" :key="device.appId" :device="device" :fetched-at="devicesFetchedAt" :now="clockNow" @edit="editDisplay" />
        <div v-if="!devices.length" class="panel" style="padding:24px;color:var(--muted)">{{ conns.length ? '正在加载应用点位…' : '暂无连接。请到「连接监控」建立连接。' }}</div>
      </div>

      <div class="side-col">
        <div class="panel alarms">
          <div class="alarm-head">活动报警</div>
          <div v-for="a in alarms" :key="a.id" class="alarm-row">
            <span :class="['tag', levelClass(a.level)]">{{ a.level }}</span>
            <div class="alarm-msg">
              <div>{{ a.message }}</div>
              <small class="muted">应用#{{ a.app_id }} · 码{{ a.fault_code }}</small>
            </div>
          </div>
          <div v-if="!alarms.length" class="alarm-empty"><DesignIcon name="dashboard/imgFrame21" /><strong>当前无活动报警</strong><p>收到设备故障后在此显示，并同步实际作业状态。</p></div><div class="summary-action"><RouterLink to="/alarm" class="summary-link">查看报警</RouterLink></div>
        </div>

        <div class="panel alarms">
          <div class="alarm-head">进行中程序任务</div>
          <div v-for="c in runningPrograms" :key="c.id" class="alarm-row">
            <span :class="['tag', programStateClass(c.state)]">{{ navigationLabel(c) || {running:'运行中',waiting_navigation:'等待导航到站',waiting_application:'等待应用',waiting_recovery:'等待异常恢复',paused:'已暂停',pausing:'正在暂停',pause_unconfirmed:'暂停状态待确认',resuming:'正在恢复',stopping:'正在停止'}[c.state]||c.state }}</span>
            <div class="alarm-msg">
              <div>{{programNames[c.program_id]||c.program_id}}</div>
              <small class="muted">{{programSummary(c)}}</small><RouterLink :to="{path:'/task',query:{programId:c.program_id}}" class="summary-link">定位当前步骤</RouterLink>
            </div>
          </div>
          <div v-if="!runningPrograms.length" style="padding:16px;color:var(--muted)">无进行中程序任务</div>
        </div>
      </div>
    </div>
    <div v-if="editing" class="modal-mask" @click.self="closeEditor" @keydown.esc.stop="closeEditor">
      <form v-modal class="panel modal display-editor" role="dialog" aria-modal="true" aria-label="看板展示编辑" @submit.prevent="saveDisplay">
        <div class="toolbar"><h3>看板展示编辑</h3><span class="spacer"></span><button type="button" :disabled="saving" @click="closeEditor">关闭</button></div>
        <p class="editor-app">{{ editing.appName }}</p><p class="editor-hint">勾选需要展示的点位，每行显示两个；内容超出后可在应用看板内滚动。</p>
        <div class="toolbar"><span>已选择 {{ selectedFields.length }} 项</span><span class="spacer"></span><button type="button" :disabled="saving" @click="selectedFields = editing.points.filter(p=>p.collected!==false).map(p => p.key || p.field)">全选</button><button type="button" :disabled="saving" @click="selectedFields = []">清空</button></div>
        <div class="point-choices"><label v-for="p in editing.points.filter(p=>p.collected!==false)" :key="p.key || p.field"><input v-model="selectedFields" type="checkbox" :value="p.key || p.field" :disabled="saving" :aria-label="pointDisplayName(p)" /><span>{{ pointDisplayName(p) }}<small v-if="p.unit">（{{ p.unit }}）</small><small v-if="!p.readable"> · 未提供回读</small></span></label></div>
        <p v-if="editError" class="tag err" role="alert">{{ editError }}</p>
        <div class="toolbar editor-footer"><small>选择按当前账号和应用保存</small><span class="spacer"></span><button type="button" :disabled="saving" @click="closeEditor">取消</button><button class="primary" :disabled="saving" type="submit">{{ saving ? '正在保存…' : '保存展示' }}</button></div>
      </form>
    </div>
  </div>
</template>

<style scoped>
.dashboard-live{display:flex;align-items:center;gap:6px;font-size:11px;color:var(--muted);margin:-8px 0 16px}.live-dot{width:6px;height:6px;border-radius:50%;background:#94a3b8}.live-dot.online{background:var(--ok)}.stat-label{display:flex;align-items:center;justify-content:space-between;color:var(--muted);font-size:12px}.stat-label :deep(img){width:auto}.alarm-empty{display:flex;flex-direction:column;align-items:flex-start;gap:12px;padding:20px}.alarm-empty p{font-size:12px;line-height:1.8;margin:0;color:var(--muted)}.alarm-empty strong{font-size:13px;font-weight:500}.summary-action{padding:0 20px 20px}.summary-link{display:inline-flex;align-items:center;min-height:34px;padding:7px 12px;background:white;border:1px solid var(--border);border-radius:4px;font-size:12px}.alarm-msg .summary-link{margin-top:12px}

.cards { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 16px; margin-bottom: 20px; }
.stat { padding: 18px 20px; text-align: left; min-height:116px; }
.stat .n { font-size: 28px; font-weight: 700; line-height:40px; margin-top:14px; }
.stat .l { color: var(--muted); margin-top: 2px; }
.layout { display: grid; grid-template-columns: minmax(0, 2.12fr) minmax(280px,1fr); gap: 20px; }
.devices { min-width: 0; display: grid; grid-template-columns: minmax(0,1fr); gap: 16px; align-content: start; }
.device-error { grid-column: 1 / -1; margin: 0; }
.side-col { display: flex; flex-direction: column; gap: 14px; align-self: start; }
.alarms { padding: 0; }
.alarm-head { padding: 18px 20px 0; font-weight: 500; font-size:15px; }
.alarm-row { display: flex; gap: 10px; padding: 10px 14px; border-bottom: 1px solid var(--border); align-items: flex-start; }
.alarm-msg { min-width: 0; }
.muted { color: var(--muted); }
.display-editor { width: min(760px, 96vw); display: flex; flex-direction: column; overflow: hidden; }
.display-editor h3 { margin: 0; } .editor-app { margin: 0 0 6px; } .editor-hint,.editor-footer small { font-size: 12px; color: var(--muted); }
.point-choices { overflow: auto; min-height: 0; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; padding: 2px; }
.point-choices label { display: flex; gap: 8px; align-items: flex-start; padding: 10px; border: 1px solid var(--border); border-radius: 5px; font-size: 13px; }
.point-choices input { width: auto; flex-shrink: 0; margin-top: 3px; } .point-choices span { overflow-wrap: anywhere; } .point-choices small { color: var(--muted); font-size: 11px; }
.editor-footer { margin: 14px 0 0; flex-shrink: 0; } .display-editor > p,.display-editor > .toolbar { flex-shrink: 0; }
@media (max-width: 1100px) { .layout { grid-template-columns: minmax(0, 1fr); } .side-col { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 600px) { .cards { grid-template-columns: repeat(2, minmax(0, 1fr)); } .side-col,.point-choices { grid-template-columns: minmax(0, 1fr); } }
</style>
