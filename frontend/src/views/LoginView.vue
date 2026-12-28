<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { login, loginOptions, startSso, completeSso } from '../api/wcs'
import { auth } from '../store/auth'
import { takeCallback } from '../sso-callback'
import { createLoginFlow } from '../store/login'
import DesignIcon from '../components/DesignIcon.vue'

const router = useRouter()
const userName = ref('')
const password = ref('')
const flow = createLoginFlow({ login, loginOptions, startSso, completeSso }, () => {
  password.value = ''
  void router.replace('/dashboard')
})
const { state } = flow
const logoutWarning = computed(() => auth.ssoLogoutWarning)
const loading = computed(() => state.phase !== 'idle')

onMounted(() => { void flow.initialize(takeCallback()) })
</script>

<template>
  <div class="login-wrap">
    <aside class="login-brand"><img src="../assets/design/task-logo-0.png" width="96" height="57" alt="礁盘" /><strong>礁盘WCS</strong><div class="brand-space"/><h1>连接设备。<br />编排每一步。</h1><p>仓库控制系统<br />从上位业务到现场设备，让生产物流有序运行。</p><div class="brand-icons"><span><DesignIcon name="login/imgFrame" /></span><span><DesignIcon name="login/imgFrame1" /></span><span><DesignIcon name="login/imgFrame2" /></span></div><div class="brand-space"/><small>工业连接 / 任务编排 / 实时监控</small></aside>
    <form class="login-card" @submit.prevent="flow.password(userName, password)" :aria-busy="loading">
      <h2>登录控制台</h2>
      <p v-if="logoutWarning" data-testid="sso-logout-warning" role="alert" class="err-msg">
        已退出 WCS。未收到 Keycloak 的退出确认，其他系统可能仍然在线。请逐一检查并退出，尤其是在共享设备上。
      </p>
      <p v-if="state.phase === 'callback'" class="sub" role="status">正在验证统一登录…</p>
      <p v-else-if="state.phase === 'options'" class="sub" role="status">正在获取登录方式…</p>
      <p v-else-if="state.options" class="sub">
        {{ state.options.mode === 'LOCAL' ? '使用账号登录礁盘WCS' : state.options.local ? '使用本地账号或统一身份登录' : '使用统一身份登录礁盘WCS' }}
      </p>
      <p v-if="state.pending" class="approval" role="status">已提交账号申请。请等待 WCS 管理员授权，获批后重新使用统一登录。</p>
      <p v-if="state.error" class="err-msg" role="alert">{{ state.error }}</p>
      <template v-if="state.optionsFailed">
        <p class="err-msg" role="alert">暂时无法获取登录方式，请检查网络后重试（WCS_LOGIN_OPTIONS）</p>
        <button type="button" class="login-btn" :disabled="loading" @click="flow.loadOptions()">重新获取登录方式</button>
      </template>
      <template v-if="state.options?.local">
        <div class="field">
          <label for="wcs-user">用户名</label>
          <input id="wcs-user" aria-label="用户名" v-model="userName" autocomplete="username" :disabled="loading" />
        </div>
        <div class="field">
          <label for="wcs-password">密码</label>
          <input id="wcs-password" aria-label="密码" v-model="password" type="password" autocomplete="current-password" :disabled="loading" />
        </div>
        <button class="accent login-btn" :disabled="loading" type="submit">
          {{ state.phase === 'password' ? '登录中…' : '登 录' }}
        </button>
      </template>
      <button v-if="state.options?.sso" type="button" class="login-btn"
              :class="state.options.local ? 'additional' : 'accent'" :disabled="loading" @click="flow.start()">
        {{ state.phase === 'redirect' ? '正在跳转…' : '统一登录' }}
      </button>
    </form>
  </div>
</template>

<style scoped>
.login-wrap { min-height:100dvh;display:grid;grid-template-columns:52.78% 47.22%;background:white; }
.login-brand{display:flex;flex-direction:column;gap:24px;padding:72px;background:var(--nav);min-height:100dvh}.login-brand>strong{font-size:18px;line-height:28px}.brand-space{flex:1;min-height:20px}.login-brand h1{font-size:26px;line-height:38px;color:var(--muted);margin:0}.login-brand p{font-size:14px;line-height:22px;color:var(--muted);margin:0}.brand-icons{display:flex;gap:16px}.brand-icons>span{background:var(--nav-hover);padding:24px;border-radius:8px;width:92px;height:92px}.login-brand>small{color:var(--muted);font-size:12px}.login-card{align-self:center;padding:64px clamp(32px,6.95vw,100px);min-width:0}.login-card h2{font-size:26px;line-height:38px;margin:0}.sub{color:var(--muted);margin:16px 0 24px}.login-card .field{margin-bottom:24px}.login-btn{width:100%;margin-top:0}
.err-msg { color: var(--err); font-size: 13px; margin: 16px 0; }
.approval { margin: 16px 0; padding: 12px 14px; border-radius: 4px; color: var(--primary-text); background: var(--primary-soft); }
.login-btn.additional { margin-top: 12px; }
@media(max-width:1000px){.login-brand{padding:48px}.login-card{padding:40px}.brand-icons{gap:8px}.brand-icons>span{padding:18px;width:80px;height:80px}}@media(max-width:700px){.login-wrap{grid-template-columns:1fr}.login-brand{min-height:0;padding:24px;gap:8px}.login-brand h1,.login-brand p,.brand-icons,.brand-space,.login-brand>small{display:none}.login-brand>img{width:56px;height:auto}.login-card{padding:32px 24px}}
</style>
