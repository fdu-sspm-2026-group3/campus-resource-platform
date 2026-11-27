import { computed, reactive, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { ApiError } from '@/shared/api/http'
import { newRequestKey } from '@/shared/api/request-key'
import { spaceAdmin, type ManagedRoom, type ManagedSeat, type RoomInput, type SeatInput, type SocketType } from '@/shared/api/space-admin'
import { retireSeat } from './retirement-api'
const SEAT_RETIREMENT_INTENT = 'seat-delete'
const defaults = (): RoomInput => ({ name: '', location: '', departmentId: null, capacity: 60,
  floor: null, visibility: 'CAMPUS', roomType: 'GENERAL', weeklyOpenWindows: [], openWindowExceptions: [] })
export function useSpaceManagement() {
  const canManage = computed(() => identitySession.profile.value?.permissions.includes('SPACE_ADMIN') ?? false)
  const rooms = ref<ManagedRoom[]>([]), seats = ref<ManagedSeat[]>([]), selected = ref<ManagedRoom | null>(null)
  const form = reactive<RoomInput>(defaults()), editing = ref(false), seatId = ref<number | null>(null)
  const seatForm = reactive<SeatInput>({ seatNo: '', powerSocketType: 'NONE', active: true })
  const batch = ref(''), reason = ref(''), error = ref(''), notice = ref(''), loading = ref(false), busy = ref(false)
  const deleteConfirmed = ref(false), seatDeleteConfirmed = ref(false)
  let revision = 0, pending: Promise<void> | null = null
  const intents = new Map<string, { signature: string; key: string }>()
  watch(canManage, allowed => {
    if (!allowed) {
      revision++; selected.value = null; rooms.value = []; seats.value = []; editing.value = false; loading.value = false
      seatId.value = null; seatDeleteConfirmed.value = false
    }
  }, { flush: 'sync' })
  function describe(failure: unknown) {
    if (failure instanceof ApiError) {
      if ((failure.status === 401 || failure.status === 403) && identitySession.profile.value)
        identitySession.profile.value = { ...identitySession.profile.value, permissions: [] }
      return `${failure.message}${failure.traceId ? `（追踪 ${failure.traceId}）` : ''}`
    }
    return failure instanceof Error ? failure.message : '操作失败，请重试'
  }
  async function refresh() {
    if (!canManage.value) return
    const current = ++revision
    loading.value = true; error.value = ''
    try { const list = await spaceAdmin.rooms(); if (current === revision && canManage.value) rooms.value = list }
    catch (failure) { if (current === revision) error.value = describe(failure) }
    finally { if (current === revision) loading.value = false }
  }
  function newRoom() {
    if (!canManage.value || busy.value) return
    revision++; selected.value = null; seats.value = []; editing.value = true; loading.value = false
    Object.assign(form, defaults()); deleteConfirmed.value = false; seatId.value = null; seatDeleteConfirmed.value = false
    error.value = ''; notice.value = ''
  }
  async function openRoom(room: ManagedRoom) {
    if (!canManage.value || busy.value) return
    const current = ++revision
    selected.value = room; editing.value = false; loading.value = true; error.value = ''
    deleteConfirmed.value = false; seatId.value = null; seatDeleteConfirmed.value = false
    try {
      const [detail, rules, list] = await Promise.all([spaceAdmin.room(room.roomId), spaceAdmin.rules(room.roomId), spaceAdmin.seats(room.roomId)])
      if (current !== revision || !canManage.value) return
      selected.value = detail; Object.assign(form, detail, rules, { roomType: detail.roomType }); seats.value = list; editing.value = true
    } catch (failure) { if (current === revision) error.value = describe(failure) }
    finally { if (current === revision) loading.value = false }
  }
  async function write(action: string, body: unknown, operation: (key: string) => Promise<unknown>, success: () => Promise<void>) {
    if (!canManage.value || loading.value) return
    if (pending) return pending
    const signature = JSON.stringify(body), old = intents.get(action)
    const intent = old?.signature === signature ? old : { signature, key: newRequestKey() }
    intents.set(action, intent); busy.value = true; error.value = ''; notice.value = ''
    pending = (async () => {
      try {
        await operation(intent.key); intents.delete(action); notice.value = '已保存'
        if (canManage.value) await success()
      } catch (failure) { error.value = describe(failure) }
      finally { busy.value = false; pending = null }
    })()
    return pending
  }
  async function reloadSelected() {
    const id = selected.value?.roomId
    if (!id || !canManage.value) return
    const [detail, rules, list] = await Promise.all([spaceAdmin.room(id), spaceAdmin.rules(id), spaceAdmin.seats(id)])
    if (canManage.value && selected.value?.roomId === id) {
      selected.value = detail; Object.assign(form, detail, rules, { roomType: detail.roomType }); seats.value = list
    }
  }
  async function saveRoom() {
    if (!canManage.value) return
    if ((form.departmentId as unknown) === '') form.departmentId = null
    if ((form.floor as unknown) === '') form.floor = null
    if (form.roomType !== undefined && !/^[A-Z][A-Z0-9_]{0,39}$/.test(form.roomType)) {
      error.value = '教室类型须为1–40字大写标识，以字母开头，仅含字母、数字、下划线。'; return
    }
    if (!form.name.trim() || !form.location.trim() || !Number.isInteger(form.capacity) || form.capacity < 1
      || (form.departmentId === null && form.visibility !== 'CAMPUS')
      || (form.departmentId !== null && (!Number.isInteger(form.departmentId) || form.departmentId < 1))) {
      error.value = '请填写名称、位置、正整数容量；院系教室必须指定正整数院系。'; return
    }
    const body: RoomInput = JSON.parse(JSON.stringify(form))
    const { name, location, departmentId, capacity, floor, visibility, roomType, weeklyOpenWindows, openWindowExceptions } = body
    const input = { name, location, departmentId, capacity, floor, visibility, roomType, weeklyOpenWindows, openWindowExceptions }
    const id = selected.value?.roomId
    await write(`room:${id ?? 'new'}`, input, key => id ? spaceAdmin.update(id, input, key) : spaceAdmin.create(input, key),
      async () => { await refresh(); if (id) await reloadSelected(); else { editing.value = false; Object.assign(form, defaults()) } })
  }
  async function registerSeats() {
    if (!canManage.value || !selected.value) return
    const lines = batch.value.split('\n').map(line => line.trim()).filter(Boolean)
    const items: { seatNo: string; powerSocketType: SocketType }[] = [], seen = new Set<string>()
    for (const line of lines) {
      const parts = line.split(',').map(item => item.trim()), [seatNo, socket] = parts
      if (parts.length !== 2 || !seatNo || !['FIXED', 'RAIL', 'NONE'].includes(socket)) { error.value = '每行填写：全局编号,FIXED/RAIL/NONE'; return }
      if (seen.has(seatNo)) { error.value = '批量编号重复，请修改后登记'; return }
      seen.add(seatNo); items.push({ seatNo, powerSocketType: socket as SocketType })
    }
    if (!items.length) { error.value = '请填写至少一个座位'; return }
    const room = selected.value.roomId
    await write(`batch:${room}`, items, key => spaceAdmin.batch(room, items, key),
      async () => { batch.value = ''; await reloadSelected() })
  }
  function editSeat(seat: ManagedSeat) {
    if (!canManage.value || busy.value) return
    seatId.value = seat.seatId
    seatDeleteConfirmed.value = false
    Object.assign(seatForm, { seatNo: seat.seatNo ?? '', powerSocketType: seat.powerSocketType, active: seat.active })
  }
  async function saveSeat() {
    if (!canManage.value || !seatId.value) return
    if (!seatForm.seatNo.trim() || seatForm.seatNo !== seatForm.seatNo.trim()) { error.value = '请填写无首尾空格的全局编号'; return }
    const id = seatId.value, input = { ...seatForm }
    await write(`seat:${id}`, input, key => spaceAdmin.updateSeat(id, input, key),
      async () => { seatId.value = null; seatDeleteConfirmed.value = false; await reloadSelected() })
  }
  async function deleteSeat() {
    if (!canManage.value || !selected.value || !seatId.value || !seatDeleteConfirmed.value) return
    const id = seatId.value
    await write(`${SEAT_RETIREMENT_INTENT}:${id}`, { id }, key => retireSeat(id, key), async () => {
      seatId.value = null; seatDeleteConfirmed.value = false
      notice.value = '座位已注销，编号与历史记录保留。'
      await reloadSelected()
    })
  }
  async function setActive() {
    if (!canManage.value || !selected.value) return
    if (!reason.value.trim()) { error.value = '请填写启停原因'; return }
    const id = selected.value.roomId, input = { active: !selected.value.active, reason: reason.value.trim() }
    await write(`active:${id}`, input, key => spaceAdmin.active(id, input, key),
      async () => { reason.value = ''; await reloadSelected(); await refresh() })
  }
  async function deleteRoom() {
    if (!canManage.value || !selected.value || !deleteConfirmed.value) return
    const id = selected.value.roomId
    await write(`delete:${id}`, { id }, key => spaceAdmin.remove(id, key),
      async () => { selected.value = null; editing.value = false; seats.value = []; await refresh() })
  }
  return { canManage, rooms, seats, selected, form, editing, seatId, seatForm, batch, reason, error, notice,
    loading, busy, deleteConfirmed, seatDeleteConfirmed, refresh, newRoom, openRoom, saveRoom, registerSeats,
    editSeat, saveSeat, deleteSeat, setActive, deleteRoom }
}
