<script setup lang="ts">
import {computed} from 'vue'
import type {StatePoint} from '../api/deviceState'
import {qualityLabel} from '../utils/statePoints'
const props=defineProps<{point:StatePoint;quality:string}>()
const labels:Record<string,[string,string]>={
 vibration_speed_x:['X 轴振动速度','mm/s'],vibration_speed_y:['Y 轴振动速度','mm/s'],vibration_speed_z:['Z 轴振动速度','mm/s'],
 vibration_chip_temperature:['芯片温度','°C'],vibration_displacement_x:['X 轴振动位移','μm'],vibration_displacement_y:['Y 轴振动位移','μm'],vibration_displacement_z:['Z 轴振动位移','μm'],
 vibration_frequency_x:['X 轴振动频率','Hz'],vibration_frequency_y:['Y 轴振动频率','Hz'],vibration_frequency_z:['Z 轴振动频率','Hz'],
 noise:['噪声声级','dB'],infrared_temperature:['红外测量温度','°C']}
const group=computed(()=>{const v=props.point.sampleValue??props.point.value;return v&&typeof v==='object'?v as Record<string,unknown>:undefined})
const metrics=computed(()=>Object.entries(labels).filter(([key])=>props.point.field==='vibration'?key.startsWith('vibration_'):key===props.point.field).map(([key,[label,unit]])=>{
 const samples=group.value?.measurements as Record<string,Record<string,unknown>>|undefined,sample=samples?.[key]
 const quality=['GOOD','PARTIAL','WARMING_UP','WARMUP_UNKNOWN','OUT_OF_RANGE','TIMEOUT','PROTOCOL_ERROR','UNKNOWN'].includes(props.quality)&&sample?String(sample.quality):props.quality
 const pending = quality === 'WARMUP_UNKNOWN' || quality === 'WARMING_UP'
 const value = pending ? sample?.observedValue : quality === 'GOOD' ? sample?.value : null
 return {key,label,unit,quality,pending,value:typeof value==='number'?value:null,time:typeof sample?.receivedAt==='number'?new Date(sample.receivedAt).toLocaleTimeString():''}
}))
</script>
<template>
 <div class="sensor-metrics" :class="{vibration:point.field==='vibration'}" :aria-label="point.label+'指标'">
  <div v-for="metric in metrics" :key="metric.key" class="sensor-metric" :data-metric="metric.key" :title="metric.time?'接收于 '+metric.time:'尚未接收数据'">
   <span>{{metric.label}}</span><strong v-if="metric.value!=null" :class="{muted:metric.pending}">{{metric.value}} <small>{{metric.unit}}</small></strong><strong v-else class="muted">—</strong>
   <small :class="metric.quality==='GOOD'?'good':'muted'">{{qualityLabel(metric.quality)}}</small>
  </div>
 </div>
</template>
<style scoped>
.sensor-metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(125px,100%),1fr));gap:6px;width:100%;padding:5px 0}.sensor-metric{min-width:0;display:grid;gap:3px;padding:7px 8px;border:1px solid var(--border);border-radius:5px;background:var(--bg)}.sensor-metric>span{font-size:11px;color:var(--muted)}.sensor-metric strong{font-size:16px;font-weight:500}.sensor-metric strong small{font-size:10px;font-weight:400}.sensor-metric>small{font-size:10px}.muted{color:var(--muted)}.good{color:var(--success,#16875f)}
</style>
