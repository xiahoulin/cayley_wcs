<script setup lang="ts">
import { computed, nextTick, provide, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { auth } from '../store/auth'
import { navigation, routeContexts } from './navigation'
import DesignIcon from '../components/DesignIcon.vue'
import { confirmAction } from '../utils/confirm'

const route=useRoute(),router=useRouter()
const opened=ref(['/dashboard'])
const tabStrip=ref<HTMLElement>()
const guards=new Map<string,()=>boolean>()
provide('registerTabGuard',(path:string,guard?:()=>boolean)=>guard?guards.set(path,guard):guards.delete(path))
const active=computed(()=>navigation.find(n=>n.to===route.path)||navigation[0]!)
const componentNames:Record<string,string>={'/dashboard':'DashboardView','/task':'TaskView','/parameters':'ParameterView','/alarm':'AlarmView','/stats':'StatsView','/application':'ApplicationView','/protocol':'ProtocolView','/fault-code':'FaultCodeView','/connection':'ConnectionView','/binding-grant':'BindingGrantView','/binding-detail':'BindingDetailView','/webhook':'WebhookView','/dict':'DictView'}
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
          <RouterLink :to="n.to" class="nav-item" active-class="active"><DesignIcon :name="icon(i)" />{{n.label}}</RouterLink>
        </template>
      </nav>
      <footer class="side-footer"><span>REEFPLEX INDUSTRIAL</span><small>工业连接 · 任务编排</small></footer>
    </aside>
    <main class="main">
      <header class="topbar">
        <div ref="tabStrip" class="menu-tabs" role="tablist" aria-label="已打开的菜单">
          <div v-for="path in opened" :key="path" class="menu-tab" :class="{active:route.path===path}">
            <button role="tab" :aria-selected="route.path===path" @click="router.push(path)">{{navigation.find(n=>n.to===path)?.label}}</button>
            <button v-if="path!=='/dashboard'" class="close-tab" :aria-label="'关闭'+navigation.find(n=>n.to===path)?.label" @click="closeTab(path)"><DesignIcon name="tab/close" /></button>
          </div>
        </div>
        <div class="user-tools"><RouterLink class="alarm-link" to="/alarm" aria-label="查看报警"><DesignIcon name="task/imgFrame13" /></RouterLink><span class="user">{{auth.userName==='admin'?'管理员':auth.userName}}</span><button @click="auth.logout()">退出</button></div>
      </header>
      <section class="content">
        <div class="page-heading"><div><h1>{{active.label}}</h1><p>{{active.description}}</p></div><small>WCS / {{String(navigation.indexOf(active)+1).padStart(2,'0')}}</small></div>
        <RouterView v-slot="{ Component }"><KeepAlive :include="cached"><component :is="Component" :key="route.path" /></KeepAlive></RouterView>
      </section>
    </main>
  </div>
</template>

<style scoped>
.shell{display:flex;height:100dvh;overflow:hidden}.side{width:208px;flex:none;padding:16px;background:var(--nav);border-right:1px solid var(--border);display:flex;flex-direction:column;gap:8px;overflow:auto}.brand{display:flex;align-items:center;gap:10px;color:var(--text);margin-bottom:0;flex:none}.brand img{object-fit:contain}.brand strong{display:block;font-size:18px;line-height:28px}.brand small{font-size:12px;line-height:18px;color:var(--muted)}nav{display:flex;flex-direction:column;gap:8px}.nav-group{font-size:12px;line-height:18px;color:var(--muted);margin:0}.nav-item{height:38px;flex:none;display:flex;align-items:center;gap:12px;padding:0 12px;border-radius:4px;font-size:13px;font-weight:500;color:var(--nav-text);white-space:nowrap}.nav-item:hover{background:var(--nav-hover)}.nav-item.active{background:var(--primary-soft);color:var(--primary-text)}.side-footer{margin-top:auto;padding-top:24px;display:grid;gap:8px;font-size:12px;color:var(--nav-text);flex:none}.side-footer small{color:var(--muted);font-size:12px}.main{flex:1;display:flex;flex-direction:column;min-width:0}.topbar{height:72px;flex:none;padding:0 24px;display:flex;align-items:center;gap:24px;background:var(--panel);z-index:10}.menu-tabs{display:flex;align-items:center;gap:8px;flex:1;min-width:0;overflow:auto;scrollbar-width:none;padding:4px}.menu-tabs::-webkit-scrollbar{display:none}.menu-tab{display:flex;align-items:center;height:34px;border:1px solid var(--border);border-radius:8px 8px 0 0;flex:none;padding:0 12px;gap:8px;transition:background .15s}.menu-tab.active{height:42px;background:var(--primary-soft);border-color:#9acdf8}.menu-tab>button{min-height:0;height:100%;padding:0;border:0;background:none;border-radius:0;font-size:14px;font-weight:700;color:var(--muted)}.menu-tab.active>button{color:var(--primary-text)}.menu-tab .close-tab{width:18px;height:18px;font-weight:400;font-size:18px;line-height:18px}.close-tab:hover{background:var(--nav-hover);border-radius:3px}.user-tools{display:flex;gap:16px;align-items:center;flex:none;font-size:13px}.alarm-link{line-height:0}.content{flex:1;min-height:0;overflow:auto;padding:24px;scrollbar-gutter:stable}.page-heading{display:flex;align-items:center;justify-content:space-between;gap:16px;margin-bottom:20px}.page-heading h1{font-size:26px;line-height:38px;margin:0;font-weight:700}.page-heading p{font-size:12px;line-height:18px;color:var(--muted);margin:4px 0 0}.page-heading>small{font-size:12px;color:#94a3b8;white-space:nowrap}@media(max-width:1000px){.side{width:184px;padding:12px}.brand img{width:42px;height:auto}.topbar{padding:0 16px;gap:12px}.content{padding:20px}.user-tools{gap:10px}}@media(max-width:700px){.side{width:64px;padding:12px 8px}.brand{justify-content:center}.brand img{width:40px}.brand span,.nav-group,.side-footer{display:none}.nav-item{font-size:0;padding:0;justify-content:center;gap:0}.user{display:none}.topbar{gap:8px;padding:0 10px}.content{padding:16px}.page-heading h1{font-size:22px}}
</style>
