<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { post } from '../api/client'
import { parsePointJson, parsePointObject } from '../utils/pointJson'
import { pretty, type TaskContract, type TaskContractField } from './model'

const props=defineProps<{appId:number;programId?:string}>()
const contracts=ref<TaskContract[]>([])
const errors=ref('')
const loaded=ref(false)
const busy=ref(false)
type DraftPoint=TaskContractField & {defaultText:string;constraintsText:string}
const draft=reactive({code:'',name:'',points:[] as DraftPoint[]})
const editing=ref(false),existing=ref(false)

async function load(){
  const appId=props.appId
  loaded.value=false
  errors.value=''
  try {
    const rows=await post<TaskContract[]>('/program/task/contract/list',{appId})
    if(appId!==props.appId)return
    contracts.value=rows
    loaded.value=true
  } catch(e) {
    if(appId===props.appId)errors.value=e instanceof Error?e.message:String(e)
  }
}
watch(()=>props.appId,()=>{
  contracts.value=[]
  editing.value=false
  void load()
},{immediate:true})

function edit(value?:TaskContract,copy=false){
  existing.value=!!value&&!copy
  draft.code=copy?'':value?.code||''
  draft.name=copy?((value?.name||'')+' 副本'):value?.name||''
  draft.points=(value?.points||[]).map(p=>({...p,
    defaultText:p.default_value==null?'':pretty(p.default_value),constraintsText:pretty(p.constraints||{})}))
  errors.value=''
  editing.value=true
}
function addPoint(){
  draft.points.push({field_name:'',symbol_name:'',direction:'request',logical_type:'INT16',required:true,nullable:false,
    defaultText:'',constraintsText:'{}',description:''})
}
async function save(){
  if(busy.value)return
  busy.value=true
  errors.value=''
  try{
    const points=draft.points.map(({defaultText,constraintsText,...p})=>({...p,
      default_value:defaultText.trim()?parsePointJson(defaultText):null,
      constraints:parsePointObject(constraintsText)}))
    await post<TaskContract>('/program/task/contract/save',{appId:props.appId,code:draft.code,name:draft.name,points,action:existing.value?'update':'create'})
    editing.value=false
    await load()
  }catch(e){errors.value=e instanceof Error?e.message:String(e)}
  finally{busy.value=false}
}
</script>

<template>
  <section class="panel task-contracts" aria-label="任务参数点位">
    <div class="toolbar">
      <h3>任务参数点位</h3>
      <span class="spacer"></span>
      <RouterLink v-if="programId!==undefined" :to="{path:'/task',query:{programId}}">返回任务编排</RouterLink>
      <button v-if="loaded" :disabled="busy" @click="edit()">新建任务协议</button>
    </div>
    <p v-if="errors" role="alert" class="tag err">{{errors}}</p>
    <table v-if="loaded&&!editing">
      <thead><tr><th>协议编码</th><th>名称</th><th>点位数</th><th>操作</th></tr></thead>
      <tbody>
        <tr v-for="p in contracts" :key="p.code"><td>{{p.code}}</td><td>{{p.name}}</td><td>{{p.points.length}}</td><td><button @click="edit(p)">编辑</button><button @click="edit(p,true)">复制</button></td></tr>
        <tr v-if="contracts.length===0"><td colspan="4">暂无任务协议</td></tr>
      </tbody>
    </table>
    <form v-if="editing" @submit.prevent="save">
      <div class="grid2">
        <label>协议编码<input v-model.trim="draft.code" :disabled="existing" maxlength="64" required></label>
        <label>协议名称<input v-model.trim="draft.name" maxlength="160" required></label>
      </div>
      <fieldset v-for="(p,i) in draft.points" :key="i" :disabled="busy">
        <legend>点位 {{i+1}}</legend>
        <div class="grid2">
          <label>字段编码<input v-model.trim="p.field_name" maxlength="64" required></label>
          <label>点位名称<input v-model.trim="p.symbol_name" maxlength="160"></label>
          <label>方向<select v-model="p.direction"><option value="request">入参</option><option value="response">出参</option></select></label>
          <label>逻辑类型<input v-model.trim="p.logical_type" required></label>
          <label><input v-model="p.required" type="checkbox">必填</label>
          <label><input v-model="p.nullable" type="checkbox">允许空值</label>
          <label>默认值（JSON）<input v-model="p.defaultText"></label>
          <label>值域、枚举、单位（JSON）<input v-model="p.constraintsText" placeholder='{"min":1,"max":7}'></label>
          <label>说明<input v-model="p.description"></label>
        </div>
        <button type="button" @click="draft.points.splice(i,1)">移除此点位</button>
      </fieldset>
      <div class="toolbar">
        <button type="button" :disabled="busy" @click="addPoint">新增点位</button>
        <span class="spacer"></span>
        <button type="button" :disabled="busy" @click="editing=false">取消</button>
        <button type="submit" class="primary" :disabled="busy">保存</button>
      </div>
    </form>
  </section>
</template>

<style scoped>
.task-contracts { margin-bottom: 12px; }
.task-contracts form,.task-contracts fieldset { display:grid; gap:8px; padding:12px; }
.task-contracts label { display:grid; gap:4px; align-items:start; }
</style>
