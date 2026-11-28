<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { http, ApiError } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { createIntent } from '@/admin/identity/intent'
import type { ManagedRoom } from '@/shared/api/space-admin'
import PersonPicker from '@/shared/components/PersonPicker.vue'
const props = defineProps<{ room: ManagedRoom }>()
const config = ref<{ value: number; version: number } | null>(null), missing = ref(false)
const minutes = ref(60), approver = ref(0), busy = ref(false), error = ref(''), notice = ref('')
const canConfig = computed(() => identitySession.profile.value?.permissions.includes('SYSTEM_CONFIG_WRITE'))
const canFlow = computed(() => identitySession.profile.value?.permissions.includes('IDENTITY_MANAGE'))
const configIntent = createIntent(), flowIntent = createIntent()
const key = ['m2', 'room', String(props.room.roomId), 'max-booking-minutes'].join('.')
let alive = true
async function load() {
  const actor = identitySession.profile.value?.id
  error.value = ''
  try {
    const result = await http.get<{ value: number; version: number }>('/api/d/identity/v1/configs/' + key)
    if (alive && actor === identitySession.profile.value?.id) {
      config.value = result; minutes.value = result.value; missing.value = false
    }
  } catch (e) {
    if (!alive || actor !== identitySession.profile.value?.id) return
    missing.value = e instanceof ApiError && e.status === 404
    if (!missing.value) error.value = e instanceof Error ? e.message : '时长配置不可读'
  }
}
async function saveConfig() {
  if (!canConfig.value || busy.value || !Number.isInteger(minutes.value) || minutes.value < 60) return
  busy.value = true; error.value = ''; notice.value = ''
  const body = { value: minutes.value }, actor = identitySession.profile.value?.id
  try {
    const saved = await configIntent.run({ key, missing: missing.value, body }, idem => missing.value
      ? http.post<{ value: number; version: number }>('/api/d/identity/v1/configs/' + key + ':initialize', body, { idempotencyKey: idem })
      : http.put<{ value: number; version: number }>('/api/d/identity/v1/configs/' + key, body, { idempotencyKey: idem }))
    if (!alive || actor !== identitySession.profile.value?.id) return
    config.value = saved; missing.value = false
    configIntent.reset(); notice.value = '时长已保存；审批流程仍需单独配置。'; await load()
  } catch (e) { if (alive && actor === identitySession.profile.value?.id) error.value = e instanceof Error ? e.message : '保存失败' }
  finally { if (alive && actor === identitySession.profile.value?.id) busy.value = false }
}
async function saveFlow() {
  if (!canFlow.value || busy.value || approver.value < 1) return
  const body = { approverId: approver.value }, actor = identitySession.profile.value?.id
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await flowIntent.run(body, idem => http.put('/api/m2/v2/approval-flows/' + props.room.roomId, body, { idempotencyKey: idem }))
    if (!alive || actor !== identitySession.profile.value?.id) return
    flowIntent.reset(); notice.value = '单级流程已保存。全局多级规则优先匹配，最终以申请预检为准。'
  } catch (e) { if (alive && actor === identitySession.profile.value?.id) error.value = e instanceof Error ? e.message : '流程保存失败' }
  finally { if (alive && actor === identitySession.profile.value?.id) busy.value = false }
}
onMounted(() => void load())
onBeforeUnmount(() => { alive = false })
</script>
<template>
  <section class="csp-card">
    <h3>{{ room.name }} · 申请配置</h3>
    <p>空间登记、时长与审批是独立配置。未成功读取的项目不会被标为可申请。</p>
    <p v-if="config">✓ 时长已配置 · {{ config.value }} 分钟 · 版本 {{ config.version }}</p>
    <p v-else>{{ missing ? '○ 尚未初始化时长' : '时长状态未确认' }}</p>
    <label>最长申请时间（分钟）<input v-model.number="minutes" type="number" min="60" :disabled="busy || !canConfig" /></label>
    <button class="csp-btn" :disabled="busy || !canConfig || (!config && !missing)" @click="saveConfig">{{ missing ? '初始化时长' : '保存时长' }}</button>
    <p v-if="!canConfig">时长修改需要系统配置权限。</p>
    <template v-if="canFlow"><h4>单级后备审批流程</h4>
      <PersonPicker v-model="approver" permission="ROOM_BOOKING_APPROVE" />
      <button class="csp-btn" :disabled="busy || approver < 1" @click="saveFlow">保存单级流程</button>
      <RouterLink to="/admin/room">配置多级规则 →</RouterLink>
    </template>
    <RouterLink to="/student/room-booking">从申请页面检查真实时段与匹配流程 →</RouterLink>
    <p v-if="error" role="alert">{{ error }}</p><p v-if="notice" role="status">{{ notice }}</p>
  </section>
</template>
