<script setup lang="ts">
import TableFooter from '../components/TableFooter.vue'
import ApplicationContext from '../components/ApplicationContext.vue'
import CollectionConfigPanel from '../components/CollectionConfigPanel.vue'
import {usePagination} from '../utils/pagination'
import { confirmAction } from '../utils/confirm'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  applicationList, applicationAll, applicationCreate, applicationUpdate, applicationDelete, applicationResetSecret,
  protocolAll, protocolPoints, dictItems, type Application, type Protocol, type DictItem,
  applicationAdapterOptions, type ApplicationAdapterOption,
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
const templateSummary = ref('')
const saving = ref(false)
const ownedProtocols = computed(() => protocols.value.filter(p => p.app_id === editing.value?.id && !p.superseded))
const deviceTemplate = computed(() => editing.value?.device_type === 'palletizer' ? 'stacker' : editing.value?.device_type)

function deviceTypeName(code?: string) {
  if (!code) return '-'
  return deviceTypes.value.find((d) => d.item_value === code)?.item_name || code
}

function protocolName(id?: number | null) {
  return protocols.value.find((p) => p.id === id)?.protocol_name || id || '待配置'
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
  seerIp.value = ''
  loadTemplates()
}
function openEdit(a: Application) {
  editing.value = { ...a, adapter_type: a.adapter_type || 'standard' }
  connText.value = JSON.stringify(a.conn_params ?? {}, null, 2)
  seerIp.value = String((a.conn_params as Record<string, unknown> | undefined)?.ip ?? '')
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
  editing.value.protocol_revision_id = protocols.value.find(p => p.id === editing.value?.protocol_id)?.published_revision_id
  loadTemplates()
}
async function save() {
  if (!editing.value) return
  try {
    editing.value.conn_params = JSON.parse(connText.value || '{}')
    if (!editing.value.conn_params || typeof editing.value.conn_params !== 'object' || Array.isArray(editing.value.conn_params)) { error.value = '连接参数必须为 JSON 对象'; return }
    if (editing.value.adapter_type === 'seer_agv') {
      const ip = seerIp.value.trim()
      if (!/^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){3}$/.test(ip) || ip.split('.').some(n => Number(n) > 255) || Number(ip.split('.')[0]) < 1 || Number(ip.split('.')[0]) >= 224) {
        error.value = '请输入有效的 AGV IPv4 地址'; return
      }
      editing.value.conn_params = { ...(editing.value.conn_params as Record<string, unknown>), ip }
    }
  } catch {
    error.value = 'conn_params 不是合法 JSON'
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
          <div v-if="editing.id && editing.adapter_type !== 'seer_agv'" class="field">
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
        <div class="field"><label>{{ editing.adapter_type === 'seer_agv' ? '高级连接参数（IP 以上方输入为准）' : '连接参数 conn_params (JSON)' }}</label>
          <textarea v-model="connText" rows="5" style="font-family:monospace"></textarea>
        </div>
        <div class="field"><label>备注</label><input aria-label="备注" v-model="editing.remark" /></div>
        </div><aside class="editor-note"><h4>配置说明</h4><p>基础信息、适配器与连接设置分组维护。设备协议按应用独立配置。</p><hr/><span>配置范围</span><strong>仅当前应用</strong><hr/><span>连接地址</span><p>状态采集和导航共用保存的设备地址。</p></aside></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editing = null">取消</button>
          <button class="accent" :disabled="saving" @click="save">{{ editing.id ? '保存' : '注册并配置协议' }}</button>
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
