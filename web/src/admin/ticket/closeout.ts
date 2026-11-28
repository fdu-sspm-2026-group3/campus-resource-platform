import { computed, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { http } from '@/shared/api/http'
import { describe, dispatchTicket, requestKey, type FaultCategory } from './ticketAdminApi'

export interface Coverage { userId: number; enabled: boolean; categories: FaultCategory[]; roomIds: number[] }
export interface AuditEntry { id: number; eventId: string; status: string; attempts: number; lastError?: string }
type RecoveryTarget = { id?: number; outboxId?: number; status: string }
export function useTicketCloseout() {
  const canManage = computed(() => identitySession.profile.value?.permissions.includes('TICKET_MANAGE') ?? false)
  const canDispatch = computed(() => identitySession.profile.value?.permissions.includes('TICKET_DISPATCH') ?? false)
  const coverages = ref<Coverage[]>([]), audits = ref<AuditEntry[]>([]), candidates = ref<Coverage[]>([])
  const userId = ref(''), roomIds = ref(''), categories = ref<FaultCategory[]>([]), enabled = ref(true)
  const reason = ref(''), selectedCandidate = ref(''), loading = ref(false), busy = ref(false)
  const error = ref(''), notice = ref('')
  let readVersion = 0, auditVersion = 0, candidateVersion = 0, intent = '', key = '', candidateTicket = 0
  const actor = () => identitySession.profile.value?.id
  watch(() => [actor(), canManage.value, canDispatch.value], () => {
    readVersion++; auditVersion++; candidateVersion++
    coverages.value = []; audits.value = []; candidates.value = []; selectedCandidate.value = ''
    loading.value = false; error.value = ''; notice.value = ''
  }, { flush: 'sync' })
  function intentKey(value: unknown) {
    const fingerprint = JSON.stringify([actor(), value])
    if (intent !== fingerprint) { intent = fingerprint; key = requestKey() }
    return key
  }
  async function loadCoverage() {
    const version = ++readVersion, owner = actor()
    if (!canManage.value) { coverages.value = []; loading.value = false; return }
    loading.value = true; error.value = ''
    try {
      const result = await http.get<{ items: Coverage[] }>('/api/m3/v1/repairers')
      if (version === readVersion && canManage.value && owner === actor()) coverages.value = result.items
    } catch (e) { if (version === readVersion) { coverages.value = []; error.value = describe(e) } }
    finally { if (version === readVersion) loading.value = false }
  }
  async function loadAudit() {
    const owner = actor(), version = ++auditVersion
    if (!canManage.value) { audits.value = []; return }
    try {
      const result = await http.get<{ items: AuditEntry[] }>('/api/m3/v1/audit-outbox')
      if (version === auditVersion && canManage.value && owner === actor()) audits.value = result.items
    } catch (e) { if (version === auditVersion && owner === actor()) { audits.value = []; error.value = describe(e) } }
  }
  function edit(row: Coverage) {
    userId.value = String(row.userId); roomIds.value = row.roomIds.join(',')
    categories.value = [...row.categories]; enabled.value = row.enabled
  }
  async function write(operation: () => Promise<unknown>, message: string) {
    if (busy.value) return false
    busy.value = true; error.value = ''; notice.value = ''
    try { await operation(); key = ''; intent = ''; notice.value = message; return true }
    catch (e) { error.value = describe(e); return false }
    finally { busy.value = false }
  }
  async function saveCoverage() {
    if (!canManage.value || busy.value) return
    const user = Number(userId.value)
    const rooms = roomIds.value.split(/[,，\s]+/).filter(Boolean).map(Number)
    if (!Number.isSafeInteger(user) || user <= 0 || !rooms.length || rooms.length > 200
        || rooms.some(id => !Number.isSafeInteger(id) || id <= 0) || new Set(rooms).size !== rooms.length
        || !categories.value.length) { error.value = '请填写真实用户 ID、类别及不重复的教室 ID'; return }
    const body = { enabled: enabled.value, categories: [...categories.value], roomIds: rooms }
    const idempotencyKey = intentKey(['coverage', user, body])
    if (await write(() => http.put(`/api/m3/v1/repairers/${user}`, body, { idempotencyKey }), '维修覆盖已保存')) await loadCoverage()
  }
  async function recover(queue: 'BUSINESS' | 'AUDIT', row: RecoveryTarget) {
    if (!canManage.value || row.status !== 'DEAD' || busy.value) return
    const note = reason.value.trim(), id = queue === 'BUSINESS' ? row.outboxId : row.id
    if (!id || note.length < 5 || note.length > 500) { error.value = '请填写至少五字的处置原因'; return }
    const idempotencyKey = intentKey(['recover', queue, id, note])
    const path = queue === 'BUSINESS' ? 'outbox' : 'audit-outbox'
    if (await write(() => http.post(`/api/m3/v1/${path}/${id}:retry`, { reason: note }, { idempotencyKey }),
      '原记录已恢复待发，后台继续同步')) { row.status = 'PENDING'; await loadAudit() }
  }
  async function loadCandidates(ticketId: number) {
    const version = ++candidateVersion
    candidateTicket = ticketId; candidates.value = []; selectedCandidate.value = ''; error.value = ''
    if (!canDispatch.value && !canManage.value) return
    const owner = actor()
    try {
      const result = await http.get<{ items: Coverage[] }>(`/api/m3/v1/tickets/${ticketId}/candidates`)
      if (version === candidateVersion && candidateTicket === ticketId && owner === actor() && (canDispatch.value || canManage.value)) candidates.value = result.items
    } catch (e) { if (version === candidateVersion && owner === actor()) error.value = describe(e) }
  }
  async function dispatchCandidate(ticketId: number, reassign: boolean) {
    const assigneeId = Number(selectedCandidate.value)
    if (!canDispatch.value || candidateTicket !== ticketId || !candidates.value.some(row => row.userId === assigneeId)) {
      error.value = '请选择本单明确推荐的维修人员'; return
    }
    const body = { assigneeId, reassign }
    return write(() => dispatchTicket(ticketId, body, intentKey(['dispatch', ticketId, body])), '已派单')
  }
  async function autoDispatch(ticketId: number, reassign: boolean) {
    if (!canDispatch.value || candidateTicket !== ticketId || candidates.value.length !== 1) {
      error.value = '仅唯一候选可明确自动派单，多候选请人工选择'; return
    }
    const body = { reassign }
    return write(() => http.post(`/api/m3/v1/tickets/${ticketId}:auto-dispatch`, body,
      { idempotencyKey: intentKey(['auto', ticketId, body]) }), '已按唯一候选派单')
  }
  return { canManage, canDispatch, coverages, audits, candidates, userId, roomIds, categories, enabled,
    reason, selectedCandidate, loading, busy, error, notice, loadCoverage, loadAudit, edit, saveCoverage,
    recover, loadCandidates, dispatchCandidate, autoDispatch }
}
