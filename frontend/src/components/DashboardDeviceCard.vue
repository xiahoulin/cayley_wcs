<script setup lang="ts">
import StructuredSensorValue from './StructuredSensorValue.vue'
import DesignIcon from './DesignIcon.vue'
import { computed } from 'vue'
import type { DashboardDevice } from '../api/dashboard'
import type { StatePoint } from '../api/deviceState'
import { connectionStateLabel, robotConnectionLabel } from '../utils/connectionLabels'
import { deviceOperation } from '../utils/deviceOperation'
import { deviceFaults } from '../utils/deviceFaults'
import { pointQuality, pointReadingLabel, pointUnitLabel, pointValueLabel, qualityLabel } from '../utils/statePoints'
import { pointDisplayName } from '../utils/pointLabels'

const props = defineProps<{ device: DashboardDevice; fetchedAt: number; now: number }>()
defineEmits<{ edit: [device: DashboardDevice] }>()
const points = computed(() => props.device.selectedFields.map(field => props.device.points.find(p => (p.key || p.field) === field || p.field === field)).filter((p): p is StatePoint => !!p))
const quality = (p: StatePoint) => pointQuality(p, props.device, props.fetchedAt, props.now)
const names: Record<string,string> = { stacker:'堆垛机',palletizer:'码垛机',conveyor:'输送线',lift:'提升机',auto_door:'自动门',shuttle:'穿梭车',robot_arm:'机械手',packer:'打包机',agv:'AGV',vibration_sensor:'振动传感器',noise_sensor:'噪声传感器',infrared_sensor:'红外温度传感器',sensor_gateway:'共享采集网关' }
const stateLabel = computed(() => connectionStateLabel(props.device.state))
const operation = computed(() => deviceOperation(props.device, props.fetchedAt, props.now))
const faults = computed(() => deviceFaults(props.device, props.fetchedAt, props.now))
</script>

<template>
  <section class="panel device" :class="{ 'agv-device': device.deviceType === 'agv' }" :aria-label="device.appName + '看板'" :data-app-id="device.appId">
    <div class="dev-head"><DesignIcon :name="device.deviceType==='agv'?'dashboard/imgFrame18':device.deviceType.includes('sensor')?'dashboard/imgFrame20':'dashboard/imgFrame19'" /><div class="device-title"><strong>{{ device.appName }}</strong><small>{{device.appCode}} / {{ names[device.deviceType] || device.deviceType }}</small></div><span v-if="device.workMode !== 'normal'" :class="['tag', device.workMode === 'maintenance' ? 'err' : 'warn']">{{ device.workMode === 'maintenance' ? '维护' : '暂停' }}</span><span class="spacer"></span><button class="edit-display" :aria-label="'看板展示编辑：' + device.appName" @click="$emit('edit', device)">展示编辑</button></div>

    <div class="device-statuses">
      <div class="status-item" :aria-label="(device.adapterType==='robot_manager'?'平台':'通信')+'状态：' + stateLabel"><span class="status-label">{{device.adapterType==='robot_manager'?'平台':'通信'}}</span><span :class="['tag', ['RUNNING','CONNECTED','ONLINE'].includes(device.state) ? 'ok' : device.state === 'FAILED' ? 'err' : 'muted']">{{ stateLabel }}</span></div>
      <div v-if="device.adapterType==='robot_manager'" class="status-item" :title="device.deviceConnection?.message" :aria-label="'机器人连接：'+robotConnectionLabel(device.deviceConnection?.state)"><span class="status-label">机器人</span><span :class="['tag',device.deviceConnection?.state==='CONNECTED'?'ok':'muted']">{{robotConnectionLabel(device.deviceConnection?.state)}}</span></div>
      <div class="status-item" :title="operation.detail" :aria-label="'设备作业状态：' + operation.label + '，' + operation.detail" :data-operation-state="operation.code"><span class="status-label">作业</span><span :class="['tag', operation.tone]">{{ operation.label }}</span></div>
      <div class="status-item" :title="faults.detail" :aria-label="'实时故障：' + faults.label"><span class="status-label">故障</span><span :class="['tag', faults.tone]">{{ faults.label }}</span></div>
    </div>
    <div class="metrics-scroll">
      <div v-if="faults.unconfigured.length" class="unconfigured-codes">待配置设备码：{{ faults.unconfigured.join('、') }}。请在该应用的故障码维护中配置。</div>
      <details v-if="faults.active.length" class="fault-details" open>
        <summary>活动故障与告警（{{ faults.active.length }}）</summary>
        <div v-for="fault in faults.active" :key="fault.code" class="fault-item">
          <strong :class="fault.level === 'error' || fault.level === 'fatal' ? 'err' : 'warn'">{{ fault.code }} · {{ fault.name }}</strong>
          <p>{{ fault.message }}</p><p v-if="fault.suggestion" class="fault-suggestion">{{ fault.suggestion }}</p>
        </div>
      </details>
      <dl v-if="points.length" class="metrics-grid">
        <div v-for="p in points" :key="p.key || p.field" class="metric-cell" :class="{'structured-point':p.type==='OBJECT'}" :data-field="p.field">
          <dt>{{ pointDisplayName(p) }}</dt>
          <dd v-if="p.type === 'OBJECT'" class="structured-value"><StructuredSensorValue :point="p" :quality="quality(p)" /></dd>
          <dd v-else class="scalar-value" :title="quality(p) === 'GOOD' ? pointReadingLabel(p) : qualityLabel(quality(p))">
            <template v-if="quality(p) === 'GOOD' && p.value != null">
              {{ pointValueLabel(p) }}<small v-if="pointUnitLabel(p)">{{ ' ' + pointUnitLabel(p) }}</small>
            </template>
            <span v-else class="unavailable">{{ qualityLabel(quality(p)) }}</span>
          </dd>
        </div>
      </dl>
      <div v-else class="empty">尚未选择展示点位，点击右上方“看板展示编辑”进行选择。</div>
    </div>
  </section>
