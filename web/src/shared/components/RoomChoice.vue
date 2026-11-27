<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
defineProps<{ modelValue: string }>()
const emit = defineEmits<{ 'update:modelValue': [string] }>()
const rooms = ref<{ roomId: number; name: string; location: string }[]>([])
const error = ref('')
let alive = true
onMounted(async () => {
  const actor = identitySession.profile.value?.id
  try {
    const result = await http.get<typeof rooms.value>('/api/d/space/v2/consumer/rooms')
    if (alive && actor === identitySession.profile.value?.id) rooms.value = result
  } catch { if (alive) error.value = '教室选项暂不可读，请刷新页面重试。' }
})
onBeforeUnmount(() => { alive = false })
</script>
<template>
  <div>
    <input :value="modelValue" list="csp-operation-rooms" placeholder="选择教室或留空查询全部"
      @input="emit('update:modelValue', ($event.target as HTMLInputElement).value)" />
    <datalist id="csp-operation-rooms"><option v-for="room in rooms" :key="room.roomId" :value="String(room.roomId)">{{ room.name }} · {{ room.location }}</option></datalist>
    <p v-if="error" role="status">{{ error }}</p>
  </div>
</template>
