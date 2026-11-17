<script setup lang="ts">
import DesignIcon from '../components/DesignIcon.vue'
import ApplicationContext from '../components/ApplicationContext.vue'
import TableFooter from '../components/TableFooter.vue'
import {usePagination} from '../utils/pagination'
import { confirmAction } from '../utils/confirm'
import { computed, onMounted, ref, watch } from 'vue'
import {
  applicationAll, applicationFaultCodes, faultCodeCreate, faultCodeUpdate, faultCodeDelete,
  type Application, type FaultCode,
} from '../api/wcs'

const applications = ref<Application[]>([])
const appId = ref<number | null>(null)
const rows = ref<FaultCode[]>([])
const search=ref('')
const filtered=computed(()=>rows.value.filter(f=>(f.code+' '+f.name+' '+f.message).toLowerCase().includes(search.value.toLowerCase())))
const {page,total,items}=usePagination(filtered)
const error = ref('')
const editing = ref<FaultCode | null>(null)
const editingAppName = computed(() => applications.value.find(app => app.id === editing.value?.app_id)?.app_name)

const levelNames: Record<string, string> = { fatal: '严重故障', error: '故障', warn: '警告', info: '提示' }
let loadVersion = 0
function levelClass(l: string) {
  return l === 'warn' ? 'warn' : l === 'info' ? 'muted' : 'err'
}

async function loadApplications() {
  error.value = ''
  try {
    applications.value = (await applicationAll()).filter(app => app.direction === 'downstream' && app.device_type !== 'none')
    if (!appId.value && applications.value.length) appId.value = applications.value[0].id ?? null
  } catch (e: any) { error.value = e?.message || '加载应用失败' }
}
async function loadCodes() {
  if (!appId.value) { rows.value = []; return }
  const version = ++loadVersion
  try { const result = await applicationFaultCodes(appId.value); if (version === loadVersion) { rows.value = result; error.value = '' } } catch (e: any) { if (version === loadVersion) error.value = e?.message || '加载故障码失败' }
}

function openNew() {
  error.value = ''
  editing.value = { app_id: appId.value || 0, code: 1, level: 'error', name: '', message: '', suggestion: '', source_ref: '' }
}
function openEdit(f: FaultCode) { error.value = ''; editing.value = { ...f } }
async function save() {
  if (!editing.value) return
  error.value = ''
  try {
    if (editing.value.id) await faultCodeUpdate(editing.value)
    else await faultCodeCreate(editing.value)
    editing.value = null
    await loadCodes()
  } catch (e: any) { error.value = e?.message || '保存失败' }
}
async function remove(f: FaultCode) {
  if (!f.id || !await confirmAction(`删除故障码 ${f.code}「${f.name}」？`)) return
  try { await faultCodeDelete(f.id); await loadCodes() } catch (e: any) { error.value = e?.message || '删除失败' }
}

watch(appId, loadCodes)
onMounted(async () => { await loadApplications(); await loadCodes() })
</script>

<template>
  <div>
    <div class="filter-bar"><label class="filter-field"><span>所属应用</span><select v-model.number="appId" @change="page=1"><option v-for="app in applications" :key="app.id" :value="app.id">{{app.app_name}}（{{app.app_code}}）</option></select></label><label class="filter-field"><span>搜索</span><input v-model="search" placeholder="故障码、名称或关键词" @input="page=1" /></label><span class="spacer"/><button @click="loadCodes">刷新</button><button class="primary" :disabled="!appId" @click="openNew">新建故障码</button></div>
    <p v-if="error" class="tag err">{{ error }}</p>
    <p class="info-banner"><DesignIcon name="parameters/imgFrame14" />每个应用独立维护故障码。看板和设备报警只使用这里配置的名称、级别、信息及建议；未配置的设备码单独提示待配置。</p>

    <div class="panel table-panel">
      <table>
        <thead>
          <tr><th>故障码</th><th>级别</th><th>名称</th><th>报警信息</th><th>处理建议</th><th>资料来源</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="f in items" :key="f.id">
            <td><code>{{ f.code }}</code></td>
            <td><span :class="['tag', levelClass(f.level)]">{{ levelNames[f.level] || f.level }}</span></td>
            <td>{{ f.name }}</td>
            <td style="white-space:normal">{{ f.message }}</td>
            <td style="white-space:normal;color:var(--muted)">{{ f.suggestion }}</td>
            <td style="white-space:normal;color:var(--muted)">{{ f.source_ref }}</td>
            <td>
              <button @click="openEdit(f)">编辑</button>
              <button class="danger" @click="remove(f)">删除</button>
            </td>
          </tr>
          <tr v-if="!items.length"><td colspan="7" style="color:var(--muted)">该应用暂无故障码</td></tr>
        </tbody>
      </table><TableFooter v-model:page="page" :total="total" />
    </div>

    <div v-if="editing" class="modal-mask" @click.self="editing = null">
      <div v-modal class="panel modal">
        <h3>{{ editing.id ? '编辑故障码' : '新建故障码' }}<ApplicationContext v-if="editingAppName" :name="editingAppName" heading /></h3>
        <p v-if="error" class="tag err" role="alert">{{ error }}</p>
        <div class="grid2">
          <div class="field"><label>故障码（数值）</label><input aria-label="故障码（数值）" v-model.number="editing.code" type="number" min="1" max="2147483647" step="1" /></div>
          <div class="field">
            <label>级别</label>
            <select aria-label="级别" v-model="editing.level">
              <option value="fatal">严重故障</option>
              <option value="error">故障</option>
              <option value="warn">警告</option>
              <option value="info">提示</option>
            </select>
          </div>
        </div>
        <div class="field"><label>名称</label><input aria-label="名称" v-model="editing.name" /></div>
        <div class="field"><label>报警信息</label><input aria-label="报警信息" v-model="editing.message" /></div>
        <div class="field"><label>处理建议</label><textarea aria-label="处理建议" v-model="editing.suggestion" rows="3"></textarea></div>
        <div class="field"><label>资料来源/适用版本</label><input aria-label="资料来源/适用版本" v-model="editing.source_ref" maxlength="1024" /></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editing = null">取消</button>
          <button class="accent" @click="save">保存</button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.fault-help { color: var(--muted); font-size: 13px; line-height: 1.7; }
</style>