</template>

<style scoped>
.structured-point { grid-column: 1 / -1; }
.structured-point > dt { margin-bottom: 8px; color: var(--text); font-weight: 500; }
.structured-value { max-height: none; max-width: 100%; overflow: visible; white-space: normal; font-weight: 400; }
.device-title{display:grid;gap:2px}.device-title strong{font-size:14px;font-weight:500}.device-title small{font-size:11px;color:var(--muted)}

.device { min-width: 0; min-height:180px; max-height:400px; padding: 18px 20px; display: flex; flex-direction: column; overflow: hidden; }
.dev-head { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 14px; flex-shrink: 0; }
.dev-head strong { min-width: 0; overflow-wrap: anywhere; }
.edit-display { font-size: 11px; padding: 6px 10px; white-space: nowrap; }
.dev-sub { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 8px; flex-shrink: 0; }
.app-name { min-width: 0; color: var(--muted); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.device-statuses { display: flex; flex-wrap: wrap; gap: 6px 16px; margin-bottom: 10px; flex-shrink: 0; }
.status-item { display: flex; align-items: center; gap: 5px; }
.status-label { font-size: 11px; color: var(--muted); }
.fault-details { margin-bottom: 10px; font-size: 12px; line-height: 1.6; }
.fault-details summary { cursor: pointer; }
.fault-item { padding: 6px 0; border-bottom: 1px solid var(--border); overflow-wrap: anywhere; }
.fault-item p { margin: 3px 0; white-space: pre-wrap; }
.fault-suggestion, .unconfigured-codes { color: var(--muted); font-size: 12px; }
.unconfigured-codes { margin-bottom: 10px; overflow-wrap: anywhere; }
.metrics-scroll { min-height: 0; min-width: 0; overflow: auto; flex: 1; }
.metrics-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); margin: 0; gap:16px; padding-top:16px; border-top:1px solid var(--border); }
.metric-cell { min-width: 0; padding: 0; }
dt { color: var(--muted); font-size: 12px; margin-bottom: 4px; line-height: 1.5; overflow-wrap: anywhere; }
dd { min-width: 0; margin: 0; font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; word-break: break-word; }
.scalar-value { max-height: 52px; overflow: auto; font-weight: 600; white-space: pre-wrap; }
.agv-device .scalar-value { max-height: none; overflow: visible; }
dd small { font-weight: 400; color: var(--muted); font-size: 11px; }
.unavailable { font-size: 12px; font-weight: 400; color: var(--muted); }
.empty { color: var(--muted); font-size: 12px; line-height: 1.7; padding: 18px 0; }
@media(max-width:1100px){.metrics-grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
</style>
