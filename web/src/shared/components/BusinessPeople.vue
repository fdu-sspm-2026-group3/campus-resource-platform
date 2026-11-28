<script setup lang="ts">
import { onBeforeUnmount, provide, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { businessPeopleKey } from './business-people'
const props = defineProps<{ kind: 'room-booking' | 'ticket'; recordId: number }>()
const names = ref<Record<number, string>>({})
const available = ref<boolean | null>(null)
provide(businessPeopleKey, { names })
let alive = true, version = 0
watch(() => [props.kind, props.recordId, identitySession.profile.value?.id], async () => {
  const request = ++version, actor = identitySession.profile.value?.id
  names.value = {}; available.value = null
  if (!actor || !Number.isSafeInteger(props.recordId) || props.recordId < 1) return
  const base = props.kind === 'room-booking' ? '/api/m2/v2/room-bookings/' : '/api/m3/v1/tickets/'
  try {
    const result = await http.get<{ items: { id: number; displayName: string }[]; namesAvailable: boolean }>(
      base + props.recordId + '/participants')
    if (!alive || request !== version || actor !== identitySession.profile.value?.id) return
    available.value = result.namesAvailable === true
    if (available.value) names.value = Object.fromEntries(result.items
      .filter(item => Number.isSafeInteger(item.id) && item.id > 0 && typeof item.displayName === 'string')
      .map(item => [item.id, item.displayName]))
  } catch { if (alive && request === version && actor === identitySession.profile.value?.id) available.value = false }
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => { alive = false; version++; names.value = {} })
</script>
<template>
  <slot />
  <p v-if="available === false" class="csp-muted">相关人员姓名暂未核实，业务详情和操作仍以当前权限为准。</p>
  <p v-else-if="available" class="csp-muted">姓名为当前显示名称，历史操作以时间线编号为准。</p>
</template>
