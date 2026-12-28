<script setup lang="ts">
import { localIssue } from '../utils/diagnostic.ts'
import DesignIcon from '../components/DesignIcon.vue'
import TableFooter from '../components/TableFooter.vue'
import { confirmAction } from '../utils/confirm'
import { computed, onMounted, ref, watch } from 'vue'
import {
  alarmList, alarmActive, alarmAck, alarmClear, alarmResetFault,
  applicationAll, type Alarm, type Application,
} from '../api/wcs'

const rows = ref<Alarm[]>([])
const apps = ref<Application[]>([])
const error = ref('')
const tab = ref<'active' | 'history'>('active')
const resetAppId = ref<number | null>(null)
const search=ref('')

function appName(id: number) {
  return apps.value.find((a) => a.id === id)?.app_name || `#${id}`
}
function levelClass(l: string) {
  return l === 'warn' ? 'warn' : l === 'info' ? 'muted' : 'err'
}
function statusClass(s: string) {
  if (s === 'raised') return 'err'
  if (s === 'ack') return 'warn'
  return 'muted'
}
function statusLabel(s: string) {
  if (s === 'raised') return '未处理'
  if (s === 'ack') return '已确认'
  if (s === 'cleared') return '已清除'
  return s
}
function canAck(s: string) { return s === 'raised' }
function canClear(s: string) { return s !== 'cleared' }

const shown = computed(() =>
  rows.value.filter(r=>(tab.value!=='active'||r.status!=='cleared')&&(!resetAppId.value||r.app_id===resetAppId.value)&&(r.message+' '+r.fault_code+' '+appName(r.app_id)).toLowerCase().includes(search.value.toLowerCase())),
)

const page=ref(1),historyTotal=ref(0),loading=ref(false)
const total=computed(()=>tab.value==='history'?historyTotal.value:shown.value.length)
const items=computed(()=>tab.value==='history'?shown.value:shown.value.slice((page.value-1)*20,page.value*20))
let loadGeneration=0

async function load() {
  error.value = '';loading.value=true
  const generation=++loadGeneration,currentTab=tab.value,currentPage=page.value
  try {
    if(!apps.value.length)apps.value = await applicationAll()
    if(currentTab==='active'){const list=await alarmActive();if(generation===loadGeneration)rows.value=list}
    else {const result=await alarmList(currentPage,20);if(generation===loadGeneration){rows.value=result.rows;historyTotal.value=result.totals}}
  } catch (e: any) {
    if(generation===loadGeneration)error.value = e?.message || '加载失败'
  } finally {if(generation===loadGeneration)loading.value=false}
}
function switchTab(t: 'active' | 'history') {
  tab.value = t
  page.value=1
}
async function ack(a: Alarm) {
  try { await alarmAck(a.id); await load() } catch (e: any) { error.value = e?.message || '确认失败' }
}
async function clear(a: Alarm) {
  if (!await confirmAction(`清除报警「${a.message}」？`)) return
  try { await alarmClear(a.id); await load() } catch (e: any) { error.value = e?.message || '清除失败' }
}
async function resetFault() {
  if (!resetAppId.value) { error.value = localIssue('RESET_DEVICE', '请选择要复位的设备应用'); return }
  if (!await confirmAction(`向应用「${appName(resetAppId.value)}」下发故障复位脉冲？`)) return
  try { await alarmResetFault(resetAppId.value); await load() } catch (e: any) { error.value = e?.message || '复位失败' }
}

watch([tab,page],load)
onMounted(load)
</script>

<template>
  <div>
    <div class="section-tabs"><button :class="{primary:tab==='active'}" @click="switchTab('active');page=1">活动报警</button><button :class="{primary:tab==='history'}" @click="switchTab('history');page=1">历史记录</button></div>
    <div class="filter-bar"><label class="filter-field"><span>设备应用</span><select v-model.number="resetAppId" @change="page=1"><option :value="null">全部设备</option><option v-for="a in apps" :key="a.id" :value="a.id">{{a.app_name}}</option></select></label><label class="filter-field"><span>搜索</span><input v-model="search" :placeholder="tab==='history'?'搜索当前页的报警信息或故障码':'报警信息或故障码'" @input="page=1" /></label><span class="spacer"/><button @click="load">刷新</button><button :disabled="!resetAppId" @click="resetFault">故障复位</button></div>
    <p class="info-banner"><DesignIcon name="parameters/imgFrame14" />设备故障由实时反馈同步，名称、级别和处理建议来自应用故障码配置。</p>
    <p v-if="loading" role="status" class="tag info">正在加载记录…</p><p v-if="error" class="tag err">{{ error }}</p>

    <div class="panel table-panel">
      <table>
        <thead>
          <tr><th>级别</th><th>设备</th><th>故障码</th><th>报警信息</th><th>处理建议</th><th>状态</th><th>触发时间</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="a in items" :key="a.id">
            <td><span :class="['tag', levelClass(a.level)]">{{ {fatal:'严重故障',error:'故障',warn:'警告',info:'提示'}[a.level]||a.level }}</span></td>
            <td>{{ appName(a.app_id) }}</td>
            <td><code>{{ a.fault_code }}</code></td>
            <td>{{ a.message }}</td>
            <td style="white-space:normal;color:var(--muted)">{{ a.suggestion }}</td>
            <td><span :class="['tag', statusClass(a.status)]">{{ statusLabel(a.status) }}</span></td>
            <td>{{ a.raised_time }}</td>
            <td>
              <button v-if="canAck(a.status)" @click="ack(a)">确认</button>
              <button v-if="canClear(a.status)" class="danger" @click="clear(a)">清除</button>
            </td>
          </tr>
          <tr v-if="!items.length"><td colspan="8" style="color:var(--muted)">无报警</td></tr>
        </tbody>
      </table><TableFooter v-model:page="page" :total="total" />
    </div>
  </div>
</template>

<style scoped>
.section-tabs{display:flex;gap:8px;margin-bottom:20px}.section-tabs button{min-width:96px}

.tabs { display: flex; gap: 4px; margin-left: 14px; }
</style>
