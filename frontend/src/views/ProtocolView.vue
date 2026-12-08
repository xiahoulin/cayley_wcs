<script setup lang="ts">
import TableFooter from '../components/TableFooter.vue'
import ApplicationContext from '../components/ApplicationContext.vue'
import {usePagination} from '../utils/pagination'
import { confirmAction } from '../utils/confirm'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import ProtocolPointEditor from '../components/ProtocolPointEditor.vue'
import TaskProtocolManager from '../program/TaskProtocolManager.vue'
import {
  protocolAll, protocolTemplates, applicationAll, protocolCreate, protocolUpdate, protocolDelete, protocolPoints, protocolDetail, dictItems,
  protocolPointDelete, protocolClone, protocolTypeOptions,
  type Protocol, type ProtocolPoint, type DictItem, type Application,
} from '../api/wcs'

const rows = ref<Protocol[]>([])
const route = useRoute()
const applications = ref<Application[]>([])
const legacyTemplates = ref<Protocol[]>([])
const appFilter = ref(Number(route.query.appId) || 0)
const taskParameters=ref(route.query.taskParameters==='1')
const showTaskParameters=computed(()=>appFilter.value>0 && applications.value.some(a=>a.id===appFilter.value && a.direction==='upstream'))
const returnToProgram=computed(()=>typeof route.query.programId==='string'?route.query.programId:undefined)
const copySource = ref<Protocol | null>(null)
const copyAppId = ref(0)
const search=ref('')
const showSuperseded=ref(false)
const visibleRows = computed(() => rows.value.filter(p => (!appFilter.value || p.app_id === appFilter.value) && (showSuperseded.value || !p.superseded) && (p.protocol_code+' '+p.protocol_name).toLowerCase().includes(search.value.toLowerCase())))
const {page,total,items}=usePagination(visibleRows)
const appName = (id?: number) => applications.value.find(a => a.id === id)?.app_name || '待归属历史模板'
watch(() => route.path==='/protocol'?route.query.appId:undefined, id => { if(route.path==='/protocol'&&id) appFilter.value = Number(id)||0 })
watch(() => route.path==='/protocol'?route.query.taskParameters:undefined, value => { if(value==='1'||value==='0')taskParameters.value=value==='1' })
const types = ref<DictItem[]>([])
const error = ref('')
const busy = ref(false)
const editing = ref<Protocol | null>(null)
const editingOwnerId = ref<number>()
const ownerLocked = computed(() => !!editing.value?.id || editingOwnerId.value != null)
const selected = ref<Protocol | null>(null)
const points = ref<ProtocolPoint[]>([])
const pointEditing = ref<ProtocolPoint | null>(null)
const pointError = ref('')
const directionFilter = ref('')
const templateFilter = ref('')
const scopeFilter = ref('')
const nativeTypes = ref<string[]>([])
const mutable = computed(() => !!selected.value && !selected.value.legacy_template && !selected.value.superseded && selected.value.lifecycle_state !== 'retired')
const templates = computed(() => [...new Set(points.value.map(p => p.template_code).filter(Boolean))])
const filteredPoints = computed(() => points.value.filter(p =>
  (!directionFilter.value || p.direction === directionFilter.value) &&
  (!templateFilter.value || p.template_code === templateFilter.value) &&
  (!scopeFilter.value || p.point_scope === scopeFilter.value)))
const lifecycleName = (p: Protocol) => p.superseded?'已拆分（历史保留）':({ draft: '待完善点位', published: '配置就绪', retired: '已退役' }[p.lifecycle_state || 'draft'])

