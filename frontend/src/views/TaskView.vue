<script setup lang="ts">
import {computed,onMounted,onUnmounted,ref,shallowRef,toRaw,watch,nextTick,inject} from 'vue'
import DesignIcon from '../components/DesignIcon.vue'
import TaskRootSettings from '../program/TaskRootSettings.vue'
import {confirmAction} from '../utils/confirm'
import {useRoute} from 'vue-router'
import {taskEditorKey} from '../program/taskEditor'
import {post} from '../api/client'
import {captureUserActivity} from '../utils/userActivity'
import {parsePointObject} from '../utils/pointJson'
import {uuidV4} from '../utils/uuid.ts'
import {binding,bindingText,flatten,makeNode,pretty,terminal,repeatModeOf,repeatCountOf,setRepeatMode,setRepeatCount,validateRepeats,maxRepeatCount,type Program,type ProgramNode,type Catalog,type Run} from '../program/model'
import {stationInput,stationInputText} from '../program/stationInput'
import {navigationLabel,runNotice} from '../program/recovery'
import {formError,localIssue} from '../utils/diagnostic'
import {liftHeightInput,liftHeightInputText,liftHeightMaxMm,liftHeightProtocolMax} from '../program/liftHeightInput'
import {rememberedDirectory,rememberDirectory,pickLocalDirectory,supportsLocalDirectory,directoryAllowsWrite,waitForDirectoryAccess,isPickerCancelled,localProjectName,writeLocalProject,type LocalDirectory} from '../program/localProject'
const route=useRoute()
const programs=ref<Program[]>([]),catalog=ref<Catalog[]>([])
const fresh=():Program=>({id:'',name:'新程序',directory:'',definition:{nodes:[{...makeNode('TASK'),label:'任务'}]}})
const program=ref<Program>(fresh()),selected=ref<ProgramNode>(makeNode('PROTOCOL')),run=ref<Run>(),error=ref(''),dirty=ref(false),working=ref(false),lockedProgram=ref('')
const busy=computed({get:()=>working.value||!!lockedProgram.value&&lockedProgram.value===program.value.id,set:value=>{working.value=value}})
const root=computed(()=>program.value.definition.nodes[0])
// Keep the pending choice across node changes. Only ownerAppId is persisted.
const externalAccess=ref(false)
watch(root,node=>{externalAccess.value=!!node?.ownerAppId},{immediate:true})
const missingCaller=computed(()=>externalAccess.value&&!root.value.ownerAppId)
const showCallerError=ref(false)
watch(missingCaller,missing=>{if(!missing)showCallerError.value=false})
selected.value=root.value
const notice=ref<{text:string;tone:'notice'|'error'|'warning'|'info'}>()
const canPickDirectory=supportsLocalDirectory()
const localDirectory=shallowRef<LocalDirectory|null>(null),directoryLoading=ref(false)
const directoryWritable=ref(false)
const directoryAccess=shallowRef<AbortController|null>(null)
const localPath=computed(()=>localDirectory.value?`${localDirectory.value.name}/${program.value.name}/`:'未选择本机保存目录')
const nodeType=ref('TASK'),placement=ref('root'),anchor=ref(root.value.id),inputText=ref('{}'),outputText=ref('{}'),valueText=ref('0'),fields=ref<Record<string,string>>({}),completionText=ref('{}')
const types=['PROTOCOL','SET','IF','ELSEIF','ELSE','WHILE','WAIT','REPEAT','CALL','SCRIPT','BLOCK']
const typeNames:Record<string,string>={TASK:'任务',PROTOCOL:'应用协议',SET:'设置参数',IF:'条件判断',ELSEIF:'条件分支',ELSE:'备用分支',WHILE:'条件循环',WAIT:'等待',REPEAT:'重复',CALL:'调用子程序',SCRIPT:'JS 语句块',BLOCK:'节点组'}
const rows=computed(()=>flatten(program.value.definition.nodes))
const selectedInTree=computed(()=>rows.value.some(r=>r.node===selected.value))
const inFlight=computed(()=>!!run.value&&!terminal(run.value.state))
function matchesProtocol(p:Catalog,n:ProgramNode){return p.protocol_id===n.protocolId}
function protocolFor(n:ProgramNode){return catalog.value.find(p=>p.app_id===n.appId&&matchesProtocol(p,n))}
const chosen=computed(()=>protocolFor(selected.value))
const appChoices=computed(()=>[...new Map(catalog.value.filter(p=>!p.merged_into_app_id||p.app_id===selected.value?.appId).map(p=>[p.app_id,{id:p.app_id,name:p.app_name}])).values()])
const appProtocols=computed(()=>catalog.value.filter(p=>p.app_id===selected.value?.appId))
const operationSchema=computed(()=>chosen.value?.operation_schemas?.[selected.value?.operation||'execute'])
const inputFields=computed(()=>operationSchema.value?.inputs||chosen.value?.inputs||[])
const outputFields=computed(()=>operationSchema.value?.outputs||chosen.value?.outputs||[])
const completionFields=computed(()=>operationSchema.value?.completion_outputs||[])
const unsupportedOutputs=computed(()=>Object.keys(selected.value?.outputs||{}).filter(key=>!outputFields.value.some(f=>f.field_name===key)))
const states:Record<string,string>={running:'运行中',waiting_application:'等待应用',waiting_navigation:'等待导航到站',waiting_recovery:'等待异常恢复',pausing:'正在暂停',paused:'已暂停',pause_unconfirmed:'暂停状态待确认',resuming:'正在恢复',stopping:'正在停止',completed:'已完成',failed:'失败',cancelled:'已停止',interrupted:'服务中断'}
const runLabel=computed(()=>run.value && (navigationLabel(run.value) || states[run.value.state] || run.value.state))
const diagnostic=computed(()=>run.value && runNotice(run.value))
const runMessage=computed(()=>diagnostic.value?.text)
function showRunNotice(current:Run) {
  const {state}=current
  const message=runNotice(current).text
  if(state==='completed') {
    notice.value={text:'程序已完成',tone:'notice'}
  } else if(terminal(state)) {
    notice.value={
      text:message?`${states[state]}：${message}`:states[state]!,
      tone:state==='cancelled'?'warning':'error',
    }
  } else {
    notice.value={text:'程序已开始',tone:'info'}
  }
}
const pausableStates=['paused','pausing','pause_unconfirmed']
const fail=(e:unknown)=>{error.value=formError(e,'PROGRAM_INPUT','请核对任务节点和输入参数')}
function navigationStation(field:string,n=selected.value){return catalog.value.some(p=>p.app_id===n?.appId && matchesProtocol(p,n) && (field==='nav_station' && p.function_api===3051 || field==='station' && p.adapter_type==='robot_manager'))}
function hasLiftHeight(n:ProgramNode) {
  const protocol=protocolFor(n)
  return protocol?.adapter_type==='robot_manager' && n.operation==='execute' &&
    protocol.inputs?.some(field=>field.field_name==='height' && field.address==='rm:lift/height')
}
const liftHeightExpression=computed(()=>fields.value.height?.startsWith('=')?fields.value.height:'')
function fieldText(field:string,value:unknown,n=selected.value){
  if(field==='height' && hasLiftHeight(n))return liftHeightInputText(value)
  return navigationStation(field,n)?stationInputText(value):bindingText(value)
}
function outputPlaceholder(field:string){const names:Record<string,string>={ret_code:'navCode',err_msg:'navMessage',current_station:'currentStation',target_id:'targetStation'};return `例如 task.${names[field]||field}（留空不映射）`}
function object(text:string){return parsePointObject(text)}
function outputs(text=outputText.value){const map=object(text);if(Object.values(map).some(v=>typeof v!=='string'))throw new Error(localIssue('OUTPUT_MAPPING', '输出映射的值必须是 task.name 或 system.name 字符串'));return map as Record<string,string>}
function applyDraft(requireHeight=false){const n=selected.value;if(!n)return
  if(n.type==='SET')n.value=binding(valueText.value)
  if(n.type==='CALL'){n.inputs=object(inputText.value);n.outputs=outputs()}
  if(n.type==='PROTOCOL'){
    const lift=hasLiftHeight(n)
    const inputs=n.operation==='read'?{}:Object.fromEntries(Object.entries(fields.value)
      .filter(([field,text])=>text.trim()!=='' || lift && field==='height' && n.inputs?.height!==undefined)
      .map(([field,text])=>{
        if(lift && field==='height')return [field,liftHeightInput(text,n.inputs?.height)]
        return [field,navigationStation(field,n)?stationInput(text):binding(text)]
      }))
    if(lift && requireHeight && inputs.height===undefined)liftHeightInput('',undefined)
    n.inputs=inputs
    n.outputs=outputs()
    n.completionOutputs=outputs(completionText.value)
  }
}
function select(n:ProgramNode){try{if(selectedInTree.value)applyDraft();selected.value=n;nodeType.value=n.type;inputText.value=pretty(n.inputs||{});outputText.value=pretty(n.outputs||{});completionText.value=pretty(n.completionOutputs||{});valueText.value=bindingText(n.value??0);fields.value=Object.fromEntries(Object.entries(n.inputs||{}).map(([k,v])=>[k,fieldText(k,v,n)]))}catch(e){fail(e)}}

