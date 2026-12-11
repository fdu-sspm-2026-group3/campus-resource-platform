import { computed, reactive, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { createIntent } from '@/admin/identity/intent'
import { describe, PAGE_SIZE, cancellable, root, type Booking, type BookingPage, type TimelineRecord, type SyncPending } from './types'
import { localDay, nextHour, startAt } from '@/student/seat/seatApi'
type Room = { roomId: number; name: string; location: string; capacity?: number; visibility?: string; roomType?: string; active: boolean }
type Preview = { roomId: number; maxMinutes: number; bookable: boolean; ruleVersion?: number; legacyVersion?: number;
  approvalChain: { level: number; approverId: number; approverDisplayName?: string; timeoutMinutes: number }[] }
type Opening = { roomId: number; date: string; available: boolean; windows: { from: string; to: string }[]; exceptionReason?: string | null }

export function applicationInterval(date: string, fromHour: string, toHour: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || !/^(?:[01]\d|2[0-3])$/.test(fromHour)
    || !/^(?:[01]\d|2[0-4])$/.test(toHour) || fromHour >= toHour) return null
  const midnight = startAt(date, 0)
  if (!Number.isFinite(midnight.getTime()) || localDay(midnight) !== date) return null
  const toDay = toHour === '24' ? localDay(new Date(midnight.getTime() + 86_400_000)) : date
  return { timeFrom: `${date}T${fromHour}:00:00+08:00`,
    timeTo: `${toDay}T${toHour === '24' ? '00' : toHour}:00:00+08:00` }
}

