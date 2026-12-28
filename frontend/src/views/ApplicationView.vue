<script setup lang="ts">
import { localIssue } from '../utils/diagnostic.ts'
import TableFooter from '../components/TableFooter.vue'
import ApplicationContext from '../components/ApplicationContext.vue'
import CollectionConfigPanel from '../components/CollectionConfigPanel.vue'
import H5uConnectionFields from '../components/H5uConnectionFields.vue'
import {usePagination} from '../utils/pagination'
import { confirmAction } from '../utils/confirm'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  applicationAll, applicationDetail, applicationCreate, applicationUpdate, applicationDelete, applicationResetSecret,
  protocolAll, protocolPoints, dictItems, type Application, type Protocol, type DictItem,
  applicationAdapterOptions, type ApplicationAdapterOption, type GatewayEndpoint,
} from '../api/wcs'

const rows = ref<Application[]>([])
const search=ref(''),directionFilter=ref('')
const filtered=computed(()=>rows.value.filter(a=>(!directionFilter.value||a.direction===directionFilter.value)&&(a.app_name+' '+a.app_code).toLowerCase().includes(search.value.toLowerCase())))
const {page,total,items}=usePagination(filtered)
const router = useRouter()
const route = useRoute()
const protocols = ref<Protocol[]>([])
const deviceTypes = ref<DictItem[]>([])
const adapterOptions = ref<ApplicationAdapterOption[]>([])
const error = ref('')
const editing = ref<Application | null>(null)
const editingAppName = computed(() => rows.value.find(app => app.id === editing.value?.id)?.app_name)
const collectionApp=ref<Application>()
const secret=ref('')
const secretAppName=ref('')
const connText = ref('{}')
const seerIp = ref('')
const defaultGatewayPort = 8899
const gatewayEndpoint = ref<GatewayEndpoint>()
const gatewayHost = ref('')
const gatewayPort = ref<number | string>(defaultGatewayPort)
const loadingGatewayEndpoint = ref(false)
const physicalDeviceKey=ref('')
const recoverySiteAccepted=ref(false), recoverySiteEvidence=ref('')
const h5uAdapter = 'h5u_stacker'
const h5uKeys = ['endpoint', 'opcuaSecurity', 'taskNumberEncoding', 'opcuaKeyStore',
  'opcuaKeyStorePasswordEnv', 'opcuaKeyAlias', 'opcuaApplicationUri', 'opcuaTrustDirectory']
const h5uConnection = ref<Record<string, string>>({})
function loadH5uConnection(parameters?: Record<string, unknown>) {
  h5uConnection.value = Object.fromEntries(h5uKeys.map(key => [key, String(parameters?.[key] ?? '')]))
}
const emptyRmConnection = () => ({rm_ip:'',rm_http_scheme:'http',rm_http_port:20041,rm_tcp_port:20042,client_id:'',client_secret:'',robot_id:''})
const rmConnection = ref<Record<string,any>>(emptyRmConnection())
const templateSummary = ref('')
const saving = ref(false)
const gatewayApplication = computed(() => editing.value?.device_type === 'sensor_gateway' && editing.value.adapter_type === 'dr164_sensor')
const ownedProtocols = computed(() => protocols.value.filter(p => p.app_id === editing.value?.id && !p.superseded))
const deviceTemplate = computed(() => editing.value?.device_type === 'palletizer' ? 'stacker' : editing.value?.device_type)

function deviceTypeName(code?: string) {
  if (!code) return '-'
  return deviceTypes.value.find((d) => d.item_value === code)?.item_name || code
}

function protocolName(id?: number | null) {
  return protocols.value.find((p) => p.id === id)?.protocol_name || id || '待配置'
}

function resetGatewayEndpoint() {
  gatewayEndpoint.value = undefined
  gatewayHost.value = ''
  gatewayPort.value = defaultGatewayPort
  loadingGatewayEndpoint.value = false
}

