<script setup lang="ts">
import { localIssue } from '../utils/diagnostic.ts'
import TableFooter from '../components/TableFooter.vue'
import {usePagination} from '../utils/pagination'
import { confirmAction } from '../utils/confirm'
import { captureUserActivity } from '../utils/userActivity'
import { computed, onMounted, ref, watch } from 'vue'
import BindingMatchDetails from '../components/BindingMatchDetails.vue'
import {
  bindingAll, bindingCreate, bindingUpdate, bindingDelete,
  applicationAll, bindingCheck, type AppBinding, type Application, type BindingMatch,
} from '../api/wcs'

const rows = ref<AppBinding[]>([])
const apps = ref<Application[]>([])
const error = ref('')
const editing = ref<AppBinding | null>(null)
const search = ref('')
const match = ref<BindingMatch | null>(null)
const checking = ref(false)
const saving = ref(false)
let checkGeneration = 0
watch(() => [editing.value?.upstream_app_id, editing.value?.downstream_app_id], () => { match.value = null; checkGeneration++; if (editing.value) checkMatch() })
async function checkMatch() {
  if (!editing.value?.upstream_app_id || !editing.value?.downstream_app_id) return
  const generation = ++checkGeneration
  match.value = null
  checking.value = true
  try {
    const checked = await bindingCheck(editing.value.upstream_app_id, editing.value.downstream_app_id)
    if (generation === checkGeneration) match.value = checked
  } catch (e: any) { if (generation === checkGeneration) error.value = e?.message || '匹配检查失败' }
  finally { if (generation === checkGeneration) checking.value = false }
}

function appLabel(id: number) {
  const a = apps.value.find((x) => x.id === id)
  return a ? `${a.app_name}（${a.app_code}）` : id
}
function appMatches(id: number, q: string) {
  const a = apps.value.find((x) => x.id === id)
  if (!a) return false
  return (a.app_name || '').toLowerCase().includes(q) || (a.app_code || '').toLowerCase().includes(q)
}

// 按应用搜索：匹配上位侧或下位侧应用的名称/编码。
const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return rows.value
  return rows.value.filter((b) => appMatches(b.upstream_app_id, q) || appMatches(b.downstream_app_id, q))
})

const {page,total,items}=usePagination(filtered)

async function load() {
  error.value = ''
  try {
    apps.value = await applicationAll()
    rows.value = await bindingAll()
  } catch (e: any) {
    error.value = e?.message || '加载失败'
  }
}

function openNew() {
  const up = apps.value[0]?.id || 0
  editing.value = {
    upstream_app_id: up,
    downstream_app_id: apps.value.find((a) => a.id !== up)?.id || 0,
    scope: 'dispatch', enabled: true, remark: '',
  }
}
function openEdit(b: AppBinding) {
  editing.value = { ...b }
}
async function save() {
  if (!editing.value) return
  if (editing.value.upstream_app_id === editing.value.downstream_app_id) {
    error.value = localIssue('SELF_BINDING', '不允许自绑定：应用不能指挥自己', '请选择不同的调用方与设备应用')
    return
  }
  try {
    saving.value = true
    const activity = captureUserActivity()
    await checkMatch()
    if (!match.value?.compatible) { error.value = localIssue('BINDING_POINTS', '请先修正请求与响应点位差异'); return }
    if (editing.value.id) await bindingUpdate(editing.value, activity)
    else await bindingCreate(editing.value, activity)
    editing.value = null
    await load()
  } catch (e: any) {
    error.value = e?.message || '保存失败'
  } finally { saving.value = false }
}
async function remove(b: AppBinding) {
  if (!b.id || !await confirmAction('删除该绑定？删除后该上位侧将无权指挥对应下位侧应用。')) return
  await bindingDelete(b.id)
  await load()
}

onMounted(load)
</script>

<template>
  <div>
    <div class="filter-bar"><label class="filter-field"><span>搜索应用</span><input v-model="search" placeholder="上位或下位应用名称、编码" @input="page=1" /></label><span class="spacer"/><RouterLink to="/binding-grant">批量授权</RouterLink><button @click="load">刷新</button><button class="primary" @click="openNew">新建绑定</button></div>
    <p class="hint">全部绑定明细（上位侧 → 下位侧），可手动新建/编辑/删除单条；批量按应用授权见「授权绑定」。自绑定被拒。</p>
    <p v-if="error" class="tag err">{{ error }}</p>

    <div class="panel table-panel">
      <table>
        <thead>
          <tr><th>上位侧应用</th><th>下位侧应用</th><th>范围</th><th>启用</th><th>备注</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="b in items" :key="b.id">
            <td>{{ appLabel(b.upstream_app_id) }}</td>
            <td>{{ appLabel(b.downstream_app_id) }}</td>
            <td><code>{{ b.scope }}</code></td>
            <td><span :class="['tag', b.enabled ? 'ok' : 'muted']">{{ b.enabled ? '启用' : '停用' }}</span></td>
            <td>{{ b.remark }}</td>
            <td>
              <button @click="openEdit(b)">编辑</button>
              <button class="danger" @click="remove(b)">删除</button>
            </td>
          </tr>
          <tr v-if="!filtered.length"><td colspan="6" style="color:var(--muted)">{{ search ? '无匹配的绑定' : '暂无数据' }}</td></tr>
        </tbody>
      </table><TableFooter v-model:page="page" :total="total" />
    </div>

    <div v-if="editing" class="modal-mask" @click.self="editing = null">
      <div v-modal class="panel modal">
        <h3>{{ editing.id ? '编辑绑定' : '新建绑定' }}</h3>
        <p v-if="error" class="tag err">{{ error }}</p>
        <div class="grid2">
          <div class="field">
            <label>上位侧应用</label>
            <select aria-label="上位侧应用" v-model="editing.upstream_app_id">
              <option v-for="a in apps" :key="a.id" :value="a.id">{{ a.app_name }}（{{ a.app_code }} · {{ a.direction }}）</option>
            </select>
          </div>
          <div class="field">
            <label>下位侧应用</label>
            <select aria-label="下位侧应用" v-model="editing.downstream_app_id">
              <option v-for="a in apps.filter((x) => x.id !== editing!.upstream_app_id)" :key="a.id" :value="a.id">{{ a.app_name }}（{{ a.app_code }} · {{ a.direction }}）</option>
            </select>
          </div>
          <div class="field">
            <label>权限范围</label>
            <select aria-label="权限范围" v-model="editing.scope">
              <option value="dispatch">dispatch（下发任务）</option>
              <option value="read">read（只读）</option>
              <option value="control">control（控制）</option>
            </select>
          </div>
          <div class="field">
            <label>启用</label>
            <select aria-label="启用" v-model="editing.enabled">
              <option :value="true">启用</option>
              <option :value="false">停用</option>
            </select>
          </div>
        </div>
        <BindingMatchDetails :match="match" :checking="checking" />
        <div class="field"><label>备注</label><input aria-label="备注" v-model="editing.remark" /></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editing = null">取消</button>
          <button :disabled="checking" @click="checkMatch">重新检查</button>
          <button class="accent" :disabled="saving || checking || !match?.compatible" @click="save">保存</button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.hint { color: var(--muted); font-size: 13px; margin: 4px 0 12px; }
</style>