function beginDraft(){try{applyDraft();select(makeNode(nodeType.value))}catch(e){fail(e)}}
async function choose(id:string){
  if(dirty.value&&!await confirmAction('放弃当前未保存的修改？'))return false
  if(id&&!programs.value.some(p=>p.id===id))throw new Error(localIssue('PROJECT_REMOVED', '工程已移除，请刷新任务列表。'))
  program.value=id?structuredClone(toRaw(programs.value.find(p=>p.id===id)!)):fresh();run.value=undefined;anchor.value='';collapsed.value=new Set();dirty.value=false;error.value='';notice.value=undefined
  select(root.value);anchor.value=root.value.id
  localStorage.setItem('wcs.program.selected',id)
  localDirectory.value=null;directoryWritable.value=false;directoryLoading.value=true
  try {
    const directory = canPickDirectory ? await rememberedDirectory(id) : null
    if (program.value.id === id) {
      localDirectory.value = directory
      if (directory) void directoryAllowsWrite(directory).then(allowed => {
        if (allowed && program.value.id === id && localDirectory.value === directory) directoryWritable.value = true
      }).catch(() => { /* The Save button can reopen the directory picker. */ })
    }
  }
  catch{if(program.value.id===id)notice.value={text:localIssue('DIRECTORY_UNAVAILABLE','本机目录记录不可用，请重新选择保存目录'),tone:'warning'}}
  finally{if(program.value.id===id)directoryLoading.value=false}
  if(id)try{const current=await post<Run|Record<string,never>>('/program/current',{programId:id});if(program.value.id===id&&current.id)run.value=current as Run}catch(e){fail(e)}
  return true
}
function selectTree(row:DisplayRow){if(row.referenced||inFlight.value)return;anchor.value=row.node.id;select(row.node)}
function add(){try{error.value='';if(selected.value.type==='TASK')return;applyDraft(true)
  const base=makeNode(nodeType.value)
  const n={...base,...structuredClone(toRaw(selected.value)),id:base.id}
  if(base.children)n.children=[];if(base.branches)n.branches=[]
  const s=rows.value.find(r=>r.node.id===anchor.value)?.node
  if(['ELSEIF','ELSE'].includes(n.type)){if(s?.type!=='IF')throw new Error(localIssue('BRANCH_PARENT', '请在左侧选择 IF 节点，再添加分支'));const branches=s.branches||(s.branches=[]);if(branches.some(b=>b.type==='ELSE'))throw new Error(localIssue('BRANCH_ORDER', 'ELSE 必须是最后一个分支', '请调整分支顺序'));branches.push(n)}
  else if(placement.value==='child'){if(!s||!s.children||s.programId)throw new Error(localIssue('NODE_PARENT', '请在左侧选择支持嵌套的父节点'));s.children.push(n)}
  else if(placement.value==='after'){const row=rows.value.find(r=>r.node===s);if(!row||['TASK','ELSEIF','ELSE'].includes(s!.type))throw new Error(localIssue('NODE_POSITION', '请在左侧选择普通节点'));row.parent.splice(row.parent.indexOf(s!)+1,0,n)}
  else root.value.children!.push(n)
  collapsed.value=new Set();dirty.value=true;anchor.value=n.id;select(n)
}catch(e){fail(e)}}
function move(delta:number){const row=rows.value.find(r=>r.node===selected.value);if(!row||['TASK','ELSEIF','ELSE'].includes(row.node.type))return;const i=row.parent.indexOf(row.node),j=i+delta;if(j<0||j>=row.parent.length)return;row.parent.splice(i,1);row.parent.splice(j,0,row.node);dirty.value=true}
async function remove(){const row=rows.value.find(r=>r.node===selected.value);if(row&&row.node.type!=='TASK'&&await confirmAction('删除该节点及其所有子节点？')){row.parent.splice(row.parent.indexOf(row.node),1);select(root.value);anchor.value=root.value.id;dirty.value=true}}
function setTimeoutSource(source:string) {
  if(!selected.value) return
  if(source==='inherit') delete selected.value.timeoutMs
  else selected.value.timeoutMs=chosen.value?.timeout_ms ?? 60000
  if(selectedInTree.value) dirty.value=true
}
function pick(event:Event){const p=catalog.value.find(p=>`${p.app_id}:${p.protocol_id}`===(event.target as HTMLSelectElement).value);if(!p||!selected.value)return
  Object.assign(selected.value,{appId:p.app_id,protocolId:p.protocol_id,operation:p.operations.at(-1),inputs:{},outputs:{},completionOutputs:{}});delete selected.value.includeRaw;delete selected.value.includeLastNavigationReceipt;fields.value=Object.fromEntries((p.inputs||[]).map(f=>[f.field_name,f.default_value==null?'':fieldText(f.field_name,f.default_value)]));outputText.value='{}';completionText.value='{}';dirty.value=true}
