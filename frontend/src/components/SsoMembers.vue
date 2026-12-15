<script setup lang="ts">
import { onBeforeUnmount, watch } from 'vue'
import { post } from '../api/client'
import { auth, sameSession } from '../store/auth'
import { createMembers, memberStatus, trustedSite, userId } from '../store/ssoMembers'

const members = createMembers(post, () => {
  auth.syncStorage()
  return auth.managementAdmin && trustedSite(document.head, location.href, import.meta.env.VITE_BASE_API || '/api')
})
const { state } = members
watch(() => auth.token, (next, previous) => {
  if (!sameSession(next, previous) || !auth.managementAdmin) members.close()
}, { flush: 'sync' })
onBeforeUnmount(members.close)
</script>

<template>
  <button type="button" data-testid="sso-management" aria-haspopup="dialog" @click="members.open">SSO 成员</button>
  <Teleport to="body">
    <div v-if="state.open" class="modal-mask" @click.self="!state.decision && members.close()">
      <section v-modal class="panel modal roster" :inert="!!state.decision" aria-label="SSO 成员管理">
        <div class="toolbar">
          <h3>SSO 成员管理</h3>
          <button :disabled="state.busy" @click="members.open">刷新</button>
          <button @click="members.close">关闭</button>
        </div>
        <p class="info-banner">租户 {{ auth.localProjectScope.split(':')[0] }} · 请核对签发者和外部身份 ID。用户名仅供参考。绑定后，成员使用所选 WCS 账号的全部权限。</p>
        <p v-if="state.error" role="alert" class="tag err">{{ state.error }}</p>
        <p v-if="state.notice" role="status" class="tag ok">{{ state.notice }}</p>
        <p v-if="state.busy" role="status" class="empty">正在更新成员列表…</p>
        <p v-else-if="!state.rows.length && !state.error" class="empty">暂无成员，首次统一登录后将在此显示申请。</p>
        <div v-else-if="state.rows.length" class="scroll">
          <table aria-label="SSO 成员列表">
            <thead><tr><th>外部账号</th><th>身份核对</th><th>状态</th><th>WCS 用户 ID</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="row in state.rows" :key="row.id" data-testid="sso-member" :data-status="row.status">
                <td><strong><bdi>{{ row.username }}</bdi></strong><small>成员 {{ row.id }} · 版本 {{ row.version }}</small></td>
                <td><bdi>{{ row.subject }}</bdi><small>签发者 <bdi>{{ row.issuer }}</bdi></small></td>
                <td><span class="tag" :class="{ok:row.status==='BOUND',warn:row.status==='PENDING',muted:row.status==='DISABLED'}">{{ memberStatus[row.status] }}</span></td>
                <td>
                  <strong v-if="row.status==='BOUND'">{{ row.user_id }}</strong>
                  <template v-else>
                    <input v-model="state.ids[row.id]" data-testid="sso-user-id" type="text" inputmode="numeric"
                           autocomplete="off" placeholder="输入用户 ID" :aria-label="'成员 '+row.id+' 的 WCS 用户 ID'" />
                    <small v-if="state.ids[row.id] && !userId(state.ids[row.id])" class="invalid">请输入有效的正整数</small>
                  </template>
                </td>
                <td>
                  <button v-if="row.status!=='BOUND'" data-testid="sso-bind" :disabled="!userId(state.ids[row.id])"
                          @click="members.review(row, 'bind')">{{ row.status==='DISABLED' ? '重新授权' : '绑定' }}</button>
                  <button v-if="row.status!=='DISABLED'" data-testid="sso-disable" class="danger"
                          @click="members.review(row, 'disable')">{{ row.status==='BOUND' ? '停用' : '拒绝申请' }}</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
      <div v-if="state.decision" class="modal-mask" @click.self="state.decision = null">
        <section v-modal role="alertdialog" class="panel modal decision" :aria-label="'确认'+state.decision.label">
          <h3>确认{{ state.decision.label }}</h3>
          <dl>
            <dt>WCS 租户</dt><dd>{{ auth.localProjectScope.split(':')[0] }}</dd>
            <dt>外部账号</dt><dd><bdi>{{ state.decision.row.username }}</bdi></dd>
            <dt>签发者</dt><dd><bdi>{{ state.decision.row.issuer }}</bdi></dd>
            <dt>外部身份 ID</dt><dd><bdi>{{ state.decision.row.subject }}</bdi></dd>
            <template v-if="state.decision.target"><dt>WCS 用户 ID</dt><dd><strong>{{ state.decision.target }}</strong></dd></template>
          </dl>
          <p v-if="state.decision.action==='bind'" class="contract-hint">该身份下次登录时将获得此账号的全部权限。请确认双方属于同一人。</p>
          <p v-else-if="state.decision.row.status==='BOUND'" class="contract-hint">此身份的现有统一登录会话和监控授权将失效。</p>
          <p v-else class="contract-hint">拒绝申请后，此身份需要管理员重新授权才能登录。</p>
          <div class="toolbar footer">
            <span class="spacer"></span>
            <button @click="state.decision = null">取消</button>
            <button data-testid="sso-confirm" :class="state.decision.action==='bind'?'primary':'danger'"
                    @click="members.confirm">确认{{ state.decision.label }}</button>
          </div>
        </section>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.roster{width:min(1060px,94vw)}
.scroll{overflow:auto;max-height:55dvh}
table{table-layout:fixed;min-width:770px}
th{position:sticky;top:0;z-index:1}
th:nth-child(1){width:18%}
th:nth-child(3){width:100px}
th:nth-child(4){width:172px}
th:nth-child(5){width:146px}
.empty{text-align:center;color:var(--muted);padding:32px 0}
.invalid{color:var(--err)}
.decision{width:min(520px,92vw)}
dl{display:grid;grid-template-columns:auto 1fr;gap:10px 20px}
dt{color:var(--muted)}
dd{margin:0;overflow-wrap:anywhere}
</style>