async function loadGatewayEndpoint(app: Application) {
  if (!app.id) return
  loadingGatewayEndpoint.value = true
  try {
    const detail = await applicationDetail(app.id)
    if (editing.value !== app) return
    gatewayEndpoint.value = detail.gateway_endpoint
    gatewayHost.value = detail.gateway_endpoint?.host ?? ''
    gatewayPort.value = detail.gateway_endpoint?.port ?? defaultGatewayPort
  } catch (e: any) {
    if (editing.value === app) error.value = e?.message || '读取网关地址失败'
  } finally {
    if (editing.value === app) loadingGatewayEndpoint.value = false
  }
}

async function load() {
  error.value = ''
  try {
    rows.value = await applicationAll()
    protocols.value = await protocolAll()
    deviceTypes.value = await dictItems('device_type')
    adapterOptions.value = await applicationAdapterOptions()
  } catch (e: any) {
    error.value = e?.message || '加载失败'
  }
}

function openNew() {
  editing.value = {
    app_code: '', app_name: '',
    direction: 'downstream', device_type: 'stacker', adapter_type: 'standard', heartbeat_interval_ms: 5000, enabled: true,
  }
  connText.value = '{}'
  resetGatewayEndpoint()
  seerIp.value = ''; physicalDeviceKey.value=''; recoverySiteAccepted.value=false; recoverySiteEvidence.value=''
  loadH5uConnection()
  rmConnection.value = emptyRmConnection()
  loadTemplates()
}
function openEdit(a: Application) {
  error.value = ''
  editing.value = { ...a, adapter_type: a.adapter_type || 'standard' }
  connText.value = JSON.stringify(a.conn_params ?? {}, null, 2)
  resetGatewayEndpoint()
  if (gatewayApplication.value) void loadGatewayEndpoint(editing.value)
  seerIp.value = String((a.conn_params as Record<string, unknown> | undefined)?.ip ?? '')
  const old = a.conn_params as Record<string,any> || {}
  physicalDeviceKey.value=String(old.physicalDeviceKey ?? '')
  recoverySiteAccepted.value=old.recoverySiteAccepted===true
  recoverySiteEvidence.value=String(old.recoverySiteEvidence ?? '')
  loadH5uConnection(old)
  rmConnection.value = {...emptyRmConnection(),...old}
  if (!old.rm_ip && old.rm_tcp_host) rmConnection.value.rm_ip=String(old.rm_tcp_host)
  if (!old.rm_http_port && old.rm_http_url) try { const legacy=new URL(old.rm_http_url);rmConnection.value.rm_http_scheme=legacy.protocol.slice(0,-1);rmConnection.value.rm_http_port=Number(legacy.port || (legacy.protocol==='https:'?443:80)) } catch { /* Require an explicit valid IP before saving. */ }
  loadTemplates()
}
async function loadTemplates() {
  const id = editing.value?.protocol_id
  templateSummary.value = ''
  if (!id) return
  try {
    const list = await protocolPoints(id)
    if (editing.value?.protocol_id === id) templateSummary.value = [...new Set(list.map(p => p.template_code))].join('、')
  } catch (e: any) { error.value = e?.message || '模板加载失败' }
}
function changeProtocol() {
  if (!editing.value) return

  loadTemplates()
}
async function save() {
  if (!editing.value || loadingGatewayEndpoint.value) return
  delete editing.value.gateway_endpoint
  const endpoint = gatewayEndpoint.value
  if (gatewayApplication.value && endpoint) {
    const host = gatewayHost.value.trim()
    const port = gatewayPort.value
    if (host !== endpoint.host || port !== (endpoint.port ?? defaultGatewayPort)) {
      if (!host || /[\s/]/.test(host)) { error.value = localIssue('GATEWAY_HOST', '请输入网关 IP 地址或主机名'); return }
      if (typeof port !== 'number' || !Number.isInteger(port) || port < 1 || port > 65535) {
        error.value = localIssue('GATEWAY_PORT', '请输入 1–65535 之间的 TCP 端口')
        return
      }
      editing.value.gateway_endpoint = { host, port, version: endpoint.version }
    }
  }
  try {
    editing.value.conn_params = JSON.parse(connText.value || '{}')
    if (editing.value.adapter_type === 'robot_manager') {
      const rm=rmConnection.value, ip=String(rm.rm_ip||'').trim()
      if (!/^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}$/.test(ip) || ip.split('.').some(n=>Number(n)>255) || Number(ip.split('.')[0])<1 || Number(ip.split('.')[0])>=224) { error.value=localIssue('RM_IP', '请输入RM平台的IPv4地址，不支持容器名称');return }
      editing.value.conn_params={rm_ip:ip,rm_http_scheme:rm.rm_http_scheme,rm_http_port:rm.rm_http_port,rm_tcp_port:rm.rm_tcp_port,client_id:rm.client_id,client_secret:rm.client_secret,robot_id:rm.robot_id}
    }
    if (!editing.value.conn_params || typeof editing.value.conn_params !== 'object' || Array.isArray(editing.value.conn_params)) { error.value = localIssue('CONNECTION_FORMAT', '连接参数必须为 JSON 对象'); return }
    if (editing.value.adapter_type === h5uAdapter) {
      const params = { ...(editing.value.conn_params as Record<string, unknown>) }
      for (const key of h5uKeys) {
        const value = String(h5uConnection.value[key] ?? '').trim()
        if (value) params[key] = value
        else delete params[key]
      }
      editing.value.conn_params = params
    }
    if (editing.value.adapter_type === 'seer_agv') {
      const ip = seerIp.value.trim()
      if (!/^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}$/.test(ip) || ip.split('.').some(n => Number(n) > 255) || Number(ip.split('.')[0]) < 1 || Number(ip.split('.')[0]) >= 224) {
        error.value = localIssue('AGV_IP', '请输入有效的 AGV IPv4 地址'); return
      }
      editing.value.conn_params = { ...(editing.value.conn_params as Record<string, unknown>), ip }
    }
    if(editing.value.direction==='downstream' && editing.value.adapter_type!=='robot_manager' && !gatewayApplication.value){
      const params=editing.value.conn_params as Record<string,unknown>
      if(recoverySiteAccepted.value && !recoverySiteEvidence.value.trim()){error.value=localIssue('RECOVERY_REFERENCE', '请填写现场签收记录编号');return}
      params.recoverySiteAccepted=recoverySiteAccepted.value
      params.recoverySiteEvidence=recoverySiteEvidence.value.trim()
    }
    if(['seer_agv','robot_manager'].includes(editing.value.adapter_type || '')) {
      const params=editing.value.conn_params as Record<string,unknown>
      if(physicalDeviceKey.value.trim()) params.physicalDeviceKey=physicalDeviceKey.value.trim()
      else delete params.physicalDeviceKey
    }
  } catch {
    error.value = localIssue('CONNECTION_JSON', 'conn_params 不是合法 JSON', '请核对连接参数的引号、逗号和括号')
    return
  }
  try {
    saving.value = true
    if (editing.value.id) await applicationUpdate(editing.value)
    else {
      const created = await applicationCreate(editing.value)
      editing.value = null
      await router.push({ path: '/protocol', query: { appId: created.id } })
      return
    }
    editing.value = null
    await load()
  } catch (e: any) {
    error.value = e?.message || '保存失败'
  } finally { saving.value = false }
}
async function resetSecret(a: Application) {
  if (!a.id || !await confirmAction('重置 AppSecret？旧密钥立即失效。')) return
  const updated = await applicationResetSecret(a.id)
  secretAppName.value=a.app_name
  secret.value=updated.app_secret||''
  await load()
}
async function remove(a: Application) {
  if (!a.id || !await confirmAction(`永久删除应用「${a.app_name}」及其所属协议、点位和关联缓存？存在任务或授权引用时将禁止删除，请先关闭连接。`)) return
  try { await applicationDelete(a.id); await load() }
  catch (e: any) { error.value = e?.message || '删除失败' }
}

