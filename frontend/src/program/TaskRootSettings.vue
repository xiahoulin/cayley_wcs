<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { post } from '../api/client'
import type { CallingApplication, ProgramNode, TaskContract, TaskContractField } from './model'

const props=defineProps<{node:ProgramNode;programId:string}>()
const external=defineModel<boolean>('external',{required:true})
const emit=defineEmits<{changed:[]}>()
const route=useRoute()
const applications=ref<CallingApplication[]>([])
const loadingApps=ref(false)
const appsError=ref('')
const refreshApps=ref(0)
const contracts=ref<TaskContract[]>([])
const error=ref('')
const owner=computed(()=>external.value?props.node.ownerAppId:props.node.protocolAppId)
const unavailable=computed(()=>owner.value&&!applications.value.some(app=>app.id===owner.value))
watch([()=>route.path,refreshApps],async ([path],_old,onCleanup)=>{
  if(path!=='/task')return
  let current=true
  onCleanup(()=>current=false)
  loadingApps.value=true
  appsError.value=''
  try{
    const result=await post<CallingApplication[]>('/program/task/applications')
    if(current)applications.value=result
  }catch(e){
    if(current){
      applications.value=[]
      appsError.value=e instanceof Error?e.message:String(e)
    }
  }finally{if(current)loadingApps.value=false}
},{immediate:true})
type DeviceChoice={protocolId:number;label:string}
const deviceChoices=ref<DeviceChoice[]>([])
const deviceChoicesError=ref('')
const choicesLoaded=ref(false)
const selectedDevice=computed(()=>props.node.protocolMode==='stacker'?props.node.protocolId:undefined)
const protocolValue=computed(()=>props.node.protocolMode==='stacker'
  ? (selectedDevice.value ? 'device/'+selectedDevice.value : '')
  : props.node.protocolCode ? `task/${props.node.protocolCode}` : '')
const stackerPoints=ref<TaskContractField[]>([])
const stackerError=ref('')
const selectedContract=computed(()=>contracts.value.find(c=>c.code===props.node.protocolCode))
const points=computed(()=>props.node.protocolMode==='stacker'?stackerPoints.value:selectedContract.value?.points||[])
watch([owner,()=>route.path],async ([appId,path],previous,onCleanup)=>{
  if(!previous || appId!==previous[0])deviceChoices.value=[]
  choicesLoaded.value=false
  deviceChoicesError.value=''
  if(path!=='/task'||!appId)return
  let current=true
  onCleanup(()=>current=false)
  try{
    const options=await post<DeviceChoice[]>('/program/task/contract/device-options',{appId})
    if(current){deviceChoices.value=options;choicesLoaded.value=true}
  }catch(e){if(current){deviceChoices.value=[];deviceChoicesError.value=e instanceof Error?e.message:String(e)}}
},{immediate:true})
watch([owner,()=>props.node.protocolMode,()=>props.node.protocolId,()=>route.path],async ([appId,mode,protocolId,path],_old,onCleanup)=>{
  stackerPoints.value=[]
  stackerError.value=''
  if(path!=='/task'||mode!=='stacker'||!appId||!protocolId)return
  let current=true
  onCleanup(()=>current=false)
  try{
    const fields=await post<TaskContractField[]>('/program/task/contract/stacker',{appId,protocolId})
    if(current)stackerPoints.value=fields
  }catch(e){if(current)stackerError.value=e instanceof Error?e.message:String(e)}
},{immediate:true})
watch([owner,()=>route.path],async ([id,path],_old,onCleanup)=>{
  if(path!=='/task')return
  contracts.value=[]
  error.value=''
  if(!id)return
  let current=true
  onCleanup(()=>current=false)
  try{
    const result=await post<TaskContract[]>('/program/task/contract/list',{appId:id})
    if(current)contracts.value=result
  }catch(e){if(current)error.value=e instanceof Error?e.message:String(e)}
},{immediate:true})

function resetPoints(){
  props.node.inputMappings={}
  props.node.outputMappings={}
}
function setMode(event:Event){
  const nextExternal=(event.target as HTMLSelectElement).value==='external'
  if(!nextExternal){
    props.node.protocolAppId??=props.node.ownerAppId
    props.node.ownerAppId=undefined
  }
  external.value=nextExternal
}
function setApplication(event:Event){
  const id=Number((event.target as HTMLSelectElement).value)||undefined
  const previous=props.node.protocolAppId??props.node.ownerAppId
  if(external.value)props.node.ownerAppId=id
  props.node.protocolAppId=id
  if(previous===id)return
  props.node.protocolMode=undefined
  props.node.protocolCode=undefined
  props.node.protocolId=undefined
  resetPoints()
}
function setProtocol(value:string){
  const device=deviceChoices.value.find(c=>'device/'+c.protocolId===value)
  const selected=contracts.value.find(c=>`task/${c.code}`===value)
  if(value && !device && !selected)return
  props.node.protocolMode=device?'stacker':selected?'task':undefined
  props.node.protocolCode=device?'stacker':selected?.code
  props.node.protocolId=device?.protocolId
  resetPoints()
  emit('changed')
}
function mapPoint(point:TaskContractField,event:Event){
  const key=point.direction==='request'?'inputMappings':'outputMappings'
  const dest=(event.target as HTMLInputElement).value.trim()
  const mapping=props.node[key]||{}
  if(dest)mapping[point.field_name]=dest
  else delete mapping[point.field_name]
  props.node[key]=mapping
}
function mapValue(point:TaskContractField){
  return props.node[point.direction==='request'?'inputMappings':'outputMappings']?.[point.field_name]||''
}
</script>

