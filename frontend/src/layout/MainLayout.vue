<script setup lang="ts">
import { computed, nextTick, provide, ref, shallowRef, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { auth } from '../store/auth'
import { signOut as endSession, signOutEverywhere } from '../api/client'
import { navigation, routeContexts } from './navigation'
import { taskEditorKey, type TaskEditorHandle } from '../program/taskEditor'
import DesignIcon from '../components/DesignIcon.vue'
import SsoMembers from '../components/SsoMembers.vue'
import { trustedSite } from '../store/ssoMembers'
import { confirmAction } from '../utils/confirm'

const managementSite = trustedSite(document.head, location.href, import.meta.env.VITE_BASE_API || '/api')

const signingOut=ref(false)
async function globalSignOut() {
  if (signingOut.value || !auth.isSso || !window.confirm(
    '确认退出本次单点登录吗？WCS 将退出，并通知 Keycloak 注销使用同一次登录的其他系统。请先保存工作。'
  )) return
  signingOut.value = true
  try { await signOutEverywhere() }
  catch { window.alert('未能确认退出结果。请检查当前登录状态，并分别确认其他系统是否已退出（WCS_SSO_LOGOUT_UNKNOWN）') }
  finally { signingOut.value = false }
}

async function signOut(){
  if(signingOut.value) return
  signingOut.value=true
  try { await endSession() }
  catch { window.alert('已在本页退出，但无法确认服务端注销。请关闭浏览器并联系管理员（WCS_LOGOUT_UNKNOWN）') }
  finally { signingOut.value=false }
}
const route=useRoute(),router=useRouter()
const opened=ref(['/dashboard'])
const tabStrip=ref<HTMLElement>()
provide(taskEditorKey,shallowRef<TaskEditorHandle|null>(null))
const guards=new Map<string,()=>boolean>()
provide('registerTabGuard',(path:string,guard?:()=>boolean)=>guard?guards.set(path,guard):guards.delete(path))
const active=computed(()=>navigation.find(n=>n.to===route.path)||navigation[0]!)
const componentNames:Record<string,string>={'/dashboard':'DashboardView','/task':'TaskView','/task-publication':'TaskPublicationView','/parameters':'ParameterView','/alarm':'AlarmView','/stats':'StatsView','/application':'ApplicationView','/protocol':'ProtocolView','/fault-code':'FaultCodeView','/connection':'ConnectionView','/binding-grant':'BindingGrantView','/binding-detail':'BindingDetailView','/webhook':'WebhookView','/dict':'DictView'}
const cached=computed(()=>opened.value.map(p=>componentNames[p]!).filter(Boolean))
watch(()=>route.path,async path=>{
  if(navigation.some(n=>n.to===path)&&!opened.value.includes(path))opened.value.push(path)
  await nextTick()
  tabStrip.value?.querySelector('[aria-selected="true"]')?.scrollIntoView({block:'nearest',inline:'nearest',behavior:'smooth'})
},{immediate:true})
async function closeTab(path:string){
  if(path==='/dashboard')return
  if(guards.get(path)?.()&&!await confirmAction('此页面有未保存的修改，关闭后将丢弃。是否关闭？','关闭标签'))return
  const index=opened.value.indexOf(path)
  if(route.path===path)await router.push(opened.value[Math.max(0,index-1)]!)
  opened.value=opened.value.filter(p=>p!==path)
}
const icon=(i:number)=>`${routeContexts[route.path]||'task'}/${i?'imgFrame'+i:'imgFrame'}`
</script>

<template>
  <div class="shell">
    <aside class="side" aria-label="业务菜单">
      <RouterLink class="brand" to="/dashboard"><img src="../assets/design/task-logo-0.png" width="56" height="33.25" alt="礁盘" /><span><strong>礁盘WCS</strong><small>仓库控制系统</small></span></RouterLink>
      <nav>
        <template v-for="(n,i) in navigation" :key="n.to">
          <p v-if="i===0||n.group!==navigation[i-1]?.group" class="nav-group">{{n.group}}</p>
          <RouterLink :to="n.to" class="nav-item" active-class="active"><svg v-if="n.to==='/task-publication'" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 16V3m-5 5 5-5 5 5M4 15v4a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-4"/></svg><DesignIcon v-else :name="icon(n.frame)" />{{n.label}}</RouterLink>
        </template>
      </nav>
    </aside>
    <main class="main">
      <header class="topbar">
        <div ref="tabStrip" class="menu-tabs" role="tablist" aria-label="已打开的菜单">
          <div v-for="path in opened" :key="path" class="menu-tab" :class="{active:route.path===path}">
            <button role="tab" :aria-selected="route.path===path" @click="router.push(path)">{{navigation.find(n=>n.to===path)?.label}}</button>
            <button v-if="path!=='/dashboard'" class="close-tab" :aria-label="'关闭'+navigation.find(n=>n.to===path)?.label" @click="closeTab(path)"><DesignIcon name="tab/close" /></button>
          </div>
        </div>
        <div class="user-tools"><SsoMembers v-if="managementSite && auth.managementAdmin && !signingOut" /><RouterLink class="alarm-link" to="/alarm" aria-label="查看报警"><DesignIcon name="task/imgFrame13" /></RouterLink><span class="user">{{auth.userName==='admin'?'管理员':auth.userName}}</span><button :disabled="signingOut" @click="signOut">退出</button>
          <button v-if="auth.isSso" data-testid="sso-logout" :disabled="signingOut" @click="globalSignOut">退出全部系统</button>
        </div>
      </header>
      <div v-if="auth.notice" role="alert" class="session-notice">
        <span>{{ auth.notice }}</span><button @click="auth.notice = ''">关闭</button>
      </div>
      <section class="content" :aria-label="active.label">
        <RouterView v-slot="{ Component }"><KeepAlive :include="cached"><component :is="Component" :key="route.path" /></KeepAlive></RouterView>
      </section>
    </main>
  </div>
</template>

<style scoped>
.session-notice{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:6px 24px;color:var(--err);background:var(--panel);border-bottom:1px solid var(--border)}
.shell{display:flex;height:100dvh;overflow:hidden}.side{width:208px;flex:none;padding:16px;background:var(--nav);border-right:1px solid var(--border);display:flex;flex-direction:column;gap:8px;overflow:auto}.brand{display:flex;align-items:center;gap:10px;color:var(--text);margin-bottom:0;flex:none}.brand img{object-fit:contain}.brand strong{display:block;font-size:18px;line-height:28px}.brand small{font-size:12px;line-height:18px;color:var(--muted)}nav{display:flex;flex-direction:column;gap:8px}.nav-group{font-size:12px;line-height:18px;color:var(--muted);margin:0}.nav-item{height:38px;flex:none;display:flex;align-items:center;gap:12px;padding:0 12px;border-radius:4px;font-size:13px;font-weight:500;color:var(--nav-text);white-space:nowrap}.nav-item:hover{background:var(--nav-hover)}.nav-item.active{background:var(--primary-soft);color:var(--primary-text)}.main{flex:1;display:flex;flex-direction:column;min-width:0}.topbar{height:72px;flex:none;padding:0 24px;display:flex;align-items:center;gap:24px;background:var(--panel);z-index:10}.menu-tabs{display:flex;align-items:center;gap:8px;flex:1;min-width:0;overflow:auto;scrollbar-width:none;padding:4px}.menu-tabs::-webkit-scrollbar{display:none}.menu-tab{display:flex;align-items:center;height:34px;border:1px solid var(--border);border-radius:8px 8px 0 0;flex:none;padding:0 12px;gap:8px;transition:background .15s}.menu-tab.active{height:42px;background:var(--primary-soft);border-color:#9acdf8}.menu-tab>button{min-height:0;height:100%;padding:0;border:0;background:none;border-radius:0;font-size:14px;font-weight:700;color:var(--muted)}.menu-tab.active>button{color:var(--primary-text)}.menu-tab .close-tab{width:18px;height:18px;font-weight:400;font-size:18px;line-height:18px}.close-tab:hover{background:var(--nav-hover);border-radius:3px}.user-tools{display:flex;gap:16px;align-items:center;flex:none;font-size:13px}.alarm-link{line-height:0}.content{flex:1;min-height:0;overflow:auto;padding:24px;scrollbar-gutter:stable}@media(max-width:1000px){.side{width:184px;padding:12px}.brand img{width:42px;height:auto}.topbar{padding:0 16px;gap:12px}.content{padding:20px}.user-tools{gap:10px}}@media(max-width:700px){.side{width:64px;padding:12px 8px}.brand{justify-content:center}.brand img{width:40px}.brand span,.nav-group{display:none}.nav-item{font-size:0;padding:0;justify-content:center;gap:0}.user{display:none}.topbar{gap:8px;padding:0 10px}.content{padding:16px}}
</style>
