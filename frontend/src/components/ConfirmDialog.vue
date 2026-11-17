<script setup lang="ts">
import { confirmation,finishConfirmation } from '../utils/confirm'
</script>
<template><div v-if="confirmation.open" class="modal-mask confirmation-mask" @click.self="finishConfirmation(false)"><section v-modal class="panel modal confirmation-dialog" role="alertdialog" aria-modal="true" :aria-label="confirmation.title"><h3>{{confirmation.title}}</h3><p>{{confirmation.message}}</p><div class="toolbar footer"><span class="spacer"/><button @click="finishConfirmation(false)">取消</button><button class="primary" @click="finishConfirmation(true)">确认</button></div></section></div></template>
<style scoped>.confirmation-mask{z-index:2000}.confirmation-dialog{width:min(480px,94vw)}p{white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.8;color:var(--muted)}</style>