function pickApp(event:Event){if(!selected.value)return;Object.assign(selected.value,{appId:Number((event.target as HTMLSelectElement).value)||undefined,protocolId:undefined,inputs:{},outputs:{},completionOutputs:{}});delete selected.value.includeRaw;delete selected.value.includeLastNavigationReceipt;fields.value={};outputText.value='{}';completionText.value='{}';dirty.value=true}
function mapOutput(field:string,target:string,completion=false){try{const text=completion?completionText:outputText;const outputs=object(text.value);if(target.trim())outputs[field]=target.trim();else delete outputs[field];text.value=pretty(outputs);dirty.value=true}catch(e){fail(e)}}
function outputTarget(field:string,completion=false):string{try{return String(object(completion?completionText.value:outputText.value)[field]||'')}catch{return ''}}
function changeOperation(){if(!selected.value)return;selected.value.inputs={};selected.value.outputs={};selected.value.completionOutputs={};fields.value=Object.fromEntries(inputFields.value.map(f=>[f.field_name,f.default_value==null?'':fieldText(f.field_name,f.default_value)]));outputText.value='{}';completionText.value='{}';dirty.value=true}

async function load(){
  const [saved,protocols]=await Promise.all([post<Program[]>('/program/list'),post<Catalog[]>('/program/protocols')])
  programs.value=saved;catalog.value=protocols
}
async function selectLocalDirectory(operation: () => Promise<LocalDirectory>) {
  const controller = new AbortController()
  directoryAccess.value = controller
  try { return await waitForDirectoryAccess(operation, controller) }
  finally { directoryAccess.value = null }
}
function cancelDirectoryAccess() { directoryAccess.value?.abort() }