watch(()=>route.path==='/application'?route.query.appId:undefined,id=>{const a=rows.value.find(a=>a.id===Number(id));if(a)openEdit(a)})
onMounted(async () => { await load(); const requested = rows.value.find(a => a.id === Number(route.query.appId)); if (requested) openEdit(requested) })
</script>

<template>
  <div>
    <div class="filter-bar"><label class="filter-field"><span>筛选范围</span><select v-model="directionFilter" @change="page=1"><option value="">全部应用</option><option value="upstream">上位应用</option><option value="downstream">下位设备</option></select></label><label class="filter-field"><span>搜索</span><input v-model="search" placeholder="名称、编码或关键词" @input="page=1" /></label><span class="spacer"/><button @click="load">刷新</button><button class="primary" @click="openNew">新建应用</button></div>
    <p v-if="error" class="tag err">{{ error }}</p>

    <div class="panel table-panel">
      <table>
        <thead><tr><th>应用名称 / 编码</th><th>方向</th><th>设备类型</th><th>适配器 / 协议</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="a in items" :key="a.id"><td><strong>{{a.app_name}}</strong><small>{{a.app_code}} · #{{a.id}}</small></td><td>{{a.direction==='upstream'?'上位':'下位'}}</td><td>{{deviceTypeName(a.device_type)}}</td><td><template v-if="a.adapter_type==='seer_agv'">仙工 SRC · 5 个独立协议<small>导航 / 导航状态 / 定位 / 速度 / 故障</small></template><template v-else>{{adapterOptions.find(o=>o.code===(a.adapter_type||'standard'))?.name||a.adapter_type}}<small>{{protocolName(a.protocol_id)}}</small></template></td><td><span :class="['tag',a.enabled?'ok':'muted']">{{a.enabled?'启用':'停用'}}</span></td><td><button @click="openEdit(a)">编辑</button><button @click="router.push({path:'/protocol',query:{appId:a.id}})">协议</button><button v-if="a.direction==='downstream'" @click="collectionApp=a">采集配置</button><button @click="resetSecret(a)">重置密钥</button><button class="danger" @click="remove(a)">删除</button></td></tr><tr v-if="!items.length"><td colspan="6" class="empty-state">暂无符合条件的应用</td></tr></tbody>
      </table><TableFooter v-model:page="page" :total="total" />
    </div>

    <div v-if="editing" class="modal-mask" @click.self="editing = null">
      <div v-modal class="panel modal application-editor">
        <h3>{{ editing.id ? '编辑应用' : '新建应用' }}<ApplicationContext v-if="editingAppName" :name="editingAppName" heading /></h3>
        <p class="contract-hint">{{ editing.id ? `WCS AppID：${editing.id}，由平台分配，不可修改。` : '先注册应用，由 WCS 分配 AppID 和密钥，再维护该应用的协议与点位。' }}</p>
        <p v-if="error" class="tag err">{{ error }}</p>
        <div class="application-editor-grid"><div>        <div class="grid2">
          <div class="field"><label>应用编码</label><input aria-label="应用编码" v-model="editing.app_code" /></div>
          <div class="field"><label>应用名称</label><input aria-label="应用名称" v-model="editing.app_name" /></div>
          <div v-if="editing.id && !['seer_agv','robot_manager'].includes(editing.adapter_type||'')" class="field">
            <label>启用本应用协议</label>
            <select aria-label="启用本应用协议" v-model="editing.protocol_id" @change="changeProtocol">
              <option v-if="!editing.protocol_id" :value="editing.protocol_id">待配置</option>
              <option v-for="p in ownedProtocols" :key="p.id" :value="p.id" :disabled="p.lifecycle_state !== 'published' && p.id !== editing.protocol_id">{{ p.protocol_name }}{{ p.lifecycle_state === 'published' ? '' : '（待完善点位）' }}</option>
            </select>
          </div>
          <div class="field">
            <label>方向</label>
            <select aria-label="方向" v-model="editing.direction">
              <option value="downstream">下位（设备）</option>
              <option value="upstream">上位（对接应用）</option>
            </select>
          </div>
          <div v-if="editing.id && editing.adapter_type === 'seer_agv'" class="field">
            <label>独立功能协议</label><span>导航 3051、导航状态 1020、定位 1004、速度 1005。任务编排先选应用，再选具体协议。</span>
            <button type="button" @click="router.push({path:'/protocol',query:{appId:editing.id}})">查看所属协议</button>
          </div>
          <div class="field">
            <label>设备类型</label>
            <select aria-label="设备类型" v-model="editing.device_type">
              <option v-for="d in deviceTypes" :key="d.item_value" :value="d.item_value">{{ d.item_name }}</option>
            </select>
          </div>
          <div class="field"><label>心跳间隔(ms)</label><input aria-label="心跳间隔(ms)" v-model.number="editing.heartbeat_interval_ms" type="number" /></div>
          <div class="field"><label>应用适配器</label><select aria-label="应用适配器" v-model="editing.adapter_type"><option v-for="option in adapterOptions" :key="option.code" :value="option.code">{{ option.name }}</option></select><small style="color:var(--muted)">负责应用报文编解码或共享采集，须匹配协议和设备类型。</small></div>
          <div class="field">
            <label>启用</label>
            <select aria-label="启用" v-model="editing.enabled">
              <option :value="true">启用</option>
              <option :value="false">停用</option>
            </select>
          </div>
        </div>
        <div v-if="editing.id" class="contract-hint"><strong>设备点位模板</strong><p>{{ editing.direction === 'upstream' ? (templateSummary || '当前协议尚无模板') : `${deviceTypeName(editing.device_type)} 使用 ${deviceTemplate || '-'} 模板` }}</p><small>选用本应用的完整协议；协议保存后自动更新当前配置，后台同步校验现有授权绑定。</small></div>
        <div v-if="editing.app_key" class="field">
          <label>AppKey / AppSecret</label>
          <input aria-label="AppKey / AppSecret" type="password" :value="editing.app_key + '  /  ' + (editing.app_secret || '******')" readonly />
        </div>
        <div v-if="editing.adapter_type === 'seer_agv'" class="field">
          <label for="seer-ip">AGV IP 地址（IPv4）</label>
          <input id="seer-ip" v-model="seerIp" inputmode="decimal" autocomplete="off" placeholder="请输入车辆 IP 地址" />
          <small style="color:var(--muted)">状态采集与站点导航共用此地址。保存后按原连接状态重新连接。</small>
        </div>
        <div v-if="['seer_agv','robot_manager'].includes(editing.adapter_type || '')" class="field"><label>物理设备编码</label><input v-model="physicalDeviceKey" maxlength="128" aria-label="物理设备编码" /><small>同一台 AGV 的直连与 RM 配置应使用相同编码，并且只启用一条写入路径。</small></div>
        <template v-if="editing.direction==='downstream' && editing.adapter_type!=='robot_manager' && !gatewayApplication"><label class="field"><span>异常恢复现场签收</span><span><input type="checkbox" v-model="recoverySiteAccepted" />已确认本设备可以跟踪原动作并验证完成</span></label><label v-if="recoverySiteAccepted" class="field">签收记录编号<input v-model="recoverySiteEvidence" maxlength="160" /><small>未签收设备发生异常后只允许核对。经 RM 执行的机器人在 RM 维护签收。</small></label></template>
        <H5uConnectionFields v-if="editing.adapter_type === h5uAdapter" v-model="h5uConnection" />
        <div v-else-if="editing.adapter_type==='robot_manager'" class="grid2">
          <div class="field"><label>RM 平台 IP</label><input aria-label="RM平台IP" v-model="rmConnection.rm_ip" placeholder="填写RM服务所在主机的IPv4地址" /><small>HTTP与TCP共用此IP，通过主机发布端口访问，不依赖容器名称。</small></div>
          <div class="field"><label>HTTP 协议</label><select aria-label="RM HTTP协议" v-model="rmConnection.rm_http_scheme"><option value="http">HTTP</option><option value="https">HTTPS</option></select></div>
          <div class="field"><label>HTTP 端口</label><input aria-label="RM HTTP端口" v-model.number="rmConnection.rm_http_port" type="number" min="1" max="65535" /></div>
          <div class="field"><label>TCP 端口</label><input aria-label="RM TCP端口" v-model.number="rmConnection.rm_tcp_port" type="number" min="1" max="65535" /></div>
          <div class="field"><label>目标机器人 ID</label><input aria-label="RM目标机器人ID" v-model.number="rmConnection.robot_id" type="number" min="1" placeholder="RM内的机器人编号" /><small>在RM机器人管理卡片查看，用于指定采集和控制目标，与AP0等站点编号无关。</small></div>
          <div class="field"><label>RM client_id</label><input v-model="rmConnection.client_id" autocomplete="off" /></div>
          <div class="field"><label>RM client_secret</label><input v-model="rmConnection.client_secret" type="password" autocomplete="new-password" /></div>
          <small style="grid-column:1 / -1;color:var(--muted)">建立连接只校验RM平台认证与心跳。目标机器人离线单独显示，不会断开平台连接。</small>
        </div>
        <template v-else-if="gatewayApplication && editing.id">
          <div v-if="gatewayEndpoint" class="grid2">
            <label class="field" for="gateway-host">网关 IP 地址
              <input id="gateway-host" v-model="gatewayHost" maxlength="128" autocomplete="off" placeholder="填写网关 IP 或主机名" />
            </label>
            <label class="field" for="gateway-port">网关 TCP 端口
              <input id="gateway-port" v-model.number="gatewayPort" type="number" min="1" max="65535" step="1" />
            </label>
          </div>
          <p v-else-if="loadingGatewayEndpoint" class="muted">正在读取网关地址…</p>
          <p v-else-if="!error" class="muted">请先在采集档案中关联共享网关。</p>
        </template>
        <div v-else class="field"><label>{{ editing.adapter_type === 'seer_agv' ? '高级连接参数（IP 以上方输入为准）' : '连接参数 conn_params (JSON)' }}</label>
          <textarea v-model="connText" rows="5" style="font-family:monospace"></textarea>
        </div>
        <div class="field"><label>备注</label><input aria-label="备注" v-model="editing.remark" /></div>
        </div><aside class="editor-note"><h4>配置说明</h4><p>基础信息、适配器与连接设置分组维护。设备协议按应用独立配置。</p><hr/><span>配置范围</span><strong>仅当前应用</strong><hr/><span>连接地址</span><p>{{ gatewayApplication ? '振动、噪声和红外温度共用网关地址。保存后，已开启的采集使用新地址。' : editing.adapter_type === h5uAdapter ? '堆垛机命令和状态共用同一 OPC UA 连接。' : '状态采集和导航共用保存的设备地址。' }}</p></aside></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editing = null">取消</button>
          <button class="accent" :disabled="saving || loadingGatewayEndpoint" @click="save">{{ editing.id ? '保存' : '注册并配置协议' }}</button>
        </div>
      </div>
    </div>
  </div>
  <div v-if="secret" class="modal-mask" @click.self="secret=''"><section v-modal class="panel modal" aria-label="新应用密钥"><h3>新应用密钥<ApplicationContext :name="secretAppName" heading /></h3><p class="form-help">旧密钥已失效，请在对接系统中更新。</p><input aria-label="新 AppSecret" readonly :value="secret" /><div class="toolbar footer"><span class="spacer"/><button @click="secret=''">关闭</button></div></section></div>
  <CollectionConfigPanel v-if="collectionApp?.id" :app-id="collectionApp.id" :app-name="collectionApp.app_name" @close="collectionApp=undefined" @saved="load"/>
</template>

<style scoped>
.application-editor{width:min(1120px,96vw);display:flex;flex-direction:column;overflow:hidden}.application-editor>h3,.application-editor>p,.application-editor>.toolbar{flex:none}.application-editor-grid{flex:1;min-height:0;overflow:auto;padding-right:4px}.application-editor-grid{display:grid;grid-template-columns:minmax(0,1fr) 260px;gap:24px}.editor-note{padding:20px;background:var(--bg);border-radius:8px;align-self:start;font-size:12px;color:var(--muted)}.editor-note h4{font-size:14px;color:var(--text);margin:0 0 20px;font-weight:500}.editor-note p{line-height:1.8}.editor-note strong{display:block;margin-top:12px;color:var(--text);font-weight:500}.editor-note hr{border:0;border-top:1px solid var(--border);margin:20px 0}@media(max-width:900px){.application-editor-grid{grid-template-columns:1fr}.editor-note{display:none}}

.contract-hint { background: var(--bg); padding: 9px 11px; margin-bottom: 10px; border-radius: 4px; font-size: 12px; }
.contract-hint p { margin: 4px 0; }
.contract-hint small { color: var(--muted); line-height: 1.6; }
</style>
