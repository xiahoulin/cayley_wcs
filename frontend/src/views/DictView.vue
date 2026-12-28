<script setup lang="ts">
import { localIssue } from '../utils/diagnostic.ts'
import { confirmAction } from '../utils/confirm'
import { onMounted, ref } from 'vue'
import {
  dictTypeList, dictTypeCreate, dictTypeUpdate, dictTypeDelete,
  dictItems, dictItemCreate, dictItemUpdate, dictItemDelete,
  type DictType, type DictItem,
} from '../api/wcs'

const types = ref<DictType[]>([])
const items = ref<DictItem[]>([])
const current = ref<DictType | null>(null)
const error = ref('')

const editingType = ref<DictType | null>(null)
const editingItem = ref<DictItem | null>(null)

async function loadTypes() {
  error.value = ''
  try {
    types.value = await dictTypeList()
    if (!current.value && types.value.length) select(types.value[0])
  } catch (e: any) { error.value = e?.message || '加载失败' }
}
async function select(t: DictType) {
  current.value = t
  try { items.value = await dictItems(t.type_code) } catch (e: any) { error.value = e?.message || '加载明细失败' }
}

function newType() { error.value = ''; editingType.value = { type_code: '', type_name: '', sort: 0 } }
function editType(t: DictType) { error.value = ''; editingType.value = { ...t } }
async function saveType() {
  if (!editingType.value) return
  error.value = ''
  if (!editingType.value.type_code?.trim() || !editingType.value.type_name?.trim()) { error.value = localIssue('DICT_TYPE_REQUIRED', '类型编码和类型名称必填'); return }
  try {
    if (editingType.value.id) await dictTypeUpdate(editingType.value)
    else await dictTypeCreate(editingType.value)
    editingType.value = null
    await loadTypes()
  } catch (e: any) { error.value = e?.message || '保存失败' }
}
async function removeType(t: DictType) {
  if (!t.id || !await confirmAction(`删除字典类型「${t.type_name}」及其全部项？`)) return
  try {
    await dictTypeDelete(t.id)
    if (current.value?.id === t.id) { current.value = null; items.value = [] }
    await loadTypes()
  } catch (e: any) { error.value = e?.message || '删除失败' }
}

function newItem() {
  if (!current.value) return
  error.value = ''
  editingItem.value = { type_code: current.value.type_code, item_code: '', item_name: '', item_value: '', sort: 0 }
}
function editItem(i: DictItem) { error.value = ''; editingItem.value = { ...i } }
async function saveItem() {
  if (!editingItem.value) return
  error.value = ''
  if (!editingItem.value.item_code?.trim() || !editingItem.value.item_name?.trim()) { error.value = localIssue('DICT_ITEM_REQUIRED', '字典项编码和字典项名称必填'); return }
  try {
    if (editingItem.value.id) await dictItemUpdate(editingItem.value)
    else await dictItemCreate(editingItem.value)
    editingItem.value = null
    if (current.value) await select(current.value)
  } catch (e: any) { error.value = e?.message || '保存失败' }
}
async function removeItem(i: DictItem) {
  if (!i.id || !await confirmAction(`删除字典项「${i.item_name}」？`)) return
  try {
    await dictItemDelete(i.id)
    if (current.value) await select(current.value)
  } catch (e: any) { error.value = e?.message || '删除失败' }
}

onMounted(loadTypes)
</script>

