import { computed, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { seatOperationsApi, describeSeatError } from '@/shared/api/seat-operations'
import type { ViolationPage } from '@/shared/api/seat-operations'
export function useMyViolations() {
  const result = ref<ViolationPage | null>(null), page = ref(0), loading = ref(false), error = ref('')
  const allowed = computed(() => Boolean(identitySession.profile.value?.permissions.includes('SEAT_BOOK')))
  let sequence = 0
  function clear() { sequence++; result.value = null; page.value = 0; loading.value = false; error.value = '' }
  const stop = watch([identitySession.profile, authGeneration], clear, { deep: true, flush: 'sync' })
  async function load() {
    const current = ++sequence, user = identitySession.profile.value?.id
    result.value = null; error.value = ''
    if (!allowed.value || !user) { loading.value = false; return }
    loading.value = true
    try {
      const response = await seatOperationsApi.violations(page.value, String(user))
      if (sequence !== current || user !== identitySession.profile.value?.id || !allowed.value) return
      if (response.items.some(item => item.userId !== user)) throw new Error('查询结果不属于本人，请重新登录后重试。')
      result.value = response; page.value = response.page
    } catch (failure) {
      if (sequence === current) error.value = describeSeatError(failure)
    } finally { if (sequence === current) loading.value = false }
  }
  async function turn(delta: number) { if (page.value + delta < 0) return; page.value += delta; await load() }
  return { result, page, loading, error, allowed, load, turn, dispose() { clear(); stop() } }
}
