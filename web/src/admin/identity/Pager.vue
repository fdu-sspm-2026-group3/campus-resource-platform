<script setup lang="ts">
defineProps<{ page: number; total: number; size?: number; busy?: boolean }>()
defineEmits<{ change: [page: number] }>()
</script>
<template>
  <nav class="identity-pager" aria-label="分页">
    <span>共 {{ total }} 条 · 第 {{ page + 1 }} 页</span>
    <button type="button" :disabled="busy || page === 0" @click="$emit('change', page - 1)">上一页</button>
    <button type="button" :disabled="busy || (page + 1) * (size || 20) >= total" @click="$emit('change', page + 1)">下一页</button>
  </nav>
</template>