async function load() {
  error.value = ''
  try {
    const [list, dictionaries, apps, legacy] = await Promise.all([protocolAll(), dictItems('protocol_type'), applicationAll(), protocolTemplates()])
    rows.value = list; types.value = dictionaries; applications.value = apps; legacyTemplates.value = legacy
  } catch (e: any) { error.value = e?.message || '加载失败' }
}
function openNew() {
  error.value = ''
  editingOwnerId.value = appFilter.value || undefined
  editing.value = { app_id: appFilter.value || undefined, protocol_code: '', protocol_name: '', target_system: '', timeout_ms: 60000, protocol_type: 'opcua', status: 'enabled' }
}
function openEdit(p: Protocol) { error.value = ''; editingOwnerId.value = p.app_id; editing.value = { ...p } }
async function save() {
  if (!editing.value) return
  error.value = ''; busy.value = true
  try {
    if (editingOwnerId.value != null) editing.value.app_id = editingOwnerId.value
    if (editing.value.id) await protocolUpdate(editing.value)
    else await protocolCreate(editing.value)
    editing.value = null; await load()
  } catch (e: any) { error.value = e?.message || '保存失败' }
  finally { busy.value = false }
}
async function remove(p: Protocol) {
  if (!p.id || !await confirmAction(`永久删除协议「${p.protocol_name}」及其点位和关联缓存？应用正在选用，或存在任务、任务链、授权引用时将禁止删除。`)) return
  try { await protocolDelete(p.id); await load() }
  catch (e: any) { error.value = e?.message || '删除失败' }
}
async function showPoints(p: Protocol) {
  if (!p.id) return
  error.value = ''; pointError.value = ''; selected.value = { ...p }
  directionFilter.value = ''; templateFilter.value = ''; scopeFilter.value = ''
  await reloadPoints()
}
async function reloadPoints() {
  const id = selected.value?.id
  if (!id) return
  try {
    const [list, options, current] = await Promise.all([
      protocolPoints(id), protocolTypeOptions(selected.value!.protocol_type),
      protocolDetail(id),
    ])
    if (selected.value?.id !== id) return
    points.value = list; nativeTypes.value = options; selected.value = current
  } catch (e: any) { pointError.value = e?.message || '点位加载失败' }
}
function editPoint(p?: ProtocolPoint) {
  if (!selected.value?.id || (!mutable.value && !p)) return
  pointError.value = ''
  pointEditing.value = p ? JSON.parse(JSON.stringify(p)) : {
    protocol_id: selected.value.id, field_name: '', symbol_name: '',
    address: '', data_type: 'BOOL', value_range: '', sort: points.value.length,
    template_code: templateFilter.value || points.value[0]?.template_code || 'stacker',
    template_version: points.value.find(p => p.template_code === (templateFilter.value || points.value[0]?.template_code))?.template_version || 1,
    operation: 'dispatch', direction: 'request', point_scope: 'business',
    logical_type: 'BOOL', required: true, nullable: false, constraints: {},
  }
}
async function removePoint(p: ProtocolPoint) {
  if (!p.id || !mutable.value || !await confirmAction(`删除点位「${p.field_name}」？`)) return
  try { await protocolPointDelete(p.id, p.row_version ?? 0); await reloadPoints(); await load() }
  catch (e: any) { pointError.value = e?.message || '点位删除失败' }
}
function chooseCopy(p: Protocol) {
  copySource.value = p; copyAppId.value = appFilter.value || p.app_id || 0; error.value = ''
}
async function clone(p: Protocol, appId?: number) {
  if (!p.id) return
  busy.value = true
  try { const copy = await protocolClone(p.id, appId); copySource.value = null; appFilter.value = copy.app_id || 0; await load(); await showPoints(copy) }
  catch (e: any) { error.value = e?.message || '复制失败' }
  finally { busy.value = false }
}
onMounted(load)
</script>

