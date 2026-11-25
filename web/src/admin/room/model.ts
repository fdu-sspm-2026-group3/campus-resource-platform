import { computed, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { createIntent } from '@/admin/identity/intent'
import { describe, PAGE_SIZE, pending, root, type Booking, type BookingPage, type SyncPending, type TimelineRecord } from '@/student/room-booking/types'

export function useRoomApproval() {
  const items = ref<Booking[]>([]), total = ref(0), page = ref(1), filter = ref('PENDING_L1')
  const detail = ref<Booking | null>(null), records = ref<TimelineRecord[]>([])
  const reason = ref(''), opinion = ref(''), error = ref(''), notice = ref('')
  const busy = ref(false), loading = ref(false)
  const allowed = computed(() => identitySession.profile.value?.permissions.includes('ROOM_BOOKING_APPROVE') ?? false)
  const intent = createIntent()
  let alive = true, listVersion = 0, detailVersion = 0
  const actor = () => identitySession.profile.value?.id
  const current = (id: number | undefined) => alive && id !== undefined && id === actor()
  function canOperate(booking: Booking): boolean {
    return allowed.value && pending(booking) && booking.approvalChain.some(node =>
      node.level === booking.currentLevel && node.status === 'PENDING' && node.approverId === actor())
  }
  async function load() {
    const id = actor(), version = ++listVersion
    if (!allowed.value) { items.value = []; total.value = 0; loading.value = false; return }
    loading.value = true; error.value = ''
    try {
      const query = new URLSearchParams({ page: String(page.value), pageSize: String(PAGE_SIZE) })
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
        ? '审批已保存，座位占用待同步；请刷新详情查看进展。'
        : action === 'approve' ? '审批通过。' : '申请已驳回。'
      reason.value = ''; opinion.value = ''
      await load(); await open(booking.bookingId)
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) busy.value = false }
  }
  return { items, total, page, filter, detail, records, reason, opinion, error, notice, busy, loading, allowed,
    canOperate, load, open, operate, dispose() { alive = false; listVersion++; detailVersion++ } }
}