export function useRoomBooking() {
  const initial = nextHour()
  const fromHour = initial.hour
  const form = reactive({ roomId: 0, date: initial.date, fromHour: String(fromHour).padStart(2,'0'),
    toHour: String(fromHour + 1).padStart(2,'0'), purpose: '', expectedAttendees: 1, contactPhone: '' })
  const items = ref<Booking[]>([]), rooms = ref<Room[]>([])
  const selectedRoom = computed(() => rooms.value.find(r => r.roomId === form.roomId))
  const preview = ref<Preview | null>(null), previewError = ref(''), previewBusy = ref(false)
  const opening = ref<Opening | null>(null), openingError = ref(''), openingBusy = ref(false)
  const total = ref(0), page = ref(1), filter = ref('')
  const detail = ref<Booking | null>(null), records = ref<TimelineRecord[]>([])
  const busy = ref(false), loading = ref(false), error = ref(''), notice = ref(''), roomError = ref('')
  const canSubmit = computed(() => identitySession.profile.value?.permissions.includes('ROOM_BOOKING_SUBMIT') ?? false)
  const intent = createIntent(), cancellation = createIntent()
  let alive = true, listVersion = 0, detailVersion = 0
  const actor = () => identitySession.profile.value?.id
  const current = (id: number | undefined) => alive && id !== undefined && id === actor()
  let previewVersion = 0, openingVersion = 0
  const stopOpening = watch(() => [form.roomId, form.date], () => {
    openingVersion++; opening.value = null; openingError.value = ''; openingBusy.value = false
  }, { flush: 'sync' })
  async function loadWindows() {
    const room = form.roomId, date = form.date, id = actor(), version = ++openingVersion
    opening.value = null; openingError.value = ''
    if (!room || !date) return
    openingBusy.value = true
    try {
      const result = await http.get<Opening>(`/api/d/space/v2/consumer/rooms/${room}/open-windows?` + new URLSearchParams({ date }))
      if (current(id) && version === openingVersion && room === form.roomId && date === form.date) opening.value = result
    } catch (failure) { if (current(id) && version === openingVersion) openingError.value = describe(failure) }
    finally { if (current(id) && version === openingVersion) openingBusy.value = false }
  }
  const stopPreview = watch(() => [form.roomId, form.date, form.fromHour, form.toHour, form.purpose], () => {
    previewVersion++; preview.value = null; previewError.value = ''; previewBusy.value = false
  }, { flush: 'sync' })
  async function checkPreview() {
    if (!canSubmit.value || !form.roomId || !form.date || !form.purpose.trim()) {
      previewError.value = '请选择教室、时段并填写用途后预检。'; return
    }
    const interval = applicationInterval(form.date, form.fromHour, form.toHour)
    if (!interval) { previewError.value = '请选择有效日期，结束时间须晚于开始时间。'; return }
    const id = actor(), version = ++previewVersion
    previewBusy.value = true; previewError.value = ''; preview.value = null
    try {
      const query = new URLSearchParams({ roomId: String(form.roomId), from: interval.timeFrom,
        to: interval.timeTo, purpose: form.purpose.trim() })
      const result = await http.get<Preview>(root + '/room-booking-preview?' + query)
      if (current(id) && version === previewVersion) preview.value = result
    } catch (failure) { if (current(id) && version === previewVersion) previewError.value = describe(failure) }
    finally { if (current(id) && version === previewVersion) previewBusy.value = false }
  }

  async function load() {
    const id = actor(), version = ++listVersion
    if (!id) return
    loading.value = true; error.value = ''
    try {
      const query = new URLSearchParams({ applicantId: String(id), page: String(page.value), pageSize: String(PAGE_SIZE) })
      if (filter.value) query.set('status', filter.value)
      const result = await http.get<BookingPage>(root + '/room-bookings?' + query)
      if (!current(id) || version !== listVersion) return
      items.value = result.items; total.value = result.total
    } catch (failure) {
      if (current(id) && version === listVersion) { items.value = []; total.value = 0; error.value = describe(failure) }
    } finally { if (current(id) && version === listVersion) loading.value = false }
  }
  async function loadRooms() {
    const id = actor()
    try {
      const result = await http.get<Room[]>('/api/d/space/v2/consumer/rooms?active=true')
      if (current(id)) { rooms.value = result.filter(r => r.active); roomError.value = '' }
    } catch (failure) { if (current(id)) roomError.value = '教室加载失败：' + describe(failure) }
  }
  async function submit() {
    if (busy.value || !canSubmit.value) return
    if (selectedRoom.value?.capacity && form.expectedAttendees > selectedRoom.value.capacity) {
      error.value = '预计人数超过所选教室容量，请调整人数或更换教室。'; return
    }
    const interval = applicationInterval(form.date, form.fromHour, form.toHour)
    if (!form.roomId || !interval || !form.purpose.trim() || !form.contactPhone.trim()
        || !Number.isInteger(form.expectedAttendees) || form.expectedAttendees < 1) {
      error.value = '请填写完整申请，结束时间须晚于开始时间。'; return
    }
    const id = actor()
    busy.value = true; error.value = ''; notice.value = ''
    const body = { roomId: form.roomId, date: form.date, ...interval,
      purpose: form.purpose.trim(), expectedAttendees: form.expectedAttendees, contactPhone: form.contactPhone.trim() }
    try {
      const result = await intent.run(body, key => http.post<Booking>(root + '/room-bookings', body, { idempotencyKey: key }))
      if (!current(id)) return
      intent.reset(); form.contactPhone = ''; notice.value = `申请 #${result.bookingId} 已提交，等待审批。`
      page.value = 1; await load(); await open(result.bookingId)
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) busy.value = false }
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
  async function cancel(booking: Booking) {
    if (busy.value) return
    if (!canSubmit.value || !cancellable(booking) || booking.applicantId !== actor()) { error.value = '只能撤销本人待审批或已通过的申请。'; return }
    const id = actor(); busy.value = true; error.value = ''; notice.value = ''
    try {
      const result = await cancellation.run({ bookingId: booking.bookingId, status: booking.status }, key =>
        http.post<Booking | SyncPending>(`${root}/room-bookings/${booking.bookingId}:cancel`, {}, { idempotencyKey: key }))
      if (!current(id)) return
      cancellation.reset()
      notice.value = 'code' in result && result.code === 'DOWNSTREAM_SYNC_PENDING'
        ? `申请 #${booking.bookingId} 的撤销已保存，资源释放待同步确认，请稍后刷新。`
        : 'status' in result && result.status.startsWith('CANCEL_PENDING_L')
          ? `申请 #${booking.bookingId} 已提交撤销审批，原占用保留至末级通过。`
          : `申请 #${booking.bookingId} 已撤销。`
      await load(); if (detail.value?.bookingId === booking.bookingId) await open(booking.bookingId)
    } catch (failure) { if (current(id)) error.value = describe(failure) }
    finally { if (current(id)) busy.value = false }
  }
  return { form, rooms, selectedRoom, preview, previewError, previewBusy, checkPreview,
    opening, openingError, openingBusy, loadWindows,
    items, total, page, filter, detail, records, busy, loading, error, notice, roomError, canSubmit,
    load, loadRooms, submit, open, cancel, dispose() { alive = false; listVersion++; detailVersion++; previewVersion++; openingVersion++; stopPreview(); stopOpening() } }
}
