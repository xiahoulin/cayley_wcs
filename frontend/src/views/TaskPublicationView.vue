<script setup lang="ts">
import { computed, inject, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError, post, type PageData } from '../api/client'
import { formError, localIssue } from '../utils/diagnostic'
import TableFooter from '../components/TableFooter.vue'
import { cleanupDeletedProject, listPendingProjectCleanups, rememberDeleteRequest, forgetDeleteRequest } from '../program/localProject'
import { taskEditorKey } from '../program/taskEditor'
import { auth } from '../store/auth'
import { confirmAction } from '../utils/confirm'
import { usePagination } from '../utils/pagination'

interface TaskRow {
  programId:string; programName:string; taskName:string; taskCode:string
  ownerAppId:number|null; callerName:string; callerCode:string; protocolName:string; protocolLabel:string
  published:boolean; taskVersion:number|null; everPublished:boolean; managementToken:string
}
type Action = 'publish'|'withdraw'|'delete'
const router=useRouter(),route=useRoute(),editor=inject(taskEditorKey)
const rows=ref<TaskRow[]>([]),search=ref(''),state=ref('all')
const loading=ref(false),working=ref(false),error=ref(''),notice=ref('')
const pending=ref<Array<{programId:string;projectName:string}>>([])
let listedScope=''
const disabled=computed(()=>loading.value||working.value)
const stateOf=(r:TaskRow)=>r.published?'published':r.everPublished?'withdrawn':'draft'
const stateName={published:'已发布',withdrawn:'已下架',draft:'草稿'}
const filtered=computed(()=>{
  const q=search.value.trim().toLowerCase()
  return rows.value.filter(r=>(state.value==='all'||state.value===stateOf(r))&&
    [r.taskName,r.taskCode,r.callerName,r.callerCode,r.protocolLabel].some(s=>String(s||'').toLowerCase().includes(q)))
})
const {page,total,items}=usePagination(filtered)
watch([search,state],()=>{page.value=1})
function refreshPending(){
  try{pending.value=listedScope&&listedScope===auth.localProjectScope
    ?listPendingProjectCleanups(listedScope).filter(p=>!rows.value.some(r=>r.programId===p.programId)):[]}
  catch{pending.value=[];error.value=error.value||localIssue('STORAGE_UNAVAILABLE', '浏览器存储不可用，无法读取本机文件清理记录。', '请检查浏览器存储权限')}
}
async function load(clear=true) {
  loading.value=true
  if(clear){error.value='';notice.value=''}
  const scope=auth.localProjectScope
  try{
    const result=await post<PageData<TaskRow>>('/program/task/list')
    rows.value=result.rows
    listedScope=result.rows.length===result.totals?scope:''
  }catch(e){listedScope='';rows.value=[];error.value=[error.value,message(e)].filter(Boolean).join(' ')}
  finally{refreshPending();loading.value=false}
}
watch(()=>route.path==='/task-publication',active=>{
  if(active){void load()}
},{immediate:true})
function message(e:unknown){return formError(e,'PUBLICATION','请核对任务的发布状态和本机工程目录')}
function publishReason(r:TaskRow) {
  if(!r.ownerAppId)return '请在 TASK 根节点将调用方式改为「外部访问」，并选择调用应用。'
  if(!r.taskCode)return '请在 TASK 根节点填写对外任务编码。'
  if(!r.protocolLabel)return '请在 TASK 根节点选择任务协议。'
  if(!r.protocolName)return '所选协议不可用，请返回任务编排重新选择。'
  return ''
}
async function edit(r:TaskRow) {
  if(disabled.value)return
  working.value=true;error.value='';notice.value=''
  try{
    if(editor?.value&&!await editor.value.open(r.programId))return
    await router.push({path:'/task',query:{programId:r.programId}})
  }catch(e){error.value=message(e)}
  finally{working.value=false}
}
const actionTitle=(a:Action,r:TaskRow)=>a==='delete'?'删除任务':a==='withdraw'?'下架任务':r.published?'发布新版本':'发布任务'
function confirmText(a:Action,r:TaskRow) {
  if(a==='delete')return `永久删除「${r.taskName}」的工程、全部发布版本、任务记录及关联工程文件？运行中、设备占用未解除或被其他工程引用时，WCS 会阻止删除。本机只清理当前浏览器已登记的工程文件。其他电脑和导出副本需自行清理。`
  if(a==='withdraw')return `下架「${r.taskName}」后，调用应用将无法启动新作业，已受理的运行继续执行。确认下架？`
  return `将「${r.taskName}」已保存的编排发布给「${r.callerName||r.callerCode}」。${r.published?'新版本将接替当前版本。':''}确认发布？`
}
async function apply(a:Action,r:TaskRow) {
  if(disabled.value)return
  working.value=true;error.value='';notice.value=''
  const scope=auth.localProjectScope
  const handle=editor?.value
  let locked=false
  try{
    if(a==='delete'&&!scope)throw new Error(localIssue('PROJECT_OWNER', '请重新登录以确认本机工程文件的归属。'))
    const conflict=handle?.conflict(r.programId,a!=='withdraw')
    if(conflict)throw new Error(localIssue('PROJECT_CONFLICT',conflict))
    if(!await confirmAction(confirmText(a,r),actionTitle(a,r)))return
    handle?.lock(r.programId);locked=true
    if(a==='delete')rememberDeleteRequest(r.programId,r.programName,scope)
    try{await post('/program/task/'+a,{programId:r.programId,managementToken:r.managementToken})}
    catch(e){
      // A dropped response can still be a committed deletion. Only a complete, fresh list can offer local cleanup.
      if(a==='delete'&&e instanceof ApiError&&e.code!==404)forgetDeleteRequest(r.programId,scope)
      throw e
    }

    if(a==='delete'){
      handle?.removed(r.programId)
      try{if(localStorage.getItem('wcs.program.selected')===r.programId)localStorage.removeItem('wcs.program.selected')}catch{ /* Local bookmarks can be unavailable. */ }
      rows.value=rows.value.filter(row=>row.programId!==r.programId)
      try{await cleanupDeletedProject(r.programId,r.programName,scope);notice.value=`已删除「${r.taskName}」。`}
      catch(e){error.value=`服务器已删除「${r.taskName}」，本机文件仍待清理。${message(e)}`}
      finally{refreshPending()}
    }else notice.value=`「${r.taskName}」已${a==='publish'?'发布':'下架'}。`
  }catch(e){error.value=message(e)}
  finally{
    if(locked){
      handle?.lock('')
      await load(false)
    }
    working.value=false
  }
}
async function retry(project:{programId:string;projectName:string}){
  if(disabled.value||!auth.localProjectScope)return
  working.value=true;error.value='';notice.value=''
  try{
    await cleanupDeletedProject(project.programId,project.projectName,auth.localProjectScope)
    notice.value=`已清理「${project.projectName}」的本机工程文件。`
  }catch(e){error.value=message(e)}
  finally{refreshPending();working.value=false}
}
</script>

