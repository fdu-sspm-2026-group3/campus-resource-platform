<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
const props = defineProps<{ personId: number; permission: 'ROOM_BOOKING_APPROVE' | 'TICKET_REPAIR' }>()
const name = ref('')
let alive = true, version = 0
watch(() => [props.personId, props.permission], async () => {
  const run = ++version, actor = identitySession.profile.value?.id
  name.value = ''
  if (actor === props.personId) { name.value = identitySession.profile.value?.displayName ?? ''; return }
  try {
    const page = await http.get<{ items: { id: number; displayName: string }[] }>('/api/d/identity/v1/people/eligible?' +
      new URLSearchParams({ permission: props.permission, personId: String(props.personId) }))
    if (alive && run === version && actor === identitySession.profile.value?.id)
      name.value = page.items.find(p => p.id === props.personId)?.displayName ?? ''
  } catch { /* 当前调用人无选人权限时保留节点引用，不扩大人员目录。 */ }
}, { immediate: true })
onBeforeUnmount(() => { alive = false; version++ })
</script>
<template><span>{{ name || `人员 #${personId}（姓名未确认）` }}</span></template>
