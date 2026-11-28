<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
const props = withDefaults(defineProps<{ modelValue: string; multiple?: boolean; emptyLabel?: string }>(), { emptyLabel: '全部教室' })
const emit = defineEmits<{ 'update:modelValue': [string] }>()
type Room = { roomId: number; name: string; location: string; active: boolean }
const items = ref<Room[]>([]), error = ref(''), busy = ref(false)
let alive = true, version = 0
async function load() {
  const run = ++version, actor = identitySession.profile.value?.id
  busy.value = true; error.value = ''
  try {
    const result = await http.get<Room[]>('/api/d/space/v2/consumer/rooms')
    if (alive && run === version && actor === identitySession.profile.value?.id) items.value = result
  } catch { if (alive && run === version) error.value = '教室名称暂不可读，请重试。' }
  finally { if (alive && run === version) busy.value = false }
}
function change(event: Event) {
  emit('update:modelValue', Array.from((event.target as HTMLSelectElement).selectedOptions).map(o => o.value).filter(Boolean).join(','))
}
onMounted(() => void load())
onBeforeUnmount(() => { alive = false; version++ })
</script>
<template>
  <div class="room-picker">
    <select :multiple="multiple" :value="multiple ? props.modelValue.split(',') : props.modelValue" :disabled="busy" aria-label="选择服务教室" @change="change">
      <option v-if="!multiple" value="">{{ emptyLabel }}</option>
      <option v-for="room in items" :key="room.roomId" :value="String(room.roomId)">{{ room.name }} · {{ room.location }}{{ room.active ? '' : '（停用）' }}</option>
      <option v-for="id in props.modelValue.split(',').filter(id => id && !items.some(r => String(r.roomId) === id))" :key="'old'+id" :value="id">历史教室 #{{ id }}（名称暂不可读）</option>
    </select>
    <p v-if="error" role="alert">{{ error }} <button type="button" @click="load">重试</button></p>
  </div>
</template>
<style scoped>
.room-picker { min-width: 0; width: 100%; }
select { width: 100%; min-width: 0; max-width: 100%; padding: .6rem; border: 1px solid var(--csp-border); border-radius: 8px; }
select[multiple] { min-height: 150px; }
</style>
