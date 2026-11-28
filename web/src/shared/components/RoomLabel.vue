<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { http } from '@/shared/api/http'
const props = defineProps<{ roomId: number }>()
const name = ref(''), location = ref('')
let alive = true, version = 0
watch(() => props.roomId, async id => {
  const run = ++version, actor = identitySession.profile.value?.id
  name.value = ''; location.value = ''
  try {
    const room = await http.get<{ roomId: number; name: string; location: string }>('/api/d/space/v2/consumer/rooms/' + id)
    if (alive && run === version && actor === identitySession.profile.value?.id && room.roomId === id) {
      name.value = room.name; location.value = room.location
    }
  } catch { /* 资源注销或名称服务故障时保留历史引用，不猜位置。 */ }
}, { immediate: true })
onBeforeUnmount(() => { alive = false; version++ })
</script>
<template><span>{{ name || `历史教室 #${roomId}` }}<span v-if="location"> · {{ location }}</span></span></template>
