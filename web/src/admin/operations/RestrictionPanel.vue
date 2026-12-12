<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { ApiError } from '@/shared/api/http'
import { campusTime, seatOperationsApi, type RestrictionView } from '@/shared/api/seat-operations'
import { createIntent } from '@/admin/identity/intent'
import DetailDialog from '@/shared/components/DetailDialog.vue'

const props = defineProps<{ userId: string }>()
const canRelease = computed(() => identitySession.profile.value?.permissions.includes('SEAT_VIOLATION_RELEASE') ?? false)
const status = ref<RestrictionView | null>(null)
const loading = ref(false), pending = ref(false), confirming = ref(false)
const reason = ref(''), error = ref(''), notice = ref('')
const intent = createIntent()
let revision = 0
function clear() {
  revision++; status.value = null; loading.value = false; confirming.value = false
  reason.value = ''; error.value = ''; notice.value = ''
}
watch([authGeneration, () => identitySession.profile.value?.id, canRelease], clear, { flush: 'sync' })
onBeforeUnmount(clear)
async function load() {
  const revisionAtStart = ++revision
  status.value = null; error.value = ''; loading.value = true
  try {
    const result = await seatOperationsApi.restriction(props.userId)
    if (revisionAtStart === revision) {
      if (String(result.userId) !== props.userId) throw new Error('返回的用户与所选用户不一致，请重新查询。')
      status.value = result
    }
  } catch (failure) {
    if (revisionAtStart === revision) error.value = failure instanceof Error ? failure.message : '无法查询预约限制，请重试。'
  } finally { if (revisionAtStart === revision) loading.value = false }
}
watch(() => props.userId, value => { clear(); if (value) void load() }, { immediate: true })
function begin() {
  if (!canRelease.value || !status.value?.restriction || pending.value) return
  confirming.value = true; error.value = ''; notice.value = ''; reason.value = ''
}
async function submit() {
  const target = status.value, restriction = target?.restriction
  if (!target || !restriction || !canRelease.value || !confirming.value || pending.value) return
  const text = reason.value.trim()
  if (!text || [...text].length > 200) { error.value = '请填写 1–200 字的解除原因。'; return }
  const current = revision, actor = identitySession.profile.value?.id, userId = props.userId
  const body = { actor, session: authGeneration.value, userId, trigger: restriction.triggerViolationId, reason: text }
  pending.value = true; error.value = ''
  try {
    const result = await intent.run(body, key => seatOperationsApi.releaseRestriction(userId, body.trigger, text, key))
    if (current !== revision) return
    confirming.value = false; reason.value = ''
    notice.value = `用户 #${result.userId} 的预约限制已解除。历史违约记录已保留。`
    await load()
  } catch (failure) {
    if (current !== revision) return
    if (failure instanceof ApiError && failure.code === 'CONFLICT') {
      confirming.value = false
      await load()
      if (current + 1 === revision) error.value ||= '预约限制已变化。请查看当前状态后重新确认。'
    } else error.value = failure instanceof ApiError && failure.status === 0
      ? '尚未确认解除结果。请保留原原因并重试。'
      : failure instanceof Error ? failure.message : '暂时无法解除预约限制，请重试。'
  } finally { pending.value = false }
}
</script>

<template>
  <section class="csp-card">
    <h3>用户 #{{ userId }} 的预约限制</h3>
    <p v-if="loading" role="status">正在查询预约限制…</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="error && !confirming" role="alert">{{ error }}</p>
    <template v-if="status?.restriction">
      <p>当前限制至 {{ campusTime(status.restriction.suspendedUntil) }}（北京时间）。</p>
      <button v-if="canRelease" type="button" class="csp-btn" :disabled="pending" @click="begin">提前解除预约限制</button>
    </template>
    <p v-else-if="status">当前没有预约限制。</p>
    <button type="button" class="csp-btn" :disabled="loading || pending || confirming" @click="load">刷新限制状态</button>
    <DetailDialog v-if="confirming && status?.restriction" title="确认提前解除预约限制" @close="!pending && (confirming = false)">
      <p>解除用户 #{{ userId }} 原定至 {{ campusTime(status.restriction.suspendedUntil) }} 的限制。历史违约保留，之后的新违约重新累计。</p>
      <form @submit.prevent="submit">
        <label class="release-reason">解除原因 <textarea v-model="reason" rows="3" maxlength="200" :disabled="pending" required /></label>
        <p v-if="error" role="alert">{{ error }}</p>
        <button class="csp-btn csp-btn-primary" :disabled="pending" :aria-busy="pending">{{ pending ? '正在解除…' : '确认解除' }}</button>
        <button type="button" class="csp-btn" :disabled="pending" @click="confirming = false">取消</button>
      </form>
    </DetailDialog>
  </section>
</template>
<style scoped>
.release-reason { display: grid; gap: .4rem; margin-bottom: .75rem; }
.release-reason textarea { width: 100%; font: inherit; }
</style>
