import { computed, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { createIntent } from '@/admin/identity/intent'
import { describe, PAGE_SIZE, pending, currentChain, root, type Booking, type BookingPage, type SyncPending, type TimelineRecord } from '@/student/room-booking/types'

export interface Compensation { id: number; kind: 'RESOURCE' | 'EVENT'; bookingId: number; status: string; action?: string; attempts?: number; lastError?: string }

export function useRoomApproval() {
  const items = ref<Booking[]>([]), total = ref(0), page = ref(1), filter = ref('')
  const pendingForMe = ref(true)
  const detail = ref<Booking | null>(null), records = ref<TimelineRecord[]>([])
  const reason = ref(''), opinion = ref(''), error = ref(''), notice = ref('')
  const busy = ref(false), loading = ref(false)
  const allowed = computed(() => identitySession.profile.value?.permissions.includes('ROOM_BOOKING_APPROVE') ?? false)
  const manager = computed(() => identitySession.profile.value?.permissions.includes('IDENTITY_MANAGE') ?? false)
  const targetApprover = ref(0), transferReason = ref('')
  const ruleDraft = ref('{"rules":[]}'), ruleVersion = ref<number | null>(null)
  const savedRules = ref<string>()
  const compensations = ref<Compensation[]>([]), managementBusy = ref(false)
  const intent = createIntent(), transferIntent = createIntent(), rulesIntent = createIntent(), retryIntent = createIntent()
  let alive = true, listVersion = 0, detailVersion = 0
  const actor = () => identitySession.profile.value?.id
  const current = (id: number | undefined) => alive && id !== undefined && id === actor()
  function canOperate(booking: Booking): boolean {
    return allowed.value && pending(booking) && currentChain(booking).some(node =>
      node.level === booking.currentLevel && node.status === 'PENDING' && (node.assignedApproverId ?? node.approverId) === actor())
  }
  async function load() {
    const id = actor(), version = ++listVersion
    if (!allowed.value) { items.value = []; total.value = 0; loading.value = false; return }
    loading.value = true; error.value = ''
    try {
      const query = new URLSearchParams({ page: String(page.value), pageSize: String(PAGE_SIZE) })
      query.set('pendingForMe', String(pendingForMe.value))
      if (filter.value) query.set('status', filter.value)
      const result = await http.get<BookingPage>(root + '/room-bookings?' + query)
      if (current(id) && version === listVersion) { items.value = result.items; total.value = result.total }
    } catch (failure) {
      if (current(id) && version === listVersion) { items.value = []; total.value = 0; error.value = describe(failure) }
    } finally { if (current(id) && version === listVersion) loading.value = false }
  }
  async function open(bookingId: number) {
    const id = actor(), version = ++detailVersion
    detail.value = null; records.value = []; error.value = ''
    try {
      const [booking, timeline] = await Promise.all([
        http.get<Booking>(`${root}/room-bookings/${bookingId}`),
        http.get<{ records: TimelineRecord[] }>(`${root}/room-bookings/${bookingId}/timeline`),
      ])
      if (current(id) && version === detailVersion) { detail.value = booking; records.value = timeline.records }
    } catch (failure) { if (current(id) && version === detailVersion) error.value = describe(failure) }
  }
  async function operate(booking: Booking, action: 'approve' | 'reject') {
    if (busy.value) return
    if (!canOperate(booking)) { error.value = '只有当前指定审批人可以处理待审批申请。'; return }
    const body = action === 'reject' ? { reason: reason.value.trim() } : { opinion: opinion.value.trim() }
    if (action === 'reject' && Array.from(reason.value.trim()).length < 5) {
      error.value = '驳回理由至少五个字符。'; return
    }
    const id = actor()
    busy.value = true; error.value = ''; notice.value = ''
    try {
      const result = await intent.run({ bookingId: booking.bookingId, action, body }, key =>
        http.post<Booking | SyncPending>(`${root}/room-bookings/${booking.bookingId}:${action}`, body, { idempotencyKey: key }))
      if (!current(id)) return
      intent.reset()
      notice.value = 'code' in result && result.code === 'DOWNSTREAM_SYNC_PENDING'
        ? '操作已保存，资源待同步；请刷新详情查看实际结果。'
        : action === 'approve' ? '当前节点审批通过。' : '当前节点已驳回。'
      reason.value = ''; opinion.value = ''
      await load(); await open(booking.bookingId)
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) busy.value = false }
  }
  async function transfer(booking: Booking, takeover: boolean) {
    if (busy.value) return
    if (takeover ? !manager.value || !pending(booking) : !canOperate(booking)) {
      error.value = '没有当前节点转交或接管权限。'; return
    }
    const body = { approverId: targetApprover.value, reason: transferReason.value.trim() }
    if (!Number.isSafeInteger(body.approverId) || body.approverId < 1 || Array.from(body.reason).length < 5) {
      error.value = '请选择当前合格审批人，并填写至少五字的理由。'; return
    }
    const id = actor(), action = takeover ? 'takeover' : 'transfer'
    busy.value = true; error.value = ''; notice.value = ''
    try {
      await transferIntent.run({ bookingId: booking.bookingId, action, body }, key =>
        http.post<Booking>(`${root}/room-bookings/${booking.bookingId}:${action}`, body, { idempotencyKey: key }))
      if (!current(id)) return
      transferIntent.reset(); notice.value = '当前节点已转交，原审批快照与截止时间保持。'
      targetApprover.value = 0; transferReason.value = ''
      await load(); await open(booking.bookingId)
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) busy.value = false }
  }
  async function loadManagement() {
    if (!manager.value) { compensations.value = []; return }
    const id = actor()
    managementBusy.value = true; error.value = ''
    try {
      const [rules, queue] = await Promise.all([
        http.get<{ version?: number; rules: unknown[] }>(root + '/approval-rules'),
        http.get<{ items: Compensation[] }>(root + '/compensations'),
      ])
      if (!current(id) || !manager.value) return
      ruleVersion.value = rules.version ?? null
      savedRules.value = JSON.stringify({ rules: rules.rules }, null, 2)
      ruleDraft.value = savedRules.value
      compensations.value = queue.items
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) managementBusy.value = false }
  }
  async function saveRules() {
    if (!manager.value || managementBusy.value) return
    let body: unknown
    try { body = JSON.parse(ruleDraft.value) } catch { error.value = '规则不是有效 JSON。'; return }
    const id = actor()
    managementBusy.value = true; error.value = ''
    try {
      const result = await rulesIntent.run(body, key =>
        http.put<{ version: number; rules: unknown[] }>(root + '/approval-rules', body, { idempotencyKey: key }))
      if (!current(id) || !manager.value) return
      rulesIntent.reset(); ruleVersion.value = result.version
      if (Array.isArray(result.rules)) {
        savedRules.value = JSON.stringify({ rules: result.rules }, null, 2)
        ruleDraft.value = savedRules.value
      }
      notice.value = '审批规则已保存，仅影响新申请。'
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) managementBusy.value = false }
  }
  async function retryCompensation(item: Compensation) {
    if (!manager.value || managementBusy.value || item.status !== 'DEAD') return
    const id = actor(); managementBusy.value = true; error.value = ''
    try {
      await retryIntent.run({ id: item.id, kind: item.kind }, key =>
        http.post(`${root}/compensations/${item.id}:retry`, { kind: item.kind }, { idempotencyKey: key }))
      if (!current(id) || !manager.value) return
      retryIntent.reset(); item.status = 'PENDING'
      notice.value = '因果校验通过，已重新入队；请刷新查看同步进展。'
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) managementBusy.value = false }
  }
  return { items, total, page, filter, pendingForMe, detail, records, reason, opinion, error, notice, busy, loading, allowed,
    manager, targetApprover, transferReason, ruleDraft, ruleVersion, savedRules, compensations, managementBusy,
    canOperate, load, open, operate, transfer, loadManagement, saveRules, retryCompensation,
    dispose() { alive = false; listVersion++; detailVersion++ } }
}