async function save(){
  if(busy.value||inFlight.value||directoryLoading.value)return
  let runtimeSaved=false,localSaved=false
  try{
    error.value='';notice.value=undefined
    if(missingCaller.value){showCallerError.value=true;return}
    program.value.name=localProjectName(program.value.name)
    if(selectedInTree.value)applyDraft(true);validateRepeats(program.value.definition.nodes)
    busy.value=true
    const writable = directoryWritable.value ? localDirectory.value : null
    const activity = captureUserActivity()
    // A cancelled or denied picker must never fall through to a server save.
    const directory = canPickDirectory ? writable ?? await selectLocalDirectory(pickLocalDirectory) : null
    if(directory){
      localDirectory.value=directory
      directoryWritable.value=true
    }
    const selectedId=selected.value.id
    program.value=await post<Program>('/program/save',{...program.value,storage:'local'},undefined,activity);runtimeSaved=true
    // The response replaces the tree even when a later local file write fails.
    select(rows.value.find(r=>r.node.id===selectedId)?.node||root.value)
    localStorage.setItem('wcs.program.selected',program.value.id)
    if(directory){
      let reminder=''
      try{await rememberDirectory(program.value.id,directory)}catch{reminder='；浏览器未能记住目录，下次保存需重新选择。'}
      const data=await post<{files:Record<string,string>}>('/program/project',{programId:program.value.id})
      const path=await writeLocalProject(directory,program.value.name,program.value.id,data.files)
      localSaved=true
      notice.value={text:`工程已保存到本机：${path}（program.js、steps.xml）${reminder}`,tone:reminder?'warning':'notice'}
    }else{
      notice.value={text:'工程已保存到 WCS。',tone:'notice'}
    }
    dirty.value=false
    await load();select(rows.value.find(r=>r.node.id===selectedId)?.node||makeNode(nodeType.value))
  }catch(e){
    if (e instanceof DOMException && e.name === 'NotAllowedError') directoryWritable.value = false
    if(canPickDirectory&&runtimeSaved&&!localSaved){dirty.value=true;error.value='后台运行副本已保存，本机工程保存失败。'+formError(e,'LOCAL_SAVE','请核对目录权限和磁盘空间')}
    else if(!isPickerCancelled(e))fail(e)
  }finally{busy.value=false}
}
interface NavigationConfirmation { token:string; appId:number; appName?:string; stationName:string; expiresAt:number }
const navigationConfirmation=computed(()=>{
  const current=run.value
  if(current?.state!=='failed'||current.program_id!==program.value.id||dirty.value)return
  const failure=current.events?.find(e=>e.event_type==='protocolFailure'&&e.node_id===current.current_node)
  const detail=failure?.detail as {evidence?:{navigationRestartConfirmation?:Partial<NavigationConfirmation>}}|undefined
  const value=detail?.evidence?.navigationRestartConfirmation
  if(value&&typeof value.token==='string'&&value.token&&typeof value.stationName==='string'&&value.stationName&&
      typeof value.appId==='number'&&typeof value.expiresAt==='number')return value as NavigationConfirmation
})
async function confirmNavigationRestart() {
  const confirmation=navigationConfirmation.value
  if(!confirmation||inFlight.value||busy.value)return
  const device=confirmation.appName||catalog.value.find(p=>p.app_id===confirmation.appId)?.app_name||`设备 ${confirmation.appId}`
  const expired=()=>Date.now()>=confirmation.expiresAt
  if(expired()){error.value=localIssue('NAV_CONFIRMATION_EXPIRED', '车辆状态确认已过期，请重新点击「运行程序」获取最新状态。');return}
  const agreed=await confirmAction(
    `请确认现场已允许停止「${device}」去往「${confirmation.stationName}」的这次导航。确认后，WCS 将取消该导航，核实车辆停稳，再从头运行「${program.value.name}」。`,
    '取消当前导航并重跑')
  if(!agreed||navigationConfirmation.value?.token!==confirmation.token)return
  if(expired()){error.value=localIssue('NAV_CONFIRMATION_EXPIRED', '车辆状态确认已过期，请重新点击「运行程序」获取最新状态。');return}
  await start(confirmation.token)
}
async function start(navigationRestartConfirmation?:string) {
  if(busy.value||inFlight.value)return
  try {
    error.value=''
    if(dirty.value||!program.value.id)throw new Error(localIssue('PROJECT_UNSAVED', '请先保存工程'))
    busy.value=true
    notice.value=undefined
    const r=await post<Run>('/program/start',{programId:program.value.id,requestId:uuidV4(),navigationRestartConfirmation})
    run.value=await post<Run>('/program/detail',{runId:r.id})
    showRunNotice(run.value)
    await poll()
  } catch(e) {
    fail(e)
  } finally {
    busy.value=false
  }
}
const controlPending=ref(false)
async function control(action:string){
  if(!run.value||controlPending.value)return
  controlPending.value=true
  try{await post('/program/control',{runId:run.value.id,action});await poll()}
  catch(e){fail(e)}finally{controlPending.value=false}
}
let timer:ReturnType<typeof setInterval>|undefined,polling=false
async function poll() {
  if(polling||!run.value||terminal(run.value.state))return
  polling=true
  const id=run.value.id
  try {
    const next=await post<Run>('/program/detail',{runId:id})
    if(run.value?.id===id) {
      run.value=next
      if(terminal(next.state))showRunNotice(next)
    }
  } catch(e) {
    fail(e)
  } finally {
    polling=false
  }
}
interface DisplayRow{node:ProgramNode;depth:number;key:string;parents:string[];stack:string[];referenced:boolean;hasChildren:boolean}
const collapsed=ref(new Set<string>())
const treeRows=computed(()=>{
  const snapshot=inFlight.value?run.value?.snapshot:undefined,result:DisplayRow[]=[]
  function visit(nodes:ProgramNode[],depth:number,path:string,parents:string[],stack:string[],calls:string[],referenced:boolean){for(const n of nodes){
    const key=path+'/'+n.id,nextStack=n.type==='TASK'?stack:[...stack,n.id],children=[...(n.children||[]),...(n.branches||[])];const child=n.programId?(snapshot?.programs[n.programId]||programs.value.find(p=>p.id===n.programId)?.definition):undefined
    result.push({node:n,depth,key,parents,stack:nextStack,referenced,hasChildren:!!children.length||!!child?.nodes.length})
    visit(children,depth+1,key,[...parents,key],nextStack,calls,referenced)
    if(child&&n.programId&&!calls.includes(n.programId))visit(child.nodes,depth+1,key+'/call:'+n.programId,[...parents,key],[...nextStack,'call:'+n.programId],[...calls,n.programId],true)
  }}
  visit(snapshot?.nodes||program.value.definition.nodes,0,'',[],[],[],false);return result
})
const visibleRows=computed(()=>treeRows.value.filter(r=>!r.parents.some(key=>collapsed.value.has(key))))
function current(row:DisplayRow){return !!run.value&&!dirty.value&&run.value.current_node===row.node.id&&JSON.stringify(run.value.current_stack)===JSON.stringify(row.stack)}
function toggle(key:string){const next=new Set(collapsed.value);next.has(key)?next.delete(key):next.add(key);collapsed.value=next}
watch(()=>JSON.stringify(run.value?.current_stack),async()=>{const row=treeRows.value.find(current);if(row){const next=new Set(collapsed.value);row.parents.forEach(p=>next.delete(p));collapsed.value=next;await nextTick();document.querySelector('.tree-panel .tree-row.current')?.scrollIntoView({block:'nearest',behavior:'smooth'})}})
async function browse(){
  if(busy.value||inFlight.value||directoryLoading.value)return
  busy.value=true;error.value=''
  try{
    localDirectory.value=await selectLocalDirectory(() => pickLocalDirectory(directoryWritable.value ? localDirectory.value : null))
    directoryWritable.value = true
    dirty.value=true
    if(program.value.id)try{await rememberDirectory(program.value.id,localDirectory.value)}catch{notice.value={text:'目录已选择，本次可保存；浏览器未能记住目录。',tone:'warning'}}
  }catch(e){if(!isPickerCancelled(e))fail(e)}finally{busy.value=false}
}
const fileInput=ref<HTMLInputElement>(),folderInput=ref<HTMLInputElement>(),source=ref(''),sourceOpen=ref(false)
async function showSource(){try{if(dirty.value||!program.value.id)throw new Error(localIssue('PROJECT_UNSAVED', '请先保存工程后查看生成的 JS'));const data=await post<{files:Record<string,string>}>('/program/project',{programId:program.value.id});source.value=data.files['program.js']||'';sourceOpen.value=true}catch(e){fail(e)}}
async function downloadProject(programId:string){
  const data=await post<{name:string;content:string}>('/program/export',{programId})
  const bytes=Uint8Array.from(atob(data.content),c=>c.charCodeAt(0))
  const url=URL.createObjectURL(new Blob([bytes],{type:'application/zip'}))
  try{
    const a=document.createElement('a')
    a.href=url
    a.download=data.name
    a.click()
  }finally{URL.revokeObjectURL(url)}
}
async function exportProject(){
  error.value=''
  try{await downloadProject(program.value.id)}catch(e){fail(e)}
}
async function importProject(event:Event){const input=event.target as HTMLInputElement,files=[...(input.files||[])];if(!files.length)return
  try{error.value='';if(dirty.value&&!await confirmAction('放弃当前未保存修改并导入工程？'))return;busy.value=true;let body:Record<string,unknown>={directory:program.value.directory||''}
    const activity=captureUserActivity()
    if(files.length===1&&files[0]!.name.toLowerCase().endsWith('.zip')){body.archive=await new Promise<string>((resolve,reject)=>{const reader=new FileReader();reader.onload=()=>resolve(String(reader.result).split(',')[1]||'');reader.onerror=reject;reader.readAsDataURL(files[0]!)})}
    else body.files=await Promise.all(files.map(async f=>({path:f.webkitRelativePath||f.name,content:await f.text()})))
    const imported=await post<Program>('/program/import',body,undefined,activity);dirty.value=false;await load();await choose(imported.id);notice.value={text:'工程导入完成，步骤已显示在左侧程序树',tone:'notice'};importDialog.value=false
  }catch(e){fail(e)}finally{busy.value=false;input.value=''}
}
const projectDialog=ref(false),importDialog=ref(false),mappingDialog=ref(false)
const registerTabGuard=inject<(path:string,guard?:()=>boolean)=>void>('registerTabGuard')
registerTabGuard?.('/task',()=>dirty.value)
onUnmounted(()=>registerTabGuard?.('/task'))
async function newProject(){await choose('');if(!program.value.id)projectDialog.value=true}
const nodeIcons:Record<string,string>={SET:'task/imgFrame16',REPEAT:'task/imgFrame18',PROTOCOL:'task/imgFrame19',WAIT:'task/imgFrame20',IF:'task/imgFrame21',ELSEIF:'task/imgFrame21',WHILE:'task/imgFrame18',CALL:'task/imgFrame22',ELSE:'task/imgFrame23',SCRIPT:'task/imgFrame24',BLOCK:'task/imgFrame22'}
function nodeSummary(n:ProgramNode){
 if(n.type==='REPEAT')return repeatModeOf(n)==='forever'?'一直重复':repeatModeOf(n)==='count'?'重复 '+repeatCountOf(n)+' 次':'旧条件循环'
 if(n.type==='PROTOCOL'){const p=catalog.value.find(p=>p.app_id===n.appId&&matchesProtocol(p,n));return (p?.app_name||'待选应用')+' → '+((n.inputs?.nav_station??n.inputs?.station)?stationInputText(n.inputs.nav_station??n.inputs.station):p?.protocol_name||'待选协议')}
 if(n.type==='SET')return (n.target||'task.value')+' = '+bindingText(n.value)
 if(n.type==='CALL')return n.programId?'子程序 / '+(programs.value.find(p=>p.id===n.programId)?.name||'未找到'):'内嵌子程序'
 if(n.type==='SCRIPT')return n.script?.split('\n').find(l=>l.trim()&&!l.trim().startsWith('//'))||'JS 语句块'
 if(n.type==='WAIT')return n.condition||'等待 '+(n.durationMs||0)+' ms'
 return n.condition||typeNames[n.type]
}
function eventFor(row:DisplayRow,type?:string){return run.value?.events?.find(e=>e.node_id===row.node.id&&(!type||e.event_type===type)&&JSON.stringify((e.detail as {stack?:string[]})?.stack)===JSON.stringify(row.stack))}
function completed(row:DisplayRow){return !dirty.value&&eventFor(row)?.event_type==='end'&&!(current(row)&&inFlight.value)}
function iteration(row:DisplayRow){const e=eventFor(row,'iteration');return (e?.detail as {iteration?:number})?.iteration}
const numberedRows=computed(()=>new Map(treeRows.value.filter(row=>row.node.type!=='TASK').map((row,i)=>[row.key,String(i+1).padStart(2,'0')])))
const stepNumber=computed(()=>{const row=treeRows.value.find(r=>!r.referenced&&r.node===selected.value);return row?numberedRows.value.get(row.key)||'TASK':'新节点'})
const editor = inject(taskEditorKey)
async function openForEditing(id:string) {
  if(id===program.value.id&&(dirty.value||inFlight.value||busy.value))return true
  if(busy.value||inFlight.value)throw new Error(localIssue('PROJECT_BUSY', '当前工程正在保存或运行，暂时无法切换工程。', '请等待当前操作结束'))
  await load()
  return choose(id)
}
if(editor)editor.value={
  open:openForEditing,
  conflict(id,checkDraft){
    if(id!==program.value.id)return ''
    if(busy.value)return '请等待任务编排中的操作完成。'
    return checkDraft&&dirty.value?'该任务有未保存的修改。请先返回任务编排保存或放弃修改。':''
  },
  lock(id){lockedProgram.value=id},
  removed(id){
    programs.value=programs.value.filter(p=>p.id!==id)
    if(program.value.id===id){dirty.value=false;sourceOpen.value=false;projectDialog.value=false;mappingDialog.value=false;void choose('')}
  },
}
let initialized=false
watch(()=>route.path==='/task'?route.query.programId:undefined,async id=>{
  if(initialized&&typeof id==='string'&&id&&id!==program.value.id){
    try{await openForEditing(id)}catch(e){fail(e)}
  }
})
onMounted(async()=>{try{
  await load()
  const requested=String(route.query.programId||localStorage.getItem('wcs.program.selected')||'')
  if(requested&&programs.value.some(p=>p.id===requested))await choose(requested)
  else if(route.query.programId)fail(new Error(localIssue('TASK_REMOVED', '该任务已被移除。', '请刷新任务列表')))
  timer=setInterval(poll,400)
}catch(e){fail(e)}finally{initialized=true}})
onUnmounted(()=>{if(editor)editor.value=null})
onUnmounted(()=>{clearInterval(timer);cancelDirectoryAccess()})
</script>
<template>
<div class="page">
  <p v-if="error" role="alert" class="error message">{{error}} <button @click="error=''">关闭</button></p>
  <p v-if="showCallerError" role="alert" class="error message">请在 TASK 根节点选择调用应用，或将调用方式改为「WCS 内部」（WCS_UI_CALLER_REQUIRED）。<button @click="showCallerError=false">关闭</button></p>
  <p v-if="directoryAccess" role="status" class="info message">
    请在浏览器的文件夹选择窗口中确认本机保存目录。
    <button type="button" @click="cancelDirectoryAccess">取消等待</button>
  </p>
  <p v-if="!dirty&&run?.state==='waiting_recovery'&&runMessage" role="status" class="message warning">{{runMessage}}</p>
  <p v-else-if="notice&&!dirty" :role="notice.tone==='error'?'alert':'status'" class="message" :class="notice.tone">{{notice.text}}</p>
  <section class="project-bar panel" aria-label="工程文件">
    <DesignIcon name="task/imgFrame14" />
    <select class="program-picker" aria-label="打开程序" :value="program.id" :disabled="busy||inFlight" @change="choose(($event.target as HTMLSelectElement).value)"><option value="">选择程序 / 新工程</option><option v-for="p in programs" :key="p.id" :value="p.id">{{p.name}}</option></select>
    <button :disabled="busy||inFlight" @click="newProject">新建</button><button :disabled="busy||inFlight" @click="importDialog=true">导入</button>
    <button class="accent" :disabled="busy||inFlight||directoryLoading" @click="save">保存{{dirty?' *':''}}</button>
    <span class="spacer"/><button class="project-title" :disabled="inFlight" aria-label="工程设置" @click="projectDialog=true">{{program.name}}</button>
    <button v-if="canPickDirectory" :disabled="busy||inFlight||directoryLoading" aria-label="选择保存目录" :title="localPath" @click="browse()">保存目录</button><button :disabled="busy||dirty||!program.id" @click="showSource">JS 脚本</button><button :disabled="busy||dirty||!program.id" @click="exportProject">导出</button>
    <input ref="fileInput" class="hidden" type="file" multiple accept=".zip,.js,.xml" @change="importProject"><input ref="folderInput" class="hidden" type="file" webkitdirectory @change="importProject">
  </section>
  <div class="workspace">
    <section class="panel tree-panel" aria-label="程序树区域">
      <div class="tree-heading"><DesignIcon name="task/imgFrame1" /><strong>程序步骤</strong><span class="spacer"/><button aria-label="展开全部" @click="collapsed=new Set()">展开全部</button><button aria-label="折叠全部" @click="collapsed=new Set(treeRows.filter(r=>r.hasChildren).map(r=>r.key))">折叠全部</button></div>
      <div class="tree-program"><strong>{{program.name}}</strong><span :class="['tag',dirty||run?.state==='waiting_recovery'?'warn':'info']">{{!program.id?'新工程':dirty?'未保存':inFlight?runLabel:'已保存'}}</span><small v-if="run&&!dirty">{{runMessage}}</small></div>
      <div class="tree-scroll" role="tree" aria-label="程序步骤">
        <div v-for="r in visibleRows" :key="r.key" class="tree-row" :class="{selected:!r.referenced&&anchor===r.node.id,current:current(r)&&inFlight,paused:current(r)&&pausableStates.includes(run?.state||''),failed:current(r)&&run?.state==='failed',completed:completed(r)}" role="treeitem" :aria-level="r.depth+1" :aria-expanded="r.hasChildren?!collapsed.has(r.key):undefined" :aria-current="current(r)?'step':undefined">
          <span class="step-number">{{numberedRows.get(r.key)||''}}</span>
          <span v-if="r.depth" class="tree-guides" :style="{width:r.depth*22+'px'}" aria-hidden="true"><i v-for="d in r.depth" :key="d" /></span>
          <button class="fold" :aria-label="(collapsed.has(r.key)?'展开 ':'折叠 ')+(r.node.label||r.node.type)" :disabled="!r.hasChildren" @click="toggle(r.key)"><DesignIcon :name="r.hasChildren&&!collapsed.has(r.key)?'task/imgFrame17':'task/imgFrame15'" /></button>
          <button class="node" :disabled="inFlight||r.referenced" @click="selectTree(r)"><span class="node-icon" :class="r.node.type.toLowerCase()"><DesignIcon :name="nodeIcons[r.node.type]||'task/imgFrame22'" /></span><span class="node-copy"><span class="node-label">{{r.node.taskName||r.node.label||typeNames[r.node.type]}}</span><small><span class="node-type">{{r.node.type}}</span> · {{nodeSummary(r.node)}}</small></span></button>
          <span v-if="current(r)&&inFlight" class="step-badge"><DesignIcon :name="run?.state==='paused'?'running/imgFrame33':'running/imgFrame21'" />{{run?.state==='running'?'当前执行':runLabel||'当前执行'}}</span><span v-else-if="current(r)&&run?.state==='failed'" class="tag err">失败</span><span v-else-if="current(r)&&run?.state==='cancelled'" class="tag warn">已停止</span><DesignIcon v-else-if="completed(r)" name="task/imgFrame27" /><span v-if="r.node.type==='REPEAT'&&iteration(r)" class="tag info">{{iteration(r)}} / {{repeatModeOf(r.node)==='forever'?'∞':repeatCountOf(r.node)}}</span>

        </div>
        <div v-if="!visibleRows.length" class="empty"><strong>程序中还没有步骤</strong><p>在右侧选择节点类型，填写内容后点击“添加节点”。</p></div>
      </div>
      <div class="tree-legend"><span><DesignIcon name="task/imgFrame25" />选中</span><span><DesignIcon name="task/imgFrame26" />当前执行</span><span><DesignIcon name="task/imgFrame27" />已完成</span></div>
    </section>
    <section class="panel editor-panel" aria-label="节点编辑区域">
      <fieldset :disabled="inFlight||busy" class="editor-fields fields" @input="selectedInTree&&(dirty=true)" @change="selectedInTree&&(dirty=true)">
        <div class="editor-heading"><strong>节点编辑</strong><small>步骤 {{stepNumber}}</small></div>
        <div class="editor-pair">
        <label>节点类型<select aria-label="节点类型" v-model="nodeType" @change="beginDraft"><option v-if="selected.type==='TASK'" value="TASK" disabled>TASK · 任务</option><option v-for="t in types" :key="t" :value="t">{{t}} · {{typeNames[t]}}</option></select></label>
        <label v-if="selected.type!=='TASK'">节点名称（程序树显示）<input aria-label="节点名称" v-model="selected.label"></label></div>
