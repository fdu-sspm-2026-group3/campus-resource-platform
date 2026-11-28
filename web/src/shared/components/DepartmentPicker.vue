<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
defineProps<{ modelValue: number | null }>()
const emit = defineEmits<{ 'update:modelValue': [number | null] }>()
const allowed = computed(() => identitySession.profile.value?.permissions.includes('IDENTITY_MANAGE'))
const items = ref<{ id: number; code: string; name: string }[]>([]), page = ref(0), total = ref(0), error = ref('')
let alive = true, version = 0
async function load() {
  const actor = identitySession.profile.value?.id, run = ++version
  if (!allowed.value) return
  error.value = ''
  try {
    const result = await http.get<{ items: typeof items.value; total: number }>('/api/d/identity/v1/admin/departments?' +
      new URLSearchParams({ page: String(page.value), size: '100' }))
    if (alive && run === version && actor === identitySession.profile.value?.id) {
      items.value = result.items; total.value = result.total
    }
  } catch { if (alive && run === version) error.value = '院系选项不可读，请重试或联系身份管理员。' }
}
onMounted(() => void load())
onBeforeUnmount(() => { alive = false; version++ })
</script>
<template>
  <div>
    <select :value="modelValue ?? ''" aria-label="所属院系" :disabled="!allowed"
      @change="emit('update:modelValue', ($event.target as HTMLSelectElement).value ? Number(($event.target as HTMLSelectElement).value) : null)">
      <option value="">校级空间（不指定院系）</option>
      <option v-if="modelValue && !items.some(item => item.id === modelValue)" :value="modelValue">原院系 #{{ modelValue }}（名称未确认）</option>
      <option v-for="item in items" :key="item.id" :value="item.id">{{ item.name }} · {{ item.code }}</option>
    </select>
    <p v-if="!allowed">维护院系归属需要身份管理员协助；当前归属仍会保留。</p>
    <p v-if="error" role="alert">{{ error }} <button type="button" @click="load">重试</button></p>
    <div v-if="total > 100"><button type="button" :disabled="page === 0" @click="page--; load()">上一页</button>
      <button type="button" :disabled="(page + 1) * 100 >= total" @click="page++; load()">下一页</button></div>
  </div>
</template>
<style scoped>
select { max-width: 100%; min-width: 0; padding: .6rem; border: 1px solid var(--csp-border); border-radius: 8px; }
</style>
