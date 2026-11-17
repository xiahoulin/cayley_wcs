<script setup lang="ts">
import DesignIcon from '../components/DesignIcon.vue'
import { computed,onMounted,ref } from 'vue'
import {post} from '../api/client'
import {parsePointJson} from '../utils/pointJson'
import {pretty,type Program} from '../program/model'
import { confirmAction } from '../utils/confirm'
import TableFooter from '../components/TableFooter.vue'
import { usePagination } from '../utils/pagination'
interface Parameter{name:string;value_type:string;value:unknown;version:number}
const loading=ref(true),editing=ref(false)
const programs=ref<Program[]>([]),scope=ref('system'),rows=ref<Parameter[]>([]),error=ref(''),notice=ref(''),name=ref(''),type=ref('number'),value=ref('0'),version=ref(0),search=ref('')
const filtered=computed(()=>rows.value.filter(p=>(p.name+' '+pretty(p.value)).toLowerCase().includes(search.value.toLowerCase())))
const {page,total,items}=usePagination(filtered)
function reset(){name.value='';type.value='number';value.value='0';version.value=0}
function create(){reset();editing.value=true;error.value=''}
function edit(p:Parameter){name.value=p.name;type.value=p.value_type;value.value=p.value_type==='string'?String(p.value):pretty(p.value);version.value=p.version;editing.value=true;error.value=''}
async function load(){loading.value=true;rows.value=[];reset();try{rows.value=await post<Parameter[]>('/program/parameters',{scopeId:scope.value})}catch(e:any){error.value=e.message}finally{loading.value=false}}
async function save(){loading.value=true;error.value='';try{await post('/program/parameter/save',{scopeId:scope.value,name:name.value,type:type.value,value:type.value==='string'?value.value:parsePointJson(value.value),version:version.value});notice.value='参数已保存';editing.value=false;await load()}catch(e:any){error.value=e.message}finally{loading.value=false}}
async function remove(p:Parameter){if(!await confirmAction('删除该参数？仍引用它的程序会报告缺少参数。'))return;try{await post('/program/parameter/delete',{scopeId:scope.value,name:p.name,version:p.version});await load()}catch(e:any){error.value=e.message}}
onMounted(async()=>{try{programs.value=await post<Program[]>('/program/list');await load()}catch(e:any){error.value=e.message;loading.value=false}})
</script>
<template><div class="parameters">
  <div class="filter-bar"><label class="filter-field"><span>参数作用域</span><select v-model="scope" :disabled="loading" @change="page=1;load()"><option value="system">系统参数 · system</option><option v-for="p in programs" :key="p.id" :value="p.id">任务参数 · {{p.name}}</option></select></label><label class="filter-field"><span>搜索</span><input v-model="search" placeholder="参数名称或当前值" @input="page=1" /></label><span class="spacer"/><button :disabled="loading" @click="load">刷新</button><button class="primary" :disabled="loading" @click="create">新建参数</button></div>
  <p v-if="error&&!editing" role="alert" class="tag err">{{error}}</p><p v-if="notice" role="status" class="tag ok">{{notice}}</p>
  <p class="info-banner"><DesignIcon name="parameters/imgFrame14" />{{scope==='system'?'系统参数在当前租户内共享，运行到检查点时读取最新值；并发写入冲突会明确报错。':'任务参数按程序维护默认值，每次运行独立保存。修改默认值不会覆盖运行中的任务。'}}</p>
  <div class="panel table-panel"><table><thead><tr><th>参数名</th><th>类型</th><th>当前值</th><th>作用域</th><th>操作</th></tr></thead><tbody><tr v-for="p in items" :key="p.name"><td><code>{{scope==='system'?'system':'task'}}.{{p.name}}</code></td><td><span class="tag info">{{p.value_type}}</span></td><td><pre>{{pretty(p.value)}}</pre></td><td>{{scope==='system'?'系统共享':'程序默认'}}<small>修订 {{p.version}}</small></td><td><button @click="edit(p)">编辑</button><button class="danger" @click="remove(p)">删除</button></td></tr><tr v-if="!items.length"><td colspan="5" class="empty-state">{{loading?'正在加载参数…':'暂无符合条件的参数'}}</td></tr></tbody></table><TableFooter v-model:page="page" :total="total" /></div>
  <div v-if="editing" class="modal-mask" @click.self="!loading&&(editing=false)"><form v-modal class="panel modal" role="dialog" aria-modal="true" :aria-label="version?'编辑参数':'新建参数'" @submit.prevent="save"><h3>{{version?'编辑参数':'新建参数'}}</h3><p v-if="error" role="alert" class="tag err">{{error}}</p><fieldset :disabled="loading"><div class="grid2"><label class="field">参数名<input v-model="name" :disabled="version>0" required pattern="[A-Za-z_][A-Za-z0-9_]*" placeholder="letters_numbers_underscore" /></label><label class="field">类型<select v-model="type"><option v-for="t in ['number','string','boolean','json']" :key="t">{{t}}</option></select></label></div><label class="field">值<textarea v-model="value" rows="4" :placeholder="type==='string'?'直接输入字符串':'JSON 值，例如 5 / true / 对象'" /></label><p class="form-help">{{scope==='system'?'系统参数持久保存，多任务共享。':'只维护本程序的默认参数，运行启动后各自独立。'}}</p></fieldset><div class="toolbar footer"><span class="spacer"/><button type="button" :disabled="loading" @click="editing=false">取消</button><button class="primary" :disabled="loading" type="submit">{{loading?'保存中…':'保存'}}</button></div></form></div>
</div></template>
<style scoped>fieldset{border:0;margin:0;padding:0}label.field{display:grid;gap:6px}pre{max-width:480px}.modal textarea{min-height:120px}</style>
