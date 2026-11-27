import { computed, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { createIntent } from '@/admin/identity/intent'
import { describe, type FaultCategory } from './repairApi'

export interface Ticket {
  ticketId: number
  ticketNo: string
  status: 'REPORTED' | 'DISPATCHED' | 'IN_REPAIR' | 'COMPLETED' | 'ACCEPTED' | 'CANCELLED'
  roomId: number
  category: FaultCategory
  description: string
  reporterId: number
  assigneeId?: number | null
  contactPhoneMasked?: string
  roomBlockActive: boolean
  repairNote?: string | null
  createdAt: string
  rating?: { score: number; comment?: string | null; createdAt: string }
}
export interface Record {
  occurredAt: string
  action: string
  operatorId?: number | null
  note?: string | null
}
type Action = 'start' | 'complete' | 'accept' | 'reject' | 'cancel' | 'rating'
const ROOT = '/api/m3/v1/tickets'
const PAGE_SIZE = 20

export function useTicketWorkflow() {
  const items = ref<Ticket[]>([]), total = ref(0), page = ref(0), filter = ref('')
  const queue = ref(identitySession.profile.value?.permissions.includes('TICKET_REPAIR') ? 'assigned' : 'reported')
  const detail = ref<Ticket | null>(null), records = ref<Record[]>([])
  const note = ref(''), repairNote = ref(''), reason = ref(''), score = ref(5), comment = ref('')
  const loading = ref(false), busy = ref(false), error = ref(''), notice = ref('')
  const readAllowed = computed(() => permission('TICKET_READ'))
  const intent = createIntent()
  let alive = true, revision = 0, listVersion = 0, detailVersion = 0
  const actor = () => identitySession.profile.value?.id
  const permission = (code: string) => identitySession.profile.value?.permissions.includes(code) ?? false
  const current = (version: number) => alive && version === revision
  const stop = watch(() => [actor(), identitySession.profile.value?.permissions.join(',')], () => {
    revision++; listVersion++; detailVersion++
    items.value = []; total.value = 0; detail.value = null; records.value = []
    loading.value = false; error.value = ''; notice.value = ''
  }, { flush: 'sync' })
  function can(action: Action) {
    const row = detail.value
    if (!alive || !row || !readAllowed.value) return false
    if (action === 'start' || action === 'complete') {
      return permission('TICKET_REPAIR') && row.assigneeId === actor()
        && row.status === (action === 'start' ? 'DISPATCHED' : 'IN_REPAIR')
    }
    if (!permission('TICKET_REPORT') || row.reporterId !== actor()) return false
    if (action === 'accept' || action === 'reject') return row.status === 'COMPLETED'
    if (action === 'rating') return row.status === 'ACCEPTED' && !row.rating
    return row.status === 'REPORTED' || row.status === 'DISPATCHED'
  }
  async function load() {
    const scope = revision, version = ++listVersion
    if (!readAllowed.value) { items.value = []; total.value = 0; loading.value = false; return }
    loading.value = true; error.value = ''
    try {
      const query = new URLSearchParams({ page: String(page.value), size: String(PAGE_SIZE) })
      query.set('ownScope', queue.value)
      if (filter.value) query.set('status', filter.value)
      const result = await http.get<{ items: Ticket[]; total: number }>(ROOT + '?' + query)
      if (current(scope) && version === listVersion) { items.value = result.items; total.value = result.total }
    } catch (failure) {
      if (current(scope) && version === listVersion) { items.value = []; total.value = 0; error.value = describe(failure) }
    } finally { if (current(scope) && version === listVersion) loading.value = false }
  }
  async function open(id: number) {
    const scope = revision, version = ++detailVersion
    detail.value = null; records.value = []; error.value = ''
    if (!readAllowed.value) return
    try {
      const [row, timeline] = await Promise.all([
        http.get<Ticket>(`${ROOT}/${id}`), http.get<{ records: Record[] }>(`${ROOT}/${id}/timeline`),
      ])
      if (current(scope) && version === detailVersion) {
        detail.value = row; records.value = timeline.records
        note.value = ''; repairNote.value = ''; reason.value = ''; comment.value = ''
      }
    } catch (failure) { if (current(scope) && version === detailVersion) error.value = describe(failure) }
  }
  async function operate(action: Action) {
    if (busy.value) return
    const row = detail.value
    if (!row || !can(action)) { error.value = '当前权限、工单关系或状态不允许此操作。'; return }
    const body = action === 'complete' ? { repairNote: repairNote.value.trim() }
      : action === 'reject' || action === 'cancel' ? { reason: reason.value.trim() }
        : action === 'rating' ? { score: score.value, comment: comment.value.trim() } : { note: note.value.trim() }
    const length = (value: string) => Array.from(value).length
    if (action === 'complete' && (length(repairNote.value.trim()) < 5 || length(repairNote.value.trim()) > 2000)
      || action === 'reject' && (length(reason.value.trim()) < 5 || length(reason.value.trim()) > 500)
      || action === 'rating' && (!Number.isInteger(score.value) || score.value < 1 || score.value > 5)
      || length(note.value.trim()) > 500 || length(reason.value.trim()) > 500 || length(comment.value.trim()) > 500) {
      error.value = '维修说明至少五个字符且不超过2000字，退回原因至少五个字符，其他说明不超过500字，评分为1至5。'
      return
    }
    const scope = revision, selectedVersion = detailVersion
    busy.value = true; error.value = ''; notice.value = ''
    try {
      const result = await intent.run({ actor: actor(), ticketId: row.ticketId, action, body }, key =>
        http.post<{ code?: string }>(action === 'rating' ? `${ROOT}/${row.ticketId}/rating`
          : `${ROOT}/${row.ticketId}:${action}`, body, { idempotencyKey: key }))
      if (!current(scope)) return
      intent.reset()
      notice.value = result.code === 'DOWNSTREAM_SYNC_PENDING'
        ? '工单操作已保存，座位状态待同步；请稍后刷新详情。' : '工单操作已保存。'
      await load()
      if (selectedVersion === detailVersion) await open(row.ticketId)
    } catch (failure) { if (current(scope)) error.value = describe(failure) }
    finally { busy.value = false }
  }
  return { items, total, page, filter, queue, detail, records, note, repairNote, reason, score, comment,
    loading, busy, error, notice, readAllowed, can, load, open, operate, pageSize: PAGE_SIZE,
    dispose() { alive = false; revision++; listVersion++; detailVersion++; stop() } }
}
