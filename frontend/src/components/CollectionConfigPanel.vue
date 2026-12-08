<script setup lang="ts">
import {computed,onMounted,onUnmounted,ref} from 'vue'
import ApplicationContext from './ApplicationContext.vue'
import ProtocolPointEditor from './ProtocolPointEditor.vue'
import {collectionConfiguration,saveCollectionConfiguration,type CollectionConfiguration,type CollectionBinding} from '../api/collection'
import {applicationState,type ApplicationState} from '../api/deviceState'
import {protocolDetail,protocolPointDelete,type Protocol,type ProtocolPoint} from '../api/wcs'
import {confirmAction} from '../utils/confirm'
import {qualityLabel,pointReadingLabel,pointValueLabel} from '../utils/statePoints'

const props=defineProps<{appId:number;appName?:string}>(),emit=defineEmits<{close:[];saved:[]}>()
const config=ref<CollectionConfiguration>(),selectedProtocol=ref(0),state=ref<ApplicationState>(),error=ref(''),notice=ref(''),busy=ref(false),dirty=ref(false),search=ref('')
const pointDraft=ref<ProtocolPoint>(),pointProtocol=ref<Protocol>()
const protocol=computed(()=>config.value?.protocols.find(p=>p.id===selectedProtocol.value))
const binding=computed(()=>config.value?.bindings.find(b=>b.protocol_id===selectedProtocol.value))
const points=computed(()=>(protocol.value?.points||[]).filter(p=>(p.field_name+' '+p.symbol_name+' '+p.address).toLowerCase().includes(search.value.toLowerCase())))
let stopped=false,timer:ReturnType<typeof setInterval>|undefined,refreshing=false
async function load(preserve=false){try{
 const next=await collectionConfiguration(props.appId);if(stopped)return
 if(preserve&&config.value){next.bindings=config.value.bindings;next.displayPointIds=config.value.displayPointIds;next.epoch=config.value.epoch}
 config.value=next;if(!selectedProtocol.value)selectedProtocol.value=next.bindings[0]?.protocol_id||next.protocols[0]?.id||0
}catch(e){error.value=e instanceof Error?e.message:String(e)}}
async function refresh(){if(refreshing||stopped)return;refreshing=true;try{const next=await applicationState(props.appId);if(!stopped)state.value=next}catch{}finally{refreshing=false}}
function select(id:number){selectedProtocol.value=id;search.value='';notice.value=''}
function add(){const p=protocol.value;if(!config.value||!p?.collectable||binding.value)return
 const source:CollectionBinding={protocol_id:p.id,operation_key:'read',acquisition_mode:p.modes[0]||'POLL',interval_ms:Math.max(1000,p.minIntervalMs||500),enabled:true,pointIds:p.points.filter(point=>point.direction==='response').map(point=>point.id!)}
 config.value.bindings.push(source);dirty.value=true
}
function remove(){if(!config.value||!binding.value||!protocol.value)return
 const ids=new Set(protocol.value.points.map(p=>p.id));config.value.displayPointIds=config.value.displayPointIds.filter(id=>!ids.has(id));config.value.bindings=config.value.bindings.filter(b=>b.protocol_id!==selectedProtocol.value);dirty.value=true
}
function collect(point:ProtocolPoint,checked:boolean){if(!binding.value||!config.value||!point.id)return
 if(checked)binding.value.pointIds=[...new Set([...binding.value.pointIds,point.id])]
 else{binding.value.pointIds=binding.value.pointIds.filter(id=>id!==point.id);config.value.displayPointIds=config.value.displayPointIds.filter(id=>id!==point.id)}
 if(!binding.value.pointIds.length)binding.value.enabled=false;dirty.value=true
}
function all(checked:boolean){if(!protocol.value)return;for(const point of protocol.value.points.filter(p=>p.direction==='response'))collect(point,checked)}
function display(point:ProtocolPoint,checked:boolean){if(!config.value||!point.id)return;config.value.displayPointIds=checked?[...new Set([...config.value.displayPointIds,point.id])]:config.value.displayPointIds.filter(id=>id!==point.id);dirty.value=true}
function toggleEnabled(){if(!binding.value?.enabled&&config.value&&protocol.value){const ids=new Set(protocol.value.points.map(p=>p.id));config.value.displayPointIds=config.value.displayPointIds.filter(id=>!ids.has(id))}dirty.value=true}
async function save(){if(!config.value||busy.value)return;busy.value=true;error.value='';try{
 config.value=await saveCollectionConfiguration(config.value);dirty.value=false;notice.value='采集配置已保存，新的采集计划已生效。';emit('saved');await refresh()
}catch(e){error.value=e instanceof Error?e.message:String(e)}finally{busy.value=false}}
async function close(){if(busy.value)return;if(dirty.value&&!await confirmAction('采集配置尚未保存，确认关闭？'))return;emit('close')}
async function edit(point?:ProtocolPoint){if(!protocol.value)return;error.value='';try{
 pointProtocol.value=await protocolDetail(protocol.value.id)
 pointDraft.value=point||{protocol_id:protocol.value.id,field_name:'',symbol_name:'',address:'',value_range:'',data_type:'BOOL',logical_type:'BOOL',template_code:protocol.value.points[0]?.template_code||'stacker',template_version:protocol.value.points[0]?.template_version||1,direction:'response',point_scope:'business',operation:'result',required:true,nullable:false,constraints:{},sort:protocol.value.points.length,scale:1}
}catch(e){error.value=e instanceof Error?e.message:String(e)}}
async function deleted(point:ProtocolPoint){if(!point.id||!await confirmAction(`删除协议点位「${point.symbol_name||point.field_name}」？已被采集或任务引用的点位需要先解除引用。`))return
 try{await protocolPointDelete(point.id,point.row_version??0);await load(true);notice.value='协议点位已删除。'}catch(e){error.value=e instanceof Error?e.message:String(e)}}