<TaskRootSettings v-if="selected.type==='TASK'" v-model:external="externalAccess" :node="selected" :program-id="program.id" @changed="dirty=true"/>
<template v-if="selected.type==='PROTOCOL'">
<div class="editor-pair"><label>应用<select aria-label="应用" :value="selected.appId||''" @change="pickApp"><option value="">请选择应用</option><option v-for="a in appChoices" :key="a.id" :value="a.id">{{a.name}} · AppID {{a.id}}</option></select></label>
<label>独立协议<select aria-label="独立协议" :disabled="!selected.appId" :value="`${selected.appId}:${chosen?.protocol_id??selected.protocolId}`" @change="pick"><option :value="`${selected.appId}:undefined`">请选择该应用下的协议</option><option v-for="p in appProtocols" :key="p.protocol_id" :value="`${p.app_id}:${p.protocol_id}`" :disabled="!p.available">{{p.protocol_name}} {{p.reason}}</option></select></label></div>
<label v-if="(chosen?.operations.length||0)>1">操作<select v-model="selected.operation" @change="changeOperation"><option v-for="op in chosen?.operations||[]" :key="op" :value="op">{{chosen?.operation_schemas?.[op]?.label||(op==='read'?'读取协议返回值':'执行完整协议')}}</option></select></label>
<p v-else-if="operationSchema">执行方式：{{operationSchema.label}}</p>
<p v-if="operationSchema" class="muted">{{operationSchema.description}}</p><p v-if="unsupportedOutputs.length" class="error">此操作不再支持旧输出 {{unsupportedOutputs.join(', ')}}。<button @click="changeOperation">重置输入与输出映射</button></p>
<p v-if="chosen?.function_api===3051" class="muted">直接填写站点，例如 AP0，无需引号或 JSON；系统自动生成导航请求。也可填写 =task.station 引用任务参数。</p>
<p v-else-if="selected.operation==='execute' && !hasLiftHeight(selected)" class="muted">输入 JSON 字面量，表达式以 = 开头，例如 =task.station。</p>
<template v-if="selected.operation==='execute'">
  <label v-for="f in inputFields" :key="f.field_name">
    <template v-if="f.field_name==='height' && hasLiftHeight(selected)">
      <span>高度(mm){{f.required?' *':''}}</span>
      <input aria-label="高度(mm)" aria-describedby="lift-height-range" type="number" inputmode="decimal"
        min="0" :max="liftHeightMaxMm" step="any" :required="f.required&&!liftHeightExpression"
        placeholder="0–60" :value="liftHeightExpression?'':fields.height"
        @input="fields.height=($event.target as HTMLInputElement).value">
      <small id="lift-height-range">最高 {{liftHeightMaxMm}} mm（协议值 {{liftHeightProtocolMax}}）。</small>
      <small v-if="liftHeightExpression">原高度表达式 {{liftHeightExpression}}。填写数字后使用固定高度。</small>
    </template>
    <template v-else>
      {{navigationStation(f.field_name)?'目标站点':`${f.field_name} · ${f.logical_type}`}} {{f.required?'*':''}}
      <input v-model="fields[f.field_name]" :aria-label="navigationStation(f.field_name)?'目标站点':f.field_name" :placeholder="navigationStation(f.field_name)?'例如 AP0，或 =task.station':'JSON 或 =表达式'">
      <small v-if="navigationStation(f.field_name)">填写当前地图中的站点 ID，保留大小写。</small>
      <small v-else-if="f.constraints">{{pretty(f.constraints)}}</small>
    </template>
  </label>
