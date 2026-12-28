<script setup lang="ts">
import { localIssue } from '../utils/diagnostic.ts'
import {ref,onMounted} from 'vue'
import ApplicationContext from './ApplicationContext.vue'
import PointTypeSelect from './PointTypeSelect.vue'
import PointConstraintsEditor from './PointConstraintsEditor.vue'
import {logicalPointTypes} from '../utils/pointTypes'
import {parsePointObject,parsePointJson} from '../utils/pointJson'
import {protocolPointCreate,protocolPointUpdate,protocolTypeOptions,type Protocol,type ProtocolPoint} from '../api/wcs'
const props=defineProps<{protocol:Protocol;point:ProtocolPoint;appName?:string;readonly?:boolean}>()
const emit=defineEmits<{close:[];saved:[]}>()
const pointEditing=ref<ProtocolPoint>(JSON.parse(JSON.stringify(props.point))),pointError=ref(''),busy=ref(false)
const defaultText=ref(props.point.default_value==null?'':JSON.stringify(props.point.default_value))
const constraintText=ref(JSON.stringify(props.point.constraints||{},null,2)),constraintsValid=ref(true),nativeTypes=ref<string[]>([])
onMounted(async()=>{try{nativeTypes.value=(await protocolTypeOptions(props.protocol.protocol_type))}catch(e){pointError.value=String(e)}})
function changeDirection(){pointEditing.value.operation=pointEditing.value.point_scope==='internal'?'driver':pointEditing.value.direction==='response'?'result':'dispatch'}
function changeScope(){changeDirection()}
async function savePoint(){const point=pointEditing.value;pointError.value='';try{
 if(!constraintsValid.value)throw new Error(localIssue('POINT_CONSTRAINTS', '请先修正点位约束'))
 if(!point.field_name.trim()||!point.template_code?.trim()||!point.operation?.trim())throw new Error(localIssue('POINT_FIELDS', '请填写逻辑字段、设备模板和操作'))
 point.constraints=parsePointObject(constraintText.value||'{}');if(point.scale==='')point.scale=undefined
 point.default_value=defaultText.value.trim()?parsePointJson(defaultText.value):null;busy.value=true
 if(point.id)await protocolPointUpdate(point);else await protocolPointCreate(point)
 emit('saved')
}catch(e){pointError.value=e instanceof Error?e.message:String(e)}finally{busy.value=false}}
</script>
<template>
    <div v-if="pointEditing" class="modal-mask point-editor-mask" @click.self="emit('close')"><div v-modal class="panel modal point-editor">
      <h3>{{ readonly ? '查看点位' : pointEditing.id ? '编辑点位' : '新增点位' }}<ApplicationContext v-if="appName" :name="appName" heading /></h3><p v-if="pointError" class="tag err">{{ pointError }}</p>
      <fieldset :disabled="readonly || busy">
      <div class="grid3">
        <div class="field"><label>设备模板编码</label><input aria-label="设备模板编码" v-model="pointEditing.template_code" list="device-templates" /><datalist id="device-templates"><option v-for="t in ['stacker','conveyor','lift','auto_door','agv','vibration_sensor','noise_sensor','infrared_sensor']" :key="t" :value="t" /></datalist></div>
        <div class="field"><label>操作</label><input aria-label="操作" v-model="pointEditing.operation" list="point-operations" /><datalist id="point-operations"><option value="dispatch" /><option value="result" /><option value="driver" /></datalist></div>
        <div class="field"><label>方向</label><select aria-label="方向" v-model="pointEditing.direction" @change="changeDirection"><option value="request">请求</option><option value="response">响应</option></select></div>
        <div class="field"><label>用途</label><select aria-label="用途" v-model="pointEditing.point_scope" @change="changeScope"><option value="business">对外业务</option><option value="internal">内部驱动</option></select></div>
        <div class="field"><label>逻辑字段编码（区分大小写）</label><input aria-label="逻辑字段编码（区分大小写）" v-model="pointEditing.field_name" /></div>
        <div class="field"><label>中文名称</label><input aria-label="中文名称" v-model="pointEditing.symbol_name" /></div>
        <div class="field"><label for="point-logical-type">逻辑类型</label><PointTypeSelect v-model="pointEditing.logical_type" :options="logicalPointTypes" input-id="point-logical-type" label="逻辑类型" /></div>
        <div class="field"><label for="point-native-type">协议原生类型</label><PointTypeSelect v-model="pointEditing.data_type" :options="nativeTypes" input-id="point-native-type" label="协议原生类型" allow-custom /></div>
        <div class="field"><label>原生地址</label><input aria-label="原生地址" v-model="pointEditing.address" /></div>
        <div class="field"><label>是否必填</label><select aria-label="是否必填" v-model="pointEditing.required"><option :value="true">必填</option><option :value="false">选填</option></select></div>
        <div class="field"><label>是否允许空值</label><select aria-label="是否允许空值" v-model="pointEditing.nullable"><option :value="false">不可空</option><option :value="true">可空</option></select></div>
        <div class="field"><label>排序</label><input aria-label="排序" v-model.number="pointEditing.sort" type="number" /></div>
      </div>
      <div class="grid3"><div class="field"><label>默认值（JSON；不设置请留空）</label><input aria-label="默认值（JSON；不设置请留空）" v-model="defaultText" placeholder='例如 0、false、"文字" 或 [1,2]' /></div><div class="field"><label>范围说明</label><input aria-label="范围说明" v-model="pointEditing.value_range" /></div><div class="field"><label>缩放系数（当前支持1）</label><input aria-label="缩放系数（当前支持1）" v-model="pointEditing.scale" placeholder="1" /></div></div>
      <div class="field"><label>点位约束</label><PointConstraintsEditor v-model="constraintText" @validity="constraintsValid = $event" /></div>
      <p class="hint">约束键支持 min、max、enum、max_length、length、dimensions、element_type、encoding、unit 和 wire_encoding。64 位整数的无损传输格式为 decimal_string；保存时后台校验完整约束。</p>
      <p v-if="pointEditing.field_name==='cmd_Stop'" class="hint">停止点位使用内部请求。按设备协议填写 stop_value，设备需要复位时可配置 stop_reset_value。</p>
      <div class="field"><label>点位说明</label><input aria-label="点位说明" v-model="pointEditing.description" /></div>
      </fieldset>
      <div class="toolbar footer"><span class="spacer"></span><button @click="emit('close')">{{ !readonly ? '取消' : '关闭' }}</button><button v-if="!readonly" class="accent" :disabled="busy || !constraintsValid" @click="savePoint">保存点位</button></div>
    </div></div>
</template>
<style scoped>
.point-editor{width:min(940px,94vw)}.point-editor-mask{z-index:140}.grid3{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px}fieldset{border:0;padding:0;margin:16px 0}.footer{margin-top:18px}.hint{font-size:12px;color:var(--muted)}@media(max-width:760px){.grid3{grid-template-columns:1fr}}
</style>