<template>
  <div>
    <div class="filter-bar"><label class="filter-field"><span>所属应用</span><select id="protocol-app-filter" v-model="appFilter" @change="page=1"><option :value="0">全部应用</option><option v-for="a in applications" :key="a.id" :value="a.id">{{a.app_name}}（AppID {{a.id}}）</option></select></label><label class="filter-field"><span>搜索</span><input v-model="search" placeholder="协议名称或编码" @input="page=1" /></label><span class="spacer"/><button @click="load">刷新</button><button class="primary" :disabled="!applications.length" @click="openNew">新建协议</button></div>
    <div class="protocol-options"><label class="hint"><input type="checkbox" v-model="showSuperseded" />显示已拆分的历史组合协议</label><RouterLink v-if="appFilter" :to="{path:'/application',query:{appId:appFilter}}">应用配置</RouterLink></div>
    <div v-if="showTaskParameters" class="toolbar">
      <button :aria-expanded="taskParameters" @click="taskParameters=!taskParameters">任务参数点位</button>
    </div>
    <TaskProtocolManager v-if="showTaskParameters&&taskParameters" :app-id="appFilter" :program-id="returnToProgram"/>
    <p v-if="error && !editing" class="tag err">{{ error }}</p>
    <div class="panel table-wrap table-panel"><table>
      <thead><tr><th>所属应用 / AppID</th><th>编码 / 名称</th><th>对接系统</th><th>类型</th><th>配置状态</th><th>操作</th></tr></thead>
      <tbody><tr v-for="p in items" :key="p.id">
        <td>{{ appName(p.app_id) }}<small>AppID {{ p.app_id }}</small></td><td>{{ p.protocol_code }}<small>{{ p.protocol_name }}</small></td><td>{{ p.target_system }}</td><td>{{ p.protocol_type }}</td>
        <td><span :class="['tag', p.lifecycle_state === 'published' ? 'ok' : 'muted']">{{ lifecycleName(p) }}</span></td>
        <td class="actions"><button @click="showPoints(p)">点位配置</button><button v-if="!p.superseded && p.lifecycle_state !== 'retired'" @click="openEdit(p)">编辑</button><button :disabled="busy" @click="chooseCopy(p)">复制协议</button><button class="danger" @click="remove(p)">删除</button></td>
      </tr><tr v-if="!items.length"><td colspan="6" class="muted">该应用暂无协议，请新建协议或从历史模板复制。</td></tr></tbody>
    </table><TableFooter v-model:page="page" :total="total" /></div>
    <details v-if="legacyTemplates.length" class="legacy-library panel"><summary>待归属历史模板（{{ legacyTemplates.length }}）</summary><p class="hint">保留升级前未被应用引用的配置，只供查阅和复制。复制到指定应用并完善点位后，即可用于连接或授权。</p><div class="table-wrap"><table><thead><tr><th>模板编码 / 名称</th><th>协议类型</th><th>操作</th></tr></thead><tbody><tr v-for="p in legacyTemplates" :key="p.id"><td>{{ p.protocol_code }}<small>{{ p.protocol_name }}</small></td><td>{{ p.protocol_type }}</td><td class="actions"><button @click="showPoints(p)">查看点位</button><button :disabled="busy" @click="chooseCopy(p)">复制到应用</button></td></tr></tbody></table></div></details>
    <div v-if="copySource" class="modal-mask copy-mask" @click.self="copySource = null"><div v-modal class="panel modal"><h3>复制协议</h3><p>{{ copySource.protocol_name }}</p><p v-if="error" class="tag err">{{ error }}</p><div class="field"><label>目标应用</label><select aria-label="目标应用" v-model="copyAppId"><option :value="0" disabled>请选择所属应用</option><option v-for="a in applications" :key="a.id" :value="a.id">{{ a.app_name }}（AppID {{ a.id }}）</option></select></div><p class="hint">复制点位和故障码，生成一个独立协议。</p><div class="toolbar footer"><span class="spacer"></span><button @click="copySource = null">取消</button><button class="primary" :disabled="busy || !copyAppId" @click="clone(copySource, copyAppId)">复制到应用</button></div></div></div>
    <div v-if="editing" class="modal-mask" @click.self="editing = null"><div v-modal class="panel modal">
      <h3>{{ editing.id ? '编辑协议' : '新建协议' }}</h3><p v-if="error" class="tag err">{{ error }}</p>
      <div class="grid2">
        <div class="field"><label>所属应用</label><ApplicationContext v-if="ownerLocked" :name="appName(editing.app_id)" label="所属应用" /><select v-else aria-label="所属应用" v-model="editing.app_id"><option :value="undefined" disabled>请先选择应用</option><option v-for="a in applications" :key="a.id" :value="a.id">{{ a.app_name }}</option></select></div>
        <div class="field"><label>协议超时（毫秒）</label><input aria-label="协议超时（毫秒）" v-model.number="editing.timeout_ms" type="number" min="100" max="3600000" step="1" required /><small>用于通信和连续异常等待。设备持续正常运行时不倒计时。</small></div>
        <div class="field"><label>协议编码</label><input aria-label="协议编码" v-model="editing.protocol_code" /></div><div class="field"><label>协议名称</label><input aria-label="协议名称" v-model="editing.protocol_name" /></div>
        <div class="field"><label>对接系统</label><input aria-label="对接系统" v-model="editing.target_system" /></div><div class="field"><label>协议类型</label><select aria-label="协议类型" v-model="editing.protocol_type"><option v-for="t in types" :key="t.item_value" :value="t.item_value">{{ t.item_name }}</option></select></div>
        <div class="field"><label>启用状态</label><select aria-label="启用状态" v-model="editing.status"><option value="enabled">启用</option><option value="disabled">停用</option></select></div>
      </div><div class="field"><label>备注</label><input aria-label="备注" v-model="editing.remark" /></div>
      <div class="toolbar footer"><span class="spacer"></span><button @click="editing = null">取消</button><button class="accent" :disabled="busy || !editing.app_id" @click="save">保存</button></div>
    </div></div>
    <div v-if="selected" class="modal-mask" @click.self="selected = null"><div v-modal class="panel modal point-modal">
      <div class="toolbar"><h3>{{ selected.protocol_name }} 点位配置</h3><span :class="['tag', selected.lifecycle_state === 'published' ? 'ok' : 'muted']">{{ lifecycleName(selected) }}</span><span class="spacer"></span>
        <button v-if="!mutable" :disabled="busy" @click="chooseCopy(selected)">复制到应用</button><button v-if="mutable" @click="editPoint()">新增点位</button><button @click="selected = null">关闭</button>
      </div><p class="hint">{{ appName(selected.app_id) }}{{ selected.app_id ? ` · AppID ${selected.app_id}` : '' }} → {{ selected.protocol_name }} → 点位。保存后直接更新当前协议配置。</p>
      <p v-if="pointError && !pointEditing" class="tag err">{{ pointError }}</p>
      <div class="toolbar filters">
        <select v-model="templateFilter"><option value="">全部设备模板</option><option v-for="t in templates" :key="t" :value="t">{{ t }}</option></select>
        <select v-model="directionFilter"><option value="">请求与响应</option><option value="request">请求</option><option value="response">响应</option></select>
        <select v-model="scopeFilter"><option value="">全部用途</option><option value="business">对外业务</option><option value="internal">内部驱动</option></select>
        <span class="muted">{{ filteredPoints.length }} 个点位</span>
      </div><div class="table-wrap point-table"><table>
        <thead><tr><th>设备模板</th><th>方向 / 用途</th><th>操作 / 字段</th><th>逻辑 / 原生类型</th><th>原生地址</th><th>必填 / 空值</th><th>操作</th></tr></thead>
        <tbody><tr v-for="p in filteredPoints" :key="p.id"><td>{{ p.template_code }}</td><td>{{ p.direction === 'response' ? '响应' : '请求' }}<small>{{ p.point_scope === 'internal' ? '内部驱动' : '对外业务' }}</small></td><td><small>{{ p.operation }}</small><code>{{ p.field_name }}</code><small>{{ p.symbol_name }}</small></td><td>{{ p.logical_type }}<small>{{ p.data_type }}</small></td><td class="address">{{ p.address }}</td><td>{{ p.required ? '必填' : '选填' }} / {{ p.nullable ? '可空' : '不可空' }}</td><td class="actions"><button @click="editPoint(p)">{{ mutable ? '编辑' : '查看' }}</button><button v-if="mutable" class="danger" @click="removePoint(p)">删除</button></td></tr><tr v-if="!filteredPoints.length"><td colspan="6" class="muted">暂无点位</td></tr></tbody>
      </table></div>
    </div></div>
    <ProtocolPointEditor v-if="pointEditing && selected" :protocol="selected" :point="pointEditing" :app-name="appName(selected.app_id)" :readonly="!mutable" @close="pointEditing=null" @saved="pointEditing=null;reloadPoints();load()" />
  </div>
</template>

<style scoped>
.protocol-options{display:flex;align-items:center;justify-content:space-between;margin:-8px 0 16px;font-size:12px}

h2, h3 { margin: 0; }
small { display: block; color: var(--muted); margin-top: 3px; font-size: 12px; }
.muted, .hint { color: var(--muted); }
.hint { font-size: 12px; line-height: 1.6; margin: 8px 0; }
.table-wrap { overflow: auto; }
.actions { display: flex; gap: 5px; }
.legacy-library { margin-top: 16px; }
.copy-mask { z-index: 130; }
.footer { margin: 12px 0 0; }
.point-modal { width: min(1220px, 96vw); }
.point-editor { width: min(940px, 94vw); }
.point-editor-mask { z-index: 120; }
.point-table { max-height: 56vh; }
.filters select { width: 170px; }
.grid3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; }
.field { margin-bottom: 5px; }
.code-input { font-family: Consolas, monospace; }
fieldset { border: 0; margin: 10px 0 0; padding: 0; min-width: 0; }
.address { white-space: normal; max-width: 220px; overflow-wrap: anywhere; }

@media (max-width: 720px) { .grid3, .grid2 { grid-template-columns: 1fr; } }
</style>
