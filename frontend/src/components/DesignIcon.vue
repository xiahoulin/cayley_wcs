<script setup lang="ts">
import files from '../assets/design/manifest.json'
const props = defineProps<{ name: string }>()
const assets = import.meta.glob('../assets/design/*.{svg,png}', { eager: true, query: '?url', import: 'default' }) as Record<string, string>
const source = () => assets['../assets/design/' + (files as Record<string, string>)[props.name]]
</script>

<template><span class="design-icon" aria-hidden="true"><img :src="source()" alt="" draggable="false" /></span></template>

<style scoped>
.design-icon { display:inline-flex; align-items:center; justify-content:center; flex:none; line-height:0; }
img { display:block; flex:none; max-width:none; }
</style>
