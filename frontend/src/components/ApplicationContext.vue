<script setup lang="ts">
defineProps<{ name?: string; heading?: boolean; label?: string }>()
</script>

<template>
  <span class="application-context" :class="{ 'is-heading': heading }" :title="name" :aria-label="`${label || '当前应用'}：${name || '正在加载应用…'}`">{{ name || '正在加载应用…' }}</span>
</template>

<style scoped>
.application-context{color:var(--muted);font-size:14px;font-weight:400;line-height:1.6;overflow-wrap:anywhere}
.application-context:not(.is-heading){display:flex;align-items:center;min-height:40px}
.application-context.is-heading{margin-left:12px}
</style>
