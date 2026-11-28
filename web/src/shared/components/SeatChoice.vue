<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
const props = withDefaults(defineProps<{ roomId: string; modelValue: string; emptyLabel?: string }>(), { emptyLabel: '全部座位' })
const emit = defineEmits<{ 'update:modelValue': [string] }>()
const seats = ref<{ seatId: number; seatNo: string; active: boolean }[]>([]), error = ref('')
let alive = true, version = 0
watch(() => [props.roomId, identitySession.profile.value?.id], async () => {
  const run = ++version, actor = identitySession.profile.value?.id, room = props.roomId
  seats.value = []; error.value = ''
  if (!/^[1-9]\d*$/.test(room)) return
  try {
    const result = await http.get<typeof seats.value>(`/api/d/space/v2/consumer/rooms/${room}/seats`)
    if (alive && run === version && actor === identitySession.profile.value?.id) seats.value = result
  } catch { if (alive && run === version) error.value = '座位选项暂不可读，请重新选择教室重试。' }
}, { immediate: true })
onBeforeUnmount(() => { alive = false; version++ })
</script>
<template>
  <div><select :value="modelValue" aria-label="选择座位" @change="emit('update:modelValue', ($event.target as HTMLSelectElement).value)">
    <option value="">{{ emptyLabel }}</option>
    <option v-for="seat in seats" :key="seat.seatId" :value="String(seat.seatId)">{{ seat.seatNo }}{{ seat.active ? '' : '（停用）' }}</option>
    <option v-if="modelValue && !seats.some(s => String(s.seatId) === modelValue)" :value="modelValue">历史座位 #{{ modelValue }}</option>
  </select><p v-if="error" role="status">{{ error }}</p></div>
</template>
<style scoped>
select { width: 100%; max-width: 100%; min-width: 0; padding: .6rem; border: 1px solid var(--csp-border); border-radius: 8px; }
</style>