</template>
<button type="button" class="mapping-button" :disabled="!chosen" @click="mappingDialog=true">超时设置与返回值映射 ›</button><p v-if="selected.completionOutputs?.arrived" class="muted">节点完成 / arrived → {{selected.completionOutputs.arrived}}</p></template>
<p v-if="selected.resultSources" class="muted">此节点由旧组合状态读取迁移而来，依次执行独立查询，再按原字段汇总结果和参数映射。</p>
<template v-if="selected.type==='SET'"><label>目标<input v-model="selected.target" placeholder="task.name / system.name"></label><label>值<textarea v-model="valueText" placeholder="JSON 或 =表达式"/></label></template>
<template v-if="selected.type==='REPEAT'"><div class="repeat-options" role="group" aria-label="重复方式"><button type="button" :class="{primary:repeatModeOf(selected)==='forever'}" @click="setRepeatMode(selected,'forever');dirty=selectedInTree||dirty">一直重复</button><button type="button" :class="{primary:repeatModeOf(selected)==='count'}" @click="setRepeatMode(selected,'count');dirty=selectedInTree||dirty">重复几次</button></div><label v-if="repeatModeOf(selected)==='count'">重复次数<input aria-label="重复次数" type="number" min="1" :max="maxRepeatCount" step="1" :value="repeatCountOf(selected)" @input="setRepeatCount(selected,($event.target as HTMLInputElement).value)"><small>填写 1～1000000 的整数；每次执行完整的子节点序列。</small></label><p v-else-if="repeatModeOf(selected)==='forever'" class="muted">持续重复，直到停止任务；暂停后可以恢复。</p><p v-else class="muted">此旧节点仍按原结束条件执行：<code>{{selected.condition}}</code>。选择重复方式后替换原条件。</p></template>
<label v-if="['IF','ELSEIF','WHILE','WAIT'].includes(selected.type)">JS 条件<input v-model="selected.condition" placeholder="task.count &lt; 10 / system.ready === true"></label><template v-if="selected.type==='WAIT'"><label v-if="!selected.condition">等待毫秒<input type="number" v-model.number="selected.durationMs" min="0"></label><label v-else>条件等待超时毫秒<input type="number" v-model.number="selected.timeoutMs" min="1"></label></template>
<template v-if="selected.type==='CALL'"><label>子程序<select v-model="selected.programId"><option value="">内嵌节点（共享参数）</option><option v-for="p in programs.filter(p=>p.id!==program.id)" :key="p.id" :value="p.id">{{p.name}}</option></select></label><template v-if="selected.programId"><label>输入 JSON（支持 {"expr":"task.x"}）<textarea v-model="inputText"/></label><label>输出映射 JSON（如 {"out":"task.answer"}）<textarea v-model="outputText"/></label><p>引用子程序使用独立任务参数，启动时冻结程序与参数。</p></template></template>
<template v-if="selected.type==='SCRIPT'"><label>JS 语句块<textarea class="code code-editor" v-model="selected.script" spellcheck="false"/></label><p class="muted">支持函数和 JS 语句嵌套，也可添加子节点。单块默认最长 500ms，块结束后响应暂停。</p></template>
      </fieldset>
      <div class="editor-actions">
        <div class="insert-row"><label>插入位置<select aria-label="插入位置" v-model="placement" :disabled="inFlight"><option value="root">根节点末尾</option><option value="child">选中节点的子节点</option><option value="after">选中节点之后</option></select></label><button class="primary" :disabled="selected.type==='TASK'||inFlight||busy" @click="add">添加节点</button></div>
        <div class="move-row"><span class="muted">{{anchor?'左侧已选中节点':'先在左侧选择要调整的节点'}}</span><button :disabled="selected.type==='TASK'||!selectedInTree||inFlight" @click="move(-1)"><DesignIcon name="task/imgFrame29" />上移</button><button :disabled="selected.type==='TASK'||!selectedInTree||inFlight" @click="move(1)"><DesignIcon name="task/imgFrame30" />下移</button><button class="danger" :disabled="selected.type==='TASK'||!selectedInTree||inFlight" @click="remove">删除</button></div>
        <div class="run-row"><button class="run-button accent" :disabled="busy||inFlight||dirty||!program.id" @click="start()"><DesignIcon name="task/imgFrame31" />运行程序</button><button v-if="navigationConfirmation" class="danger" :disabled="busy||inFlight" @click="confirmNavigationRestart">取消当前导航并重跑</button><template v-if="inFlight"><button :disabled="controlPending||pausableStates.includes(run!.state)||['resuming','stopping'].includes(run!.state)" @click="control('pause')">暂停</button><button :disabled="controlPending||!pausableStates.includes(run!.state)" @click="control('resume')">恢复</button><button class="danger" :disabled="controlPending||run!.state==='stopping'" @click="control('stop')">{{run!.state==='stopping'?'停止中':'停止'}}</button></template><strong v-if="run" :class="{error:run.state==='failed'}">{{runLabel}}</strong><small v-else class="muted">{{dirty?'保存工程后可运行':'运行进度直接显示在左侧程序树'}}</small></div>
        <p v-if="run" class="run-message" :class="{error:run.state==='failed'}">{{runMessage}}<span v-if="diagnostic?.codes">（{{diagnostic.codes}}）</span>
          <span v-if="diagnostic?.original" class="original-feedback">{{diagnostic.original}}</span>
        </p>
      </div>
    </section>
  </div>
  <div v-if="projectDialog" class="modal-mask" @click.self="projectDialog=false"><section v-modal class="panel modal" role="dialog" aria-modal="true" aria-label="工程设置"><h3>工程设置</h3><p v-if="error" role="alert" class="tag err">{{error}}</p><label class="field">程序名称<input v-model="program.name" aria-label="程序名称" :disabled="inFlight||busy" @input="dirty=true" /></label>
    <template v-if="canPickDirectory">
      <label class="field">本机保存目录<button aria-label="选择本机保存目录" :disabled="inFlight||busy||directoryLoading" @click="browse()">{{localPath}} ▾</button></label>
      <p class="form-help">选择本机文件夹，保存时在其中按程序名创建工程文件夹，写入 program.js 和 steps.xml。</p>
    </template>
    <p v-else class="form-help">工程保存在 WCS 中。如需下载 program.js 和 steps.xml，请在保存后点击「导出」。</p>
    <div class="toolbar footer"><span class="spacer"/><button @click="projectDialog=false">完成</button></div></section></div>
  <div v-if="importDialog" class="modal-mask" @click.self="!busy&&(importDialog=false)"><section v-modal class="panel modal" role="dialog" aria-label="导入程序"><h3>导入程序</h3><p class="form-help">选择包含 program.js 和 steps.xml 的工程 ZIP、文件对或文件夹，导入后在程序树中继续编辑。</p><div class="import-options"><button :disabled="busy" @click="fileInput?.click()">选择 ZIP / JS 与 XML 文件</button><button :disabled="busy" @click="folderInput?.click()">选择工程文件夹</button></div><p v-if="error" role="alert" class="tag err">{{error}}</p><div class="toolbar footer"><span class="spacer"/><button :disabled="busy" @click="importDialog=false">取消</button></div></section></div>
  <div v-if="mappingDialog" class="modal-mask" @click.self="mappingDialog=false"><section v-modal class="panel modal mapping-dialog" role="dialog" aria-label="超时设置与返回值映射"><h3>超时设置与返回值映射</h3><fieldset :disabled="inFlight||busy" class="fields" @input="selectedInTree&&(dirty=true)"><label>协议超时<select aria-label="协议超时来源" :value="selected.timeoutMs == null ? 'inherit' : 'custom'" @change="setTimeoutSource(($event.target as HTMLSelectElement).value)"><option value="inherit">继承执行协议</option><option value="custom">本步骤单独设置</option></select></label>