<template>
  <div>
    <div class="toolbar">

      <span class="spacer"></span>
      <button @click="loadTypes">刷新</button>
    </div>
    <p v-if="error" class="tag err">{{ error }}</p>

    <div class="dict-layout">
      <div class="panel">
        <div class="pane-head">
          <strong>字典类型</strong><span class="spacer"></span>
          <button class="primary" @click="newType">+ 类型</button>
        </div>
        <div class="dict-types"><div v-for="t in types" :key="t.id" class="dict-type" :class="{active:current?.id===t.id}"><button class="type-select" @click="select(t)"><strong>{{t.type_name}}</strong><small>{{t.type_code}}</small></button><div class="type-actions"><button @click="editType(t)">编辑</button><button class="danger" @click="removeType(t)">删除</button></div></div><p v-if="!types.length" class="empty-state">暂无字典类型</p></div>

      </div>

      <div class="panel">
        <div class="pane-head">
          <strong>字典项<span v-if="current" class="muted"> · {{ current.type_name }}</span></strong>
          <span class="spacer"></span>
          <button class="primary" :disabled="!current" @click="newItem">+ 字典项</button>
        </div>
        <table>
          <thead><tr><th>编码</th><th>名称</th><th>值</th><th>排序</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="i in items" :key="i.id">
              <td><code>{{ i.item_code }}</code></td>
              <td>{{ i.item_name }}</td>
              <td>{{ i.item_value }}</td>
              <td>{{ i.sort }}</td>
              <td>
                <button @click="editItem(i)">编辑</button>
                <button class="danger" @click="removeItem(i)">删除</button>
              </td>
            </tr>
            <tr v-if="!items.length"><td colspan="5" style="color:var(--muted)">{{ current ? '该类型暂无字典项' : '请选择左侧类型' }}</td></tr>
          </tbody>
        </table>
      </div>
    </div>

    <div v-if="editingType" class="modal-mask" @click.self="editingType = null">
      <div v-modal class="panel modal">
        <h3>{{ editingType.id ? '编辑字典类型' : '新建字典类型' }}</h3>
        <p v-if="error" class="tag err" role="alert">{{ error }}</p>
        <div class="grid2">
          <div class="field"><label>类型编码</label><input aria-label="类型编码" v-model="editingType.type_code" :readonly="!!editingType.id" /></div>
          <div class="field"><label>类型名称</label><input aria-label="类型名称" v-model="editingType.type_name" /></div>
          <div class="field"><label>排序</label><input aria-label="排序" v-model.number="editingType.sort" type="number" /></div>
        </div>
        <div class="field"><label>备注</label><input aria-label="备注" v-model="editingType.remark" /></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editingType = null">取消</button>
          <button class="accent" @click="saveType">保存</button>
        </div>
      </div>
    </div>

    <div v-if="editingItem" class="modal-mask" @click.self="editingItem = null">
      <div v-modal class="panel modal">
        <h3>{{ editingItem.id ? '编辑字典项' : '新建字典项' }}</h3>
        <p v-if="error" class="tag err" role="alert">{{ error }}</p>
        <div class="grid2">
          <div class="field"><label>字典项编码</label><input aria-label="字典项编码" v-model="editingItem.item_code" /></div>
          <div class="field"><label>字典项名称</label><input aria-label="字典项名称" v-model="editingItem.item_name" /></div>
          <div class="field"><label>值</label><input aria-label="值" v-model="editingItem.item_value" /></div>
          <div class="field"><label>排序</label><input aria-label="排序" v-model.number="editingItem.sort" type="number" /></div>
        </div>
        <div class="field"><label>备注</label><input aria-label="备注" v-model="editingItem.remark" /></div>
        <div class="toolbar" style="margin-top:8px">
          <span class="spacer"></span>
          <button @click="editingItem = null">取消</button>
          <button class="accent" @click="saveItem">保存</button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.dict-types{padding:12px}.dict-type{padding:8px 12px;border-radius:4px;margin-bottom:8px}.dict-type.active{background:var(--primary-soft)}.type-select{display:flex;flex-direction:column;align-items:flex-start;gap:4px;background:none;border:0;padding:4px 0;width:100%;white-space:normal}.type-select strong{font-weight:500}.type-select small{font-size:12px;color:var(--muted)}.type-actions{display:flex;gap:12px}.type-actions button{background:none;border:0;padding:0;min-height:24px;font-size:12px;color:var(--primary-text)}.type-actions button.danger{color:var(--err)}.dict-layout>.panel:last-child{padding:0 16px 16px}

.dict-layout { display: grid; grid-template-columns: 280px minmax(0,1fr); gap: 20px; align-items: start; }
.pane-head { display: flex; align-items: center; gap: 8px; padding: 10px 12px; border-bottom: 1px solid var(--border); }
.selrow td { background: var(--selected) !important; }
.muted { color: var(--muted); font-weight: 400; }
@media(max-width:950px){.dict-layout{grid-template-columns:220px minmax(0,1fr)}}@media(max-width:700px){.dict-layout{grid-template-columns:1fr}}
</style>