<template>
  <label>任务名称<input v-model.trim="node.taskName" maxlength="160" placeholder="沿用工程名称"></label>
  <label>调用方式
    <select aria-label="调用方式" :value="external?'external':'internal'" @change="setMode">
      <option value="internal">WCS 内部</option>
      <option value="external">外部访问</option>
    </select>
  </label>
  <label>{{external?'调用应用':'协议所属应用'}}
    <select :aria-label="external?'调用应用':'协议所属应用'" :value="owner||''"
      :disabled="loadingApps||(!applications.length&&(external||!owner))" @change="setApplication">
      <option value="" :disabled="external">{{loadingApps?'正在加载…':external?'请选择上位应用':'可选，按需使用任务协议'}}</option>
      <option v-if="unavailable" :value="owner" disabled>{{loadingApps||appsError?'当前应用':'原应用不可用'}} · #{{owner}}</option>
      <option v-for="app in applications" :key="app.id" :value="app.id">{{app.app_name}} · {{app.app_code}}</option>
    </select>
  </label>
  <div v-if="!loadingApps&&(external||appsError||unavailable)" class="app-help">
    <span v-if="appsError" role="alert" class="error">上位应用加载失败，{{appsError}}</span>
    <span v-else-if="!applications.length" role="status">暂无可用的上位应用。请到<RouterLink to="/application">应用管理</RouterLink>新建或启用「上位（对接应用）」。</span>
    <span v-else-if="unavailable" role="alert" class="error">原应用不可用，请重新选择或在<RouterLink to="/application">应用管理</RouterLink>中检查启用状态（WCS_UI_CALLER_UNAVAILABLE）。</span>
    <span v-else>只有选定的上位应用可以调用发布后的任务。</span>
    <button type="button" @click="refreshApps++">刷新应用</button>
  </div>
  <p v-if="!external&&programId&&node.taskCode" class="muted">如需停止已发布版本的外部调用，请在「任务发布」中下架。</p>
  <template v-if="!external||owner">
  <label v-if="external">对外任务编码<input v-model.trim="node.taskCode" maxlength="64" autocomplete="off" placeholder="例如 MOVE_01"></label>
  <label>任务协议
    <select aria-label="任务协议" :disabled="!owner" :value="protocolValue"
      @change="setProtocol(($event.target as HTMLSelectElement).value)">
      <option value="">请选择任务协议</option>
      <option v-if="selectedDevice&&!deviceChoices.some(c=>c.protocolId===selectedDevice)" :value="'device/'+selectedDevice" disabled>{{choicesLoaded||deviceChoicesError?'所选协议不可用':'正在读取所选协议…'}}</option>
      <option v-for="device in deviceChoices" :key="'device/'+device.protocolId" :value="'device/'+device.protocolId">{{device.label}}</option>
      <option v-for="contract in contracts" :key="`task/${contract.code}`" :value="`task/${contract.code}`">{{contract.name}}</option>
    </select>
  </label>
  <RouterLink v-if="owner&&node.protocolMode==='stacker'" :to="{path:'/protocol',query:{appId:owner,taskParameters:'0',programId}}">查看所属应用协议</RouterLink>
  <RouterLink v-else-if="owner" :to="{path:'/protocol',query:{appId:owner,taskParameters:'1',programId}}">维护任务参数点位</RouterLink>
  <p v-if="external" class="muted">填写编码、选择协议并添加至少一个步骤，保存后到「任务发布」发布。</p>
  <div v-if="node.protocolMode==='stacker'" role="group" aria-label="支持的堆垛机作业">
    <label v-for="(name,index) in ['入库','出库','移库']" :key="name">
      <input type="checkbox" :value="index+1" :checked="(node.supportedTaskTypes||[1,2,3]).includes(index+1)" @change="node.supportedTaskTypes=($event.target as HTMLInputElement).checked?[...(node.supportedTaskTypes||[1,2,3]),index+1]:(node.supportedTaskTypes||[1,2,3]).filter(type=>type!==index+1)">{{name}}
    </label>
  </div>
  <p v-if="error||deviceChoicesError||stackerError" role="alert" class="error">{{error||deviceChoicesError||stackerError}}</p>
  <table v-if="points.length">
    <thead><tr><th>点位</th><th>方向</th><th>类型</th><th>运行变量</th></tr></thead>
    <tbody>
      <tr v-for="point in points" :key="`${point.direction}:${point.field_name}`">
        <td>{{point.symbol_name!==point.field_name?point.symbol_name+' ':''}}{{point.field_name}}</td>
        <td>{{point.direction==='request'?'入参':'出参'}}</td><td>{{point.logical_type}}</td>
        <td><input :aria-label="point.field_name" :placeholder="'task.'+point.field_name" :value="mapValue(point)" @change="mapPoint(point,$event)"></td>
      </tr>
    </tbody>
  </table>
  </template>
</template>

<style scoped>
.app-help{display:flex;align-items:center;gap:8px;font-size:12px;color:var(--muted)}
.app-help span{flex:1}
.app-help button{flex:none;font-size:12px;padding:4px 8px}
</style>