<label v-if="selected.timeoutMs != null">本步协议超时（毫秒）<input type="number" v-model.number="selected.timeoutMs" min="100" max="3600000" step="1"></label><small v-else>协议默认值 {{ chosen?.timeout_ms ?? '待选择协议' }} 毫秒。健康执行没有整单时限。</small>
<div v-if="outputFields.length||completionFields.length" class="muted"><p>返回值映射（可选）：右侧填写 task.navCode、task.arrived 等参数目标，留空则不映射。</p><p><code>task.xxx</code>：自动创建本次运行参数，后续节点可读取，无需预先登记。不会写回程序默认参数，也不会传到其他任务。</p><p><code>system.xxx</code>：须先在“参数设置”创建同名、类型匹配的系统参数；写入后持久保存，多任务共享。</p><p>只在节点成功完成后写入；失败请查看运行错误码。引用子程序使用独立 task 参数，须通过 CALL 输入/输出映射传递。</p></div>
<label v-for="f in outputFields" :key="f.field_name">{{f.group||'协议返回值'}} · {{f.field_name}} →<input :value="outputTarget(f.field_name)" :aria-label="`映射 ${f.field_name}`" :placeholder="outputPlaceholder(f.field_name)" @input="mapOutput(f.field_name,($event.target as HTMLInputElement).value)"><small v-if="f.description">{{f.description}}</small></label>
<template v-if="completionFields.length"><strong>节点完成信息（WCS 判定）</strong><p class="muted">仅到站后产生，不属于 3051 原生协议响应。例如将 arrived 映射到 task.arrived，后续条件填写 task.arrived === true。</p><label v-for="f in completionFields" :key="f.field_name">{{f.field_name}} →<input :value="outputTarget(f.field_name,true)" :aria-label="`映射 ${f.field_name}`" :placeholder="outputPlaceholder(f.field_name)" @input="mapOutput(f.field_name,($event.target as HTMLInputElement).value,true)"><small>{{f.description}}</small></label></template></fieldset><div class="toolbar footer"><span class="spacer"/><button @click="mappingDialog=false">完成</button></div></section></div>
  <div v-if="sourceOpen" class="modal-backdrop" @click.self="sourceOpen=false"><section v-modal class="dialog source-dialog" role="dialog" aria-modal="true" aria-label="生成的 JS"><div class="dialog-heading"><div><h3>{{program.name}} / program.js</h3><p class="muted">与 steps.xml 配套保存，运行时执行此生成代码。</p></div><button @click="sourceOpen=false">关闭</button></div><textarea aria-label="生成的 JS 代码" readonly :value="source" spellcheck="false"/></section></div>
