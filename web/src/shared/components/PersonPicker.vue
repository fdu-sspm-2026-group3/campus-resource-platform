<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
const props = defineProps<{ modelValue: number | string; permission: 'ROOM_BOOKING_APPROVE' | 'TICKET_REPAIR' }>()
const emit = defineEmits<{ 'update:modelValue': [number] }>()
type Person = { id: number; displayName: string; departmentName?: string | null }
const items = ref<Person[]>([]), query = ref(''), page = ref(0), total = ref(0), error = ref(''), busy = ref(false)
let generation = 0
let alive = true
const selected = ref<Person | null>(null)
const actor = () => identitySession.profile.value?.id
async function load(reset = false) {
  if (reset) page.value = 0
  const run = ++generation, user = actor()
  busy.value = true; error.value = ''
  try {
    const params = new URLSearchParams({ permission: props.permission, q: query.value.trim(), page: String(page.value), size: '20' })
    const result = await http.get<{ items: Person[]; total: number }>('/api/d/identity/v1/people/eligible?' + params)
    if (alive && user === actor() && run === generation) { items.value = result.items; total.value = result.total }
  } catch { if (alive && user === actor() && run === generation) { items.value = []; error.value = '合格人员暂不可读，请重试。' } }
  finally { if (alive && run === generation) busy.value = false }
}
async function readSelected() {
  selected.value = null
  const id = Number(props.modelValue), user = actor(), permission = props.permission
  if (!Number.isSafeInteger(id) || id < 1) return
  try {
    const result = await http.get<{ items: Person[] }>('/api/d/identity/v1/people/eligible?' +
      new URLSearchParams({ permission, personId: String(id) }))
    if (alive && user === actor() && id === Number(props.modelValue) && permission === props.permission)
      selected.value = result.items.find(p => p.id === id) ?? null
  } catch { /* 未能核实当前姓名时明确显示未确认，不猜测旧身份。 */ }
}
watch(actor, () => { generation++; items.value = []; selected.value = null; total.value = 0; busy.value = false }, { flush: 'sync' })
watch(() => [props.modelValue, props.permission], () => void readSelected())
watch(() => props.permission, () => void load(true))
onMounted(() => { void load(); void readSelected() })
onBeforeUnmount(() => { alive = false; generation++ })
</script>
<template>
  <div class="person-picker">
    <div class="person-picker-search"><input v-model="query" placeholder="搜索姓名" maxlength="50" @keydown.enter.prevent="load(true)" />
      <button type="button" :disabled="busy" @click="load(true)">查找</button></div>
    <select :value="modelValue" :disabled="busy" @change="emit('update:modelValue', Number(($event.target as HTMLSelectElement).value))">
      <option :value="0">请选择当前合格人员</option>
      <option v-if="Number(modelValue) && !items.some(p => p.id === Number(modelValue))" :value="Number(modelValue)">{{ selected?.displayName ?? '已选人员（资格或姓名未确认）' }}</option>
      <option v-for="person in items" :key="person.id" :value="person.id">{{ person.displayName }} · {{ person.departmentName || '校级 / 未登记院系' }}</option>
    </select>
    <p v-if="error" role="alert">{{ error }} <button type="button" @click="load()">重试</button></p>
    <div v-if="total > 20" class="person-picker-search"><button type="button" :disabled="page === 0 || busy" @click="page--; load()">上一页</button>
      <span>第 {{ page + 1 }} 页</span><button type="button" :disabled="(page + 1) * 20 >= total || busy" @click="page++; load()">下一页</button></div>
  </div>
</template>
<style scoped>
.person-picker { width: 100%; min-width: 0; }
.person-picker-search { display: flex; flex-wrap: wrap; gap: .4rem; margin: .4rem 0; }
input, select { min-width: 0; max-width: 100%; width: 100%; padding: .55rem; border: 1px solid var(--csp-border); border-radius: 8px; }
.person-picker-search input { flex: 1; }
button { padding: .45rem .65rem; }
</style>