async function pointSaved(){pointDraft.value=undefined;await load(true);await refresh();notice.value='协议点位已保存，采集勾选保持。'}
const current=(point:ProtocolPoint)=>state.value?.points.find(p=>p.pointId===point.id || !p.pointId&&p.field===point.field_name)
function currentValue(point: ProtocolPoint) {
  const sample = current(point)
  if (sample?.quality !== 'GOOD') return qualityLabel(sample?.quality || 'UNKNOWN')
  return state.value?.deviceType === 'agv' ? pointReadingLabel(sample) : pointValueLabel(sample)
}
onMounted(async()=>{await load();await refresh();timer=setInterval(refresh,2000)})
onUnmounted(()=>{stopped=true;if(timer)clearInterval(timer)})
</script>

<template>
 <div class="modal-mask collection-mask" @click.self="close"><section v-modal class="panel modal collection-modal" role="dialog" aria-label="应用采集配置">
  <div class="toolbar collection-header"><h3>应用采集配置<ApplicationContext :name="config?.appName||appName" heading /></h3><span class="spacer"/><button :disabled="busy" @click="close">关闭</button></div>
  <p v-if="error" role="alert" class="tag err collection-message">{{error}}</p><p v-if="notice" role="status" class="tag ok collection-message">{{notice}}</p>
  <div v-if="config" class="collection-layout">
   <aside class="collection-sources"><div class="source-heading"><strong>已配置采集协议</strong><span>{{config.bindings.length}}</span></div>
    <button v-for="source in config.bindings" :key="source.protocol_id" class="source-row" :class="{active:selectedProtocol===source.protocol_id}" @click="select(source.protocol_id)">
     <strong>{{config.protocols.find(p=>p.id===source.protocol_id)?.name||source.protocol_id}}</strong><small>{{source.enabled?'已启用':'未启用'}} · {{source.acquisition_mode==='POLL'?'轮询':'订阅接收'}} · {{source.interval_ms}} ms</small><small>{{source.pointIds.length}} 个采集点位</small>
    </button><p v-if="!config.bindings.length" class="muted">尚未配置采集协议。</p>
    <p class="collection-help">从右侧选择协议并加入采集。导航、写入等设备动作不能加入周期采集。</p>
   </aside>
   <main class="collection-main"><div class="collection-controls">
    <label class="field">应用所属协议<select v-model.number="selectedProtocol" aria-label="采集协议"><option v-for="p in config.protocols" :key="p.id" :value="p.id">{{p.name}}</option></select></label>
    <button v-if="!binding" class="accent" :disabled="!protocol?.collectable||busy" @click="add">加入采集</button><button v-else class="danger" :disabled="busy" @click="remove">移出采集</button>
   </div>
   <p v-if="protocol&&!protocol.collectable" class="tag warn">{{protocol.reason}}</p>
   <div v-if="binding" class="binding-options">
    <label><input v-model="binding.enabled" type="checkbox" aria-label="启用采集" @change="toggleEnabled"/> 启用采集</label>
    <label class="field">采集方式<select v-model="binding.acquisition_mode" aria-label="采集方式" @change="dirty=true"><option v-for="mode in protocol?.modes" :key="mode" :value="mode">{{mode==='POLL'?'周期轮询':'订阅接收'}}</option></select></label>
    <label class="field">采集间隔（ms）<input v-model.number="binding.interval_ms" aria-label="采集间隔（ms）" type="number" :min="protocol?.minIntervalMs||500" max="3600000" @input="dirty=true"/></label>
   </div>
   <div class="toolbar points-toolbar"><input v-model="search" aria-label="搜索采集点位" placeholder="搜索名称、字段或地址"/><span class="spacer"/><button :disabled="!binding||busy" @click="all(true)">全选采集</button><button :disabled="!binding||busy" @click="all(false)">取消全选</button><button :disabled="!protocol||busy" @click="edit()">新增协议点位</button></div>
   <div class="collection-point-table"><table><thead><tr><th>采集</th><th>展示</th><th>协议点位</th><th>地址 / 类型</th><th>当前值</th><th>操作</th></tr></thead><tbody>
    <tr v-for="point in points" :key="point.id"><td><input type="checkbox" :aria-label="'采集 '+point.field_name" :checked="binding?.pointIds.includes(point.id!)" :disabled="!binding||point.direction!=='response'||busy" @change="collect(point,($event.target as HTMLInputElement).checked)"/></td>
     <td><input type="checkbox" :aria-label="'展示 '+point.field_name" :checked="config.displayPointIds.includes(point.id!)" :disabled="!binding?.enabled||!binding.pointIds.includes(point.id!)||busy" @change="display(point,($event.target as HTMLInputElement).checked)"/></td>
     <td><strong>{{point.symbol_name||point.field_name}}</strong><small>{{point.field_name}} · {{point.direction==='response'?'响应':'请求'}} · {{point.point_scope==='internal'?'内部诊断':'业务点位'}}</small></td>
     <td><code>{{point.address}}</code><small>{{point.logical_type||point.data_type}}</small></td><td class="collection-value" :class="{ 'agv-reading': state?.deviceType === 'agv' }" :title="currentValue(point)">{{currentValue(point)}}</td>
     <td class="actions"><button @click="edit(point)">编辑</button><button class="danger" @click="deleted(point)">删除点位</button></td></tr>
    <tr v-if="!points.length"><td colspan="6" class="empty-state">暂无协议点位</td></tr>
   </tbody></table></div>
   <p v-if="protocol?.points.some(p=>p.template_code==='sensor_gateway')" class="collection-help">共享网关每轮统一读取振动、噪声和红外温度；勾选决定回传的逻辑点位与看板展示。振动点位内保留全部 10 项指标，测量质量分别显示。</p>
   <p v-else class="collection-help">“采集”决定读取范围，“展示”保存到你的看板设置。移出采集会保留协议点位；编辑和删除直接维护原协议点位。</p>
   </main>
  </div>
  <div class="toolbar collection-footer"><span class="muted">{{dirty?'有未保存的修改':'采集点位引用原协议定义'}}</span><span class="spacer"/><button :disabled="busy" @click="close">取消</button><button class="accent" :disabled="busy||!config" @click="save">{{busy?'保存中…':'保存采集配置'}}</button></div>
 </section></div>
 <ProtocolPointEditor v-if="pointDraft&&pointProtocol" :protocol="pointProtocol" :point="pointDraft" :app-name="config?.appName||appName" @close="pointDraft=undefined" @saved="pointSaved"/>
