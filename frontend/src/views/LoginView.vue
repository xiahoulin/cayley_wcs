<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { login } from '../api/wcs'
import { auth } from '../store/auth'
import DesignIcon from '../components/DesignIcon.vue'

const router = useRouter()
const userName = ref('admin')
const password = ref('1')
const error = ref('')
const loading = ref(false)

async function submit() {
  error.value = ''
  loading.value = true
  try {
    const res = await login(userName.value, password.value)
    auth.setSession(res.access_token, res.user_name)
    router.push('/dashboard')
  } catch (e: any) {
    error.value = e?.message || '登录失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-wrap">
    <aside class="login-brand"><img src="../assets/design/task-logo-0.png" width="96" height="57" alt="礁盘" /><strong>礁盘WCS</strong><div class="brand-space"/><h1>连接设备。<br />编排每一步。</h1><p>仓库控制系统<br />从上位业务到现场设备，让生产物流有序运行。</p><div class="brand-icons"><span><DesignIcon name="login/imgFrame" /></span><span><DesignIcon name="login/imgFrame1" /></span><span><DesignIcon name="login/imgFrame2" /></span></div><div class="brand-space"/><small>工业连接 / 任务编排 / 实时监控</small></aside>
    <form class="login-card" @submit.prevent="submit">
      <h2>登录控制台</h2>
      <p class="sub">使用账号登录礁盘WCS</p>
      <div class="field">
        <label>用户名</label>
        <input aria-label="用户名" v-model="userName" autocomplete="username" />
      </div>
      <div class="field">
        <label>密码</label>
        <input aria-label="密码" v-model="password" type="password" autocomplete="current-password" />
      </div>
      <p v-if="error" class="err-msg">{{ error }}</p>
      <button class="accent login-btn" :disabled="loading" type="submit">
        {{ loading ? '登录中…' : '登 录' }}
      </button>
    </form>
  </div>
</template>

<style scoped>
.login-wrap { min-height:100dvh;display:grid;grid-template-columns:52.78% 47.22%;background:white; }
.login-brand{display:flex;flex-direction:column;gap:24px;padding:72px;background:var(--nav);min-height:100dvh}.login-brand>strong{font-size:18px;line-height:28px}.brand-space{flex:1;min-height:20px}.login-brand h1{font-size:26px;line-height:38px;color:var(--muted);margin:0}.login-brand p{font-size:14px;line-height:22px;color:var(--muted);margin:0}.brand-icons{display:flex;gap:16px}.brand-icons>span{background:var(--nav-hover);padding:24px;border-radius:8px;width:92px;height:92px}.login-brand>small{color:var(--muted);font-size:12px}.login-card{align-self:center;padding:64px clamp(32px,6.95vw,100px);min-width:0}.login-card h2{font-size:26px;line-height:38px;margin:0}.sub{color:var(--muted);margin:16px 0 24px}.login-card .field{margin-bottom:24px}.login-btn{width:100%;margin-top:0}
.err-msg { color: var(--err); font-size: 13px; }
@media(max-width:1000px){.login-brand{padding:48px}.login-card{padding:40px}.brand-icons{gap:8px}.brand-icons>span{padding:18px;width:80px;height:80px}}@media(max-width:700px){.login-wrap{grid-template-columns:1fr}.login-brand{min-height:0;padding:24px;gap:8px}.login-brand h1,.login-brand p,.brand-icons,.brand-space,.login-brand>small{display:none}.login-brand>img{width:56px;height:auto}.login-card{padding:32px 24px}}
</style>
