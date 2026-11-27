import { computed, reactive, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { resourceReservations } from '@/shared/api/resource-reservations'
import type { ResourceReservationFilter, ResourceReservationPage } from '@/shared/api/resource-reservations'
import { describeSeatError } from '@/shared/api/seat-operations'

export function useResourceReservations() {
  const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())
  const tomorrow = new Date(Date.parse(today) + 86400000).toISOString().slice(0, 10)
  const filter = reactive<ResourceReservationFilter>({ from: today, to: tomorrow, roomId: '', seatId: '', status: '' })
  const result = ref<ResourceReservationPage | null>(null)
  const loading = ref(false), error = ref('')
  const allowed = computed(() => Boolean(identitySession.profile.value?.permissions.includes('STATISTICS_READ')))
  let sequence = 0
  let submitted: ResourceReservationFilter | null = null
  const invalidate = () => {
    sequence++; result.value = null; error.value = ''; loading.value = false; submitted = null
  }
  const stop = watch([identitySession.profile, authGeneration], invalidate, { flush: 'sync', deep: true })
  async function query(criteria: ResourceReservationFilter, page: number) {
    const current = ++sequence
    result.value = null; error.value = ''
    if (!allowed.value) { loading.value = false; return }
    loading.value = true
    try {
      const value = await resourceReservations(criteria, page)
      if (sequence === current && allowed.value) result.value = value
    } catch (failure) {
      if (sequence === current) error.value = describeSeatError(failure)
    } finally { if (sequence === current) loading.value = false }
  }
  const search = () => {
    submitted = { ...filter }
    return query(submitted, 0)
  }
  const next = async (page: number): Promise<void> => {
    if (submitted && !loading.value) await query(submitted, page)
  }
  return { filter, result, loading, error, allowed, search, next,
    dispose() { invalidate(); stop() } }
}
