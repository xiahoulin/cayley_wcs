<script setup lang="ts">
import { computed } from 'vue'
const props=withDefaults(defineProps<{total:number;page:number;pageSize?:number}>(),{pageSize:20})
const emit=defineEmits<{ 'update:page':[value:number] }>()
const pages=computed(()=>Math.max(1,Math.ceil(props.total/props.pageSize)))
</script>
<template><div class="table-footer"><span>共 {{total}} 条记录</span><span class="spacer"/><button :disabled="page<=1" @click="emit('update:page',page-1)">上一页</button><span class="page-count">{{page}} / {{pages}}</span><button :disabled="page>=pages" @click="emit('update:page',page+1)">下一页</button></div></template>