</template>

<style scoped>
.collection-mask{z-index:110}.collection-modal{width:min(1320px,96vw)}.collection-header{margin-bottom:16px}.collection-message{display:block;margin:10px 0}.collection-layout{display:grid;grid-template-columns:260px minmax(0,1fr);gap:20px;min-height:430px}.collection-sources{border-right:1px solid var(--border);padding-right:16px}.source-heading{display:flex;justify-content:space-between;margin-bottom:12px}.source-row{display:flex;flex-direction:column;align-items:flex-start;gap:6px;width:100%;padding:12px;margin:0 0 8px;text-align:left;white-space:normal}.source-row.active{border-color:var(--primary);background:var(--primary-soft,#eef5ff)}small{display:block;color:var(--muted);font-size:12px;margin-top:4px}.collection-main{min-width:0}.collection-controls{display:flex;gap:12px;align-items:flex-end;margin-bottom:16px}.collection-controls .field{flex:1}.binding-options{display:flex;align-items:center;gap:20px;padding:12px 0 16px}.binding-options .field{flex:1}.points-toolbar{margin-bottom:10px}.points-toolbar>input{max-width:280px}.collection-point-table{overflow:auto;max-height:440px;border:1px solid var(--border);border-radius:6px}.collection-point-table table{width:100%;min-width:660px}.collection-value{max-width:180px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.collection-help{color:var(--muted);font-size:12px;line-height:1.8;margin:12px 0}.collection-footer{padding-top:16px;margin-top:16px;border-top:1px solid var(--border)}input[type=checkbox]{width:16px;height:16px}.actions{white-space:nowrap}@media(max-width:900px){.collection-layout{grid-template-columns:1fr}.collection-sources{border-right:0;padding:0}.source-row{width:auto;display:inline-flex;margin-right:8px}.binding-options{flex-wrap:wrap}.collection-controls{flex-wrap:wrap}}
.collection-value.agv-reading { white-space: normal; overflow-wrap: anywhere; }
</style>