<template>
  <div class="publications">
    <div class="filter-bar">
      <label class="filter-field"><span>搜索</span><input v-model="search" type="search" placeholder="任务名称、编码、调用应用或协议" /></label>
      <label class="filter-field"><span>发布状态</span><select v-model="state"><option value="all">全部状态</option><option v-for="(label,key) in stateName" :key="key" :value="key">{{label}}</option></select></label>
      <span class="spacer"/><button :disabled="disabled" @click="load()">刷新</button>
    </div>
    <p v-if="error" role="alert" class="tag err">{{error}}</p>
    <p v-if="notice" role="status" class="tag ok">{{notice}}</p>
    <div v-for="p in pending" :key="p.programId" class="cleanup" role="status">
      <span>「{{p.projectName}}」的本机工程文件待清理。</span><button :disabled="disabled" @click="retry(p)">重试清理</button>
    </div>
    <p class="info-banner">任务名称、调用应用和任务协议取自最近一次保存的编排。已发布版本仍可调用，直到发布新版本或下架。</p>
    <div class="panel table-panel"><table aria-label="任务发布列表">
      <thead><tr><th>任务名称</th><th>任务编码</th><th>调用应用</th><th>任务协议</th><th>操作</th></tr></thead>
      <tbody><tr v-for="r in items" :key="r.programId">
        <td><strong>{{r.taskName}}</strong><small><span class="tag" :class="r.published?'ok':r.everPublished?'warn':'muted'">{{stateName[stateOf(r)]}}{{r.published&&r.taskVersion?' · v'+r.taskVersion:''}}</span></small></td>
        <td><code>{{r.taskCode||'—'}}</code></td>
        <td>{{r.callerName||(r.ownerAppId?'调用应用不可用':'WCS 内部')}}<small v-if="r.callerCode">{{r.callerCode}}</small></td>
        <td>{{r.protocolLabel||'未选择协议'}}</td>
        <td class="actions">
          <button :disabled="disabled" @click="edit(r)">编辑</button>
          <button :disabled="disabled||!!publishReason(r)" :title="publishReason(r)" @click="apply('publish',r)">{{r.published?'发布新版本':'发布'}}</button>
          <button v-if="r.published" :disabled="disabled" @click="apply('withdraw',r)">下架</button>
          <button class="danger" :disabled="disabled" @click="apply('delete',r)">删除</button>
        </td>
      </tr><tr v-if="!items.length"><td colspan="5"><div class="empty-state">{{loading?'正在加载任务…':error?'未能显示任务，请刷新重试。':rows.length?'暂无符合条件的任务':'暂无已保存的任务'}}</div></td></tr></tbody>
    </table><TableFooter v-model:page="page" :total="total" /></div>
  </div>
</template>

<style scoped>
.cleanup{display:flex;align-items:center;gap:8px;margin:0 0 12px;color:var(--warn)}
.cleanup button{min-height:28px;padding:2px 8px}
</style>
