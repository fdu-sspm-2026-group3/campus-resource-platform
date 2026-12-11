import { computed, reactive, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { seatOperationsApi as api, seatPermissions, describeSeatError } from '@/shared/api/seat-operations'
import type { Statistics, StateHistory, ViolationPage } from '@/shared/api/seat-operations'
export function useSeatOperations() {
  const statistics = ref<Statistics | null>(null), history = ref<StateHistory | null>(null)
  const violations = ref<ViolationPage | null>(null), violationPage = ref(0)
  const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date())
  const end = new Date(Date.parse(today) + 86400000).toISOString().slice(0,10)
  const statisticsFilter = reactive({ from: new Date(Date.parse(end) - 7 * 86400000).toISOString().slice(0,10), to: end, roomId: '' })
  const historyFilter = reactive({ seatId: '', from: '', to: '' })
  const violationFilter = reactive({ userId: '' })
  const error = ref(''), loading = ref(false)
  const allowed = (permission: string) => Boolean(identitySession.profile.value?.permissions.includes(permission))
  const canStatistics = computed(() => allowed(seatPermissions.statistics))
  const canViolations = computed(() => allowed(seatPermissions.violations))
  const canHistory = computed(() => allowed(seatPermissions.history))
  let sequence = 0
  function invalidate() {
    sequence++; statistics.value = null; violations.value = null; history.value = null
    error.value = ''; loading.value = false
  }
  const stop = watch([identitySession.profile, authGeneration], invalidate, { flush: 'sync', deep: true })
  async function query<T>(permission: string, action: () => Promise<T>, accept: (value: T) => void) {
    const current = ++sequence
    error.value = ''
    if (!allowed(permission)) { loading.value = false; return }
    loading.value = true
    try {
      const result = await action()
      if (sequence === current && allowed(permission)) accept(result)
    } catch (failure) {
      if (sequence === current) error.value = describeSeatError(failure)
    } finally { if (sequence === current) loading.value = false }
  }
  const loadStatistics = () => {
    statistics.value = null
    return query(seatPermissions.statistics, () => api.statistics(statisticsFilter.from, statisticsFilter.to, statisticsFilter.roomId),
      value => { statistics.value = value })
  }
  const loadHistory = () => {
    history.value = null
    return query(seatPermissions.history, () => api.history(historyFilter.seatId, historyFilter.from, historyFilter.to),
      value => { history.value = value })
  }
  const loadViolations = (reset = false) => {
    if (reset) violationPage.value = 0
    violations.value = null
    return query(seatPermissions.violations, () => api.violations(violationPage.value, violationFilter.userId),
      value => { violations.value = value; violationPage.value = value.page })
  }
  return { statistics, history, violations, violationPage, statisticsFilter, historyFilter, violationFilter,
    error, loading, canStatistics, canViolations, canHistory, loadStatistics, loadHistory, loadViolations, clearHistory: invalidate,
    dispose() { invalidate(); stop() } }
}
