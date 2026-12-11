import { computed, ref, watch } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { loadOwnPreferences, favoriteRoom } from '@/shared/account/preferences'
import { ownProfileCache } from '@/shared/account/profile'
import { errorMessage, futureStart, localDay, nextHour, readSeat, startAt, useSeatWrite,
  type Booking, type Power, type Room, type Seat, type WindowRange } from './seatApi'
const FILTER_KEY = 'csp.seat.filters'
export function useSeatSearch(prefill?: { from?: unknown; to?: unknown }) {
  const initial = nextHour()
  const date = ref(initial.date), hour = ref(initial.hour), duration = ref(1)
  const immediateEnabled = ref(false), immediate = ref(false)
  const socket = ref<Power | ''>(''), floor = ref<number | ''>(''), capacity = ref<number | ''>('')
  const maxHours = ref<number | null>(null), rooms = ref<Room[] | null>(null), roomId = ref<number | null>(null)
  const seats = ref<Seat[] | null>(null), selection = ref<Seat | null>(null), range = ref<WindowRange | null>(null)
  const loading = ref(false), error = ref(''), booked = ref<Booking | null>(null)
  const prefillNotice = ref('')
  const needsDepartment = ref(false)
  const { pending: saving, error: writeError, run } = useSeatWrite()
  const selectedRoom = computed(() => rooms.value?.find(r => r.roomId === roomId.value))
  const roomQuery = ref(''), favoritesOnly = ref(false), favoriteBusy = ref(false)
  const favorites = computed(() => {
    const own = ownProfileCache.value
    return own && own.id === actor ? own.preferences.favoriteRoomIds : []
  })
  const filteredRooms = computed(() => (rooms.value ?? []).filter(room =>
    (!favoritesOnly.value || favorites.value.includes(room.roomId))
    && `${room.name} ${room.location}`.toLowerCase().includes(roomQuery.value.trim().toLowerCase())))
  const actor = identitySession.profile.value?.id
  const filterKey = FILTER_KEY + ':' + (actor ?? 'anonymous')
  const currentActor = () => actor === identitySession.profile.value?.id
  let alive = true, revision = 0, readingRooms = false
  const stopActor = watch(() => identitySession.profile.value?.id, () => {
    revision++; rooms.value = null; seats.value = null; selection.value = null
    roomId.value = null; booked.value = null; range.value = null
    loading.value = false; error.value = ''; needsDepartment.value = false
  }, { flush: 'sync' })
  const stopTime = watch([date, hour, duration, immediate], () => {
    revision++; range.value = null; rooms.value = null; seats.value = null; selection.value = null
    loading.value = false
    prefillNotice.value = ''
  }, { flush: 'sync' })
  const stopFilter = watch([roomId, socket, floor, capacity], () => {
    selection.value = null
    if (roomId.value === null && !readingRooms) {
      revision++; seats.value = null; loading.value = false
      return
    }
    if (!readingRooms && range.value) void findSeats()
  }, { flush: 'sync' })
  function pickVisibleRoom() {
    const visible = filteredRooms.value
    if (!visible.some(r => r.roomId === roomId.value)) {
      roomId.value = (visible.find(r => r.availableSeatCount > 0) ?? visible[0])?.roomId ?? null
    }
  }
  const stopRooms = watch(filteredRooms, () => { if (!readingRooms) pickVisibleRoom() })
  function saveFilters() {
    try { localStorage.setItem(filterKey, JSON.stringify({ date: date.value, hour: hour.value,
      duration: duration.value, socket: socket.value, floor: floor.value, capacity: capacity.value })) } catch { /* 存储不可用不影响查询。 */ }
  }
  async function initialize() {
    const preference = await loadOwnPreferences()
    if (preference && currentActor()) {
      socket.value = preference.preferences.powerSocketType as Power | ''
      roomId.value = preference.preferences.preferredRoomId
    }
    try {
      const stored = JSON.parse(localStorage.getItem(filterKey) ?? 'null')
      if (stored && typeof stored.date === 'string' && Number.isInteger(stored.hour)
        && Date.parse(stored.date + 'T' + String(stored.hour).padStart(2, '0') + ':00:00+08:00') > Date.now()) {
        date.value = stored.date; hour.value = stored.hour
        if (Number.isInteger(stored.duration) && stored.duration > 0) duration.value = stored.duration
      }
      if (stored && ['FIXED', 'RAIL', 'NONE', ''].includes(stored.socket)) socket.value = stored.socket
      if (stored && Number.isInteger(stored.floor) && stored.floor > 0) floor.value = stored.floor
      if (stored && Number.isInteger(stored.capacity) && stored.capacity > 0) capacity.value = stored.capacity
    } catch { /* 旧筛选无法解析时使用合理默认值。 */ }
    try {
      const key = ['m1', 'booking', 'max-hours'].join('.')
      const config = await http.get<{ key: string; value: number; version: number }>('/api/d/identity/v1/configs/' + key)
      if (!alive || !currentActor()) return
      if (config.key !== key || !Number.isInteger(config.version) || config.version < 1
        || !Number.isInteger(config.value) || config.value < 1) throw new Error('预约时长配置暂不可用。')
      maxHours.value = config.value; duration.value = Math.min(duration.value, config.value)
      const availability = await readSeat<{ enabled: boolean }>('/reservations:immediate').catch(() => null)
      if (!alive || !currentActor()) return
      immediateEnabled.value = availability?.enabled === true
      if (!immediateEnabled.value) immediate.value = false
      if (prefill && (prefill.from !== undefined || prefill.to !== undefined)) {
        const stamp = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/
        const from = typeof prefill.from === 'string' && stamp.test(prefill.from) ? Date.parse(prefill.from) : NaN
        const to = typeof prefill.to === 'string' && stamp.test(prefill.to) ? Date.parse(prefill.to) : NaN
        if (from > Date.now()) {
          const day = localDay(new Date(from))
          const startHour = (from - startAt(day, 0).getTime()) / 3600_000
          const length = (to - from) / 3600_000
          if (Number.isInteger(startHour) && Number.isInteger(length) && length >= 1
              && length <= config.value && startHour + length <= 24) {
            immediate.value = false; date.value = day; hour.value = startHour; duration.value = length
            prefillNotice.value = '已带入原预约时段，请选择其他可用座位。'
          }
        }
        if (!prefillNotice.value) {
          prefillNotice.value = '原时段已过或不符合当前预约要求，请重新选择时段。'
          return
        }
      }
      await findRooms()
    } catch (failure) { if (alive && currentActor()) error.value = errorMessage(failure) }
  }
  async function findRooms() {
    if (!alive || !currentActor() || saving.value || readingRooms) return
    error.value = ''; needsDepartment.value = false; selection.value = null; booked.value = null
    try {
      const from = immediate.value ? new Date() : futureStart(date.value, hour.value)
      if (!maxHours.value) throw new Error('预约时长上限尚未加载，请重试。')
      if (!Number.isInteger(duration.value) || duration.value < 1 || duration.value > maxHours.value)
        throw new Error(`当前最多预约 ${maxHours.value} 小时。`)
      if (!immediate.value && hour.value + duration.value > 24) throw new Error('预约结束不能跨过当天午夜，请调整开始时间或时长。')
      range.value = { from: from.toISOString(), to: new Date(from.getTime() + duration.value * 3600_000).toISOString() }
    } catch (failure) { error.value = failure instanceof Error ? failure.message : '请选择有效时段。'; return }
    const version = ++revision
    loading.value = true; readingRooms = true; rooms.value = null; seats.value = null
    try {
      const result = await readSeat<Room[]>('/rooms?' + new URLSearchParams({ ...range.value! }))
      if (!alive || !currentActor() || revision !== version) return
      rooms.value = result
      pickVisibleRoom()
      saveFilters()
    } catch (failure) {
      if (alive && currentActor() && version === revision) {
        needsDepartment.value = failure instanceof ApiError && failure.status === 403
          && failure.code === 'FORBIDDEN_MISSING_PERMISSION' && !identitySession.profile.value?.departmentId
        rooms.value = null
        if (!needsDepartment.value) error.value = errorMessage(failure)
      }
    }
    finally { readingRooms = false; if (alive && currentActor() && version === revision) loading.value = false }
    if (alive && currentActor() && version === revision) await findSeats()
  }
  async function findSeats() {
    if (!alive || !currentActor() || !range.value || roomId.value === null) return
    const version = ++revision, selected = roomId.value
    loading.value = true; error.value = ''; selection.value = null; seats.value = null
    const params = new URLSearchParams({ ...range.value })
    if (socket.value) params.set('powerSocketType', socket.value)
    if (floor.value !== '') params.set('floor', String(floor.value))
    if (capacity.value !== '') params.set('minCapacity', String(capacity.value))
    try {
      const result = await readSeat<Seat[]>('/rooms/' + selected + '/available-seats?' + params)
      if (alive && currentActor() && version === revision) { seats.value = result; saveFilters() }
    } catch (failure) { if (alive && currentActor() && version === revision) error.value = errorMessage(failure) }
    finally { if (alive && currentActor() && version === revision) loading.value = false }
  }
  async function book() {
    if (!alive || !currentActor() || !selection.value || !range.value) return
    const { seatId, roomId: bookedRoomId } = selection.value
    const result = immediate.value
      ? await run<Booking>('/reservations:immediate', { seatId, durationHours: duration.value })
      : await run<Booking>('/reservations', { seatId, timeFrom: range.value.from, timeTo: range.value.to })
    if (!result || !alive || !currentActor()) return
    booked.value = result; seats.value = seats.value?.filter(s => s.seatId !== seatId) ?? null; selection.value = null
    const room = rooms.value?.find(item => item.roomId === bookedRoomId)
    if (room) room.availableSeatCount = Math.max(0, room.availableSeatCount - 1)
  }
  function clearFilters() {
    roomQuery.value = ''; favoritesOnly.value = false; socket.value = ''; floor.value = ''; capacity.value = ''
    saveFilters()
  }
  async function toggleFavorite() {
    if (roomId.value === null || favoriteBusy.value) return
    favoriteBusy.value = true
    try { await favoriteRoom(roomId.value) }
    catch (failure) { error.value = errorMessage(failure) }
    finally { favoriteBusy.value = false }
  }
  return { date, hour, duration, immediate, immediateEnabled, socket, floor, capacity, maxHours, rooms, roomId, seats, selection,
    range, loading, error, booked, saving, writeError, selectedRoom, prefillNotice, needsDepartment, initialize, findRooms, findSeats, book,
    roomQuery, filteredRooms, favoritesOnly, favorites, favoriteBusy, toggleFavorite, clearFilters,
    dispose() { alive = false; revision++; stopTime(); stopFilter(); stopActor(); stopRooms() } }
}
