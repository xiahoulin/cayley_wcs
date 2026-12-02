<script setup lang="ts">
import { computed } from 'vue'

const settings = defineModel<Record<string, string>>({ required: true })
const signed = computed(() => {
  if (settings.value.opcuaSecurity) return settings.value.opcuaSecurity === 'Basic256Sha256'
  try {
    const endpoint = new URL(settings.value.endpoint)
    return !(['127.0.0.1', 'localhost'].includes(endpoint.hostname) && endpoint.pathname === '/cayleywcs/stacker')
  } catch {
    return false
  }
})
</script>

<template>
  <section class="h5u-connection" aria-label="OPC UA 连接设置">
    <h4>OPC UA 连接设置</h4>
    <div class="field">
      <label for="h5u-endpoint">OPC UA 服务地址</label>
      <input id="h5u-endpoint" v-model="settings.endpoint" placeholder="opc.tcp://主机:端口" autocomplete="off" />
      <small>填写 PLC 发布的 OPC UA 端点。NodeId 在所属协议的点位中维护。</small>
    </div>
    <div class="grid2">
      <div class="field">
        <label for="h5u-timeout">请求超时（毫秒）</label>
        <input id="h5u-timeout" v-model="settings.requestTimeoutMs" type="number" min="100" max="60000" step="1" placeholder="默认 5000" />
      </div>
      <div class="field">
        <label for="h5u-security">OPC UA 安全策略</label>
        <select id="h5u-security" v-model="settings.opcuaSecurity">
          <option value="">自动（实机加密，内置仿真免证书）</option>
          <option value="Basic256Sha256">Basic256Sha256（签名并加密）</option>
          <option value="None">None（调试）</option>
        </select>
      </div>
      <div class="field">
        <label for="h5u-task-number">任务号编码</label>
        <select id="h5u-task-number" v-model="settings.taskNumberEncoding">
          <option value="">自动（实机 1–32767，仿真 1–65534）</option>
          <option value="signed_int16">有符号 Int16（1–32767）</option>
          <option value="uint16_bits">16 位字（1–65534）</option>
        </select>
      </div>
    </div>
    <div v-if="signed" class="grid2">
      <div class="field">
        <label for="h5u-keystore">客户端密钥库路径（PKCS#12）</label>
        <input id="h5u-keystore" v-model="settings.opcuaKeyStore" autocomplete="off" />
      </div>
      <div class="field">
        <label for="h5u-password-env">密钥库口令环境变量名</label>
        <input id="h5u-password-env" v-model="settings.opcuaKeyStorePasswordEnv" autocomplete="off" />
      </div>
      <div class="field">
        <label for="h5u-alias">客户端密钥别名</label>
        <input id="h5u-alias" v-model="settings.opcuaKeyAlias" placeholder="默认 wcs" autocomplete="off" />
      </div>
      <div class="field">
        <label for="h5u-client-uri">客户端应用 URI</label>
        <input id="h5u-client-uri" v-model="settings.opcuaApplicationUri" autocomplete="off" />
      </div>
      <div class="field">
        <label for="h5u-trust-dir">信任目录</label>
        <input id="h5u-trust-dir" v-model="settings.opcuaTrustDirectory" autocomplete="off" />
      </div>
      <small class="certificate-help">填写 WCS 后端容器中的路径。口令由容器环境变量提供。</small>
    </div>
  </section>
</template>

<style scoped>
.h5u-connection h4 { margin: 12px 0 10px; }
.h5u-connection small { color: var(--muted); }
.certificate-help { grid-column: 1 / -1; }
</style>
