<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { post } from '../api/client'
import type { CallingApplication, ProgramNode, TaskContract, TaskContractField } from './model'

const props=defineProps<{node:ProgramNode;applications:CallingApplication[];programId:string}>()
const emit=defineEmits<{changed:[]}>()
const route=useRoute()
const contracts=ref<TaskContract[]>([])
const error=ref('')
const owner=computed(()=>props.node.ownerAppId||props.node.protocolAppId)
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
function setCaller(event:Event){
  props.node.ownerAppId=Number((event.target as HTMLSelectElement).value)||undefined
  if(props.node.ownerAppId&&props.node.ownerAppId!==props.node.protocolAppId){
    props.node.protocolAppId=props.node.ownerAppId
    props.node.protocolMode=undefined
    props.node.protocolCode=undefined
    props.node.protocolId=undefined
    resetPoints()
  }
}
function setProtocolOwner(event:Event){
  props.node.protocolAppId=Number((event.target as HTMLSelectElement).value)||undefined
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
  <label>谁可以调用
    <select :value="node.ownerAppId||''" @change="setCaller">
      <option value="">留空 · WCS 内部</option>
      <option v-for="app in applications" :key="app.id" :value="app.id">{{app.app_name}} · {{app.app_code}}</option>
    </select>
  </label>
  <label v-if="!node.ownerAppId">协议所属应用
    <select :value="node.protocolAppId||''" @change="setProtocolOwner">
      <option value="">请选择应用</option>
      <option v-for="app in applications" :key="app.id" :value="app.id">{{app.app_name}}</option>
    </select>
  </label>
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
  <label v-if="node.ownerAppId">对外任务编码<input v-model.trim="node.taskCode" maxlength="64" autocomplete="off"></label>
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