</div>
</template>
<style scoped>
.page{display:flex;flex-direction:column;gap:14px;min-height:650px;height:calc(100dvh - 196px)}.page h3,.page p{margin:0}.panel{min-width:0}.project-bar{display:flex;align-items:center;gap:10px;padding:12px 16px;min-height:64px;flex-shrink:0}.program-picker{width:200px;min-width:120px;flex:none;height:38px;min-height:38px}.project-title{border:0;background:none;color:var(--muted);font-size:12px;overflow:hidden;text-overflow:ellipsis;max-width:230px;justify-content:flex-end}.workspace{display:grid;grid-template-columns:minmax(300px,1.335fr) minmax(420px,1fr);gap:20px;flex:1;min-height:0}.tree-panel,.editor-panel{display:flex;flex-direction:column;min-height:0;overflow:hidden}.tree-heading{display:flex;align-items:center;gap:12px;padding:16px 16px 8px}.tree-heading strong{font-size:15px;font-weight:500}.tree-heading button{font-size:12px;padding:6px 10px}.tree-program{padding:8px 16px 12px;display:flex;gap:10px;align-items:center;flex-wrap:wrap}.tree-program strong{font-size:13px;font-weight:500}.tree-program small{font-size:12px;color:var(--muted);width:100%}.tree-scroll{overflow:auto;flex:1;min-height:0;padding:0 16px 12px}.tree-row{display:flex;align-items:center;gap:8px;min-height:54px;margin:4px 0;border-radius:5px;padding:6px 8px;position:relative}.tree-row.selected{background:var(--selected)}.tree-row.current{background:var(--primary-soft);animation:stepPulse 1.6s ease-in-out infinite}.tree-row.paused{background:#fff4df;box-shadow:inset 3px 0 0 var(--accent);animation:none}.tree-row.failed{background:#fce9ed;box-shadow:inset 3px 0 0 var(--err)}.step-number{font-size:12px;color:#94a3b8;width:18px;flex:none}.tree-guides{display:flex;flex:none;align-self:stretch}.tree-guides i{width:22px;flex:none;border-left:1px solid var(--border)}.fold{border:0;padding:0;min-height:22px;width:12px;background:none;flex:none}.fold:disabled{opacity:.65;cursor:default}.node{flex:1;min-width:0;display:flex;align-items:center;gap:10px;border:0;padding:0;min-height:38px;background:none;text-align:left;justify-content:flex-start;white-space:normal;font-weight:400}.node:disabled{opacity:1;color:inherit;cursor:default}.node-icon{display:flex;align-items:center;justify-content:center;width:32px;height:32px;flex:none;border-radius:4px;background:var(--primary-soft)}.node-icon.repeat,.node-icon.if,.node-icon.elseif,.node-icon.else,.node-icon.while{background:#fff4df}.node-icon.wait{background:#fff5e7}.node-icon.call,.node-icon.script{background:#e9f4f7}.node-copy{display:grid;gap:2px;min-width:0;flex:1}.node-label{font-weight:500;line-height:20px;font-size:13px;overflow-wrap:anywhere}.node-copy small{font-size:12px;line-height:18px;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:100%}.node-type{font-size:11px}.step-badge{display:flex;align-items:center;gap:4px;font-size:11px;white-space:nowrap;color:var(--primary-text)}.tree-legend{margin:0 16px;padding:12px 0;border-top:1px solid var(--border);display:flex;gap:20px;font-size:12px;color:var(--muted)}.tree-legend>span{display:flex;align-items:center;gap:6px}.empty{padding:60px 24px;text-align:center;color:var(--muted)}.empty p{margin-top:12px}.editor-fields{flex:1;overflow:auto;border:0;margin:0;min-width:0;padding:16px 20px}.fields{display:flex;flex-direction:column;gap:12px}.fields label,.dialog label,.modal label.field{display:grid;gap:6px;font-size:13px;font-weight:500}.fields p,.fields small{font-size:12px;line-height:1.7;font-weight:400}.fields input,.fields select{font-weight:400}.fields textarea{min-height:100px}.fields .code{min-height:240px}.editor-heading{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:0}.editor-heading strong{font-size:15px;font-weight:500}.editor-heading small{color:var(--muted)}.editor-pair{display:grid;grid-template-columns:1fr 1fr;gap:12px}.mapping-button{align-self:flex-start;margin-top:2px;font-size:12px}.repeat-options{display:flex;gap:8px}.editor-actions{padding:12px 20px 16px;display:grid;gap:10px;flex:none}.insert-row,.move-row,.run-row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}.insert-row{border-top:1px solid var(--border);padding-top:12px;align-items:flex-end}.insert-row label{display:grid;gap:6px;flex:1;font-size:13px}.insert-row select{min-width:0}.insert-row button{margin-bottom:2px}.move-row>span{display:none}.run-row{border-top:1px solid var(--border);padding-top:10px}.run-row small,.run-message{font-size:12px;color:var(--muted)}.run-row strong{font-size:12px;color:var(--primary-text)}.run-message{overflow-wrap:anywhere}.message{padding:10px 12px;font-size:13px;border-radius:4px;flex:none}.message.error{background:#fce9ed}.notice{background:#e8f5ef;color:var(--ok)}.error{color:var(--err)}.muted{color:var(--muted)}.hidden{display:none}.file-actions{display:flex;gap:8px}.dialog{display:flex;flex-direction:column;gap:16px}.dialog-heading{display:flex;justify-content:space-between;align-items:center;gap:12px}.source-dialog{width:min(1100px,96vw);height:82dvh}.source-dialog textarea{flex:1;min-height:0;white-space:pre;resize:none;font:12px/1.8 Consolas,monospace;background:#1c2e3c;color:#eef7ff}.import-options{display:grid;gap:12px;margin:20px 0}.mapping-dialog{width:min(820px,96vw)}.mapping-dialog fieldset{border:0;padding:0;margin:0}@media(max-width:1200px){.project-bar{flex-wrap:wrap}.project-title{max-width:180px}.workspace{grid-template-columns:minmax(280px,1.1fr) minmax(380px,1fr)}.tree-heading{gap:8px}.tree-heading button{font-size:11px;padding:6px}.page{min-height:720px}}@media(max-width:950px){.workspace{grid-template-columns:1fr}.page{height:auto}.tree-panel{min-height:360px;max-height:60vh}.editor-fields{max-height:65vh}.editor-actions{position:sticky;bottom:0;background:white}.project-title{display:none}.project-bar>.spacer{display:none}}
.message.info{background:var(--primary-soft);color:var(--primary-text)}
.message.warning{background:#fff4df;color:var(--warn)}
.original-feedback{display:block;white-space:normal;max-height:5em;overflow:auto}
.tree-program small,.message{overflow-wrap:anywhere}
</style>
