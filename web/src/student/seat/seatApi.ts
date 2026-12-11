import { computed, getCurrentScope, onScopeDispose, readonly, ref, watch } from 'vue'
import { authToken, authGeneration, setAuthToken } from '@/shared/auth/token'
import { ApiError, http } from '@/shared/api/http'

export const base = '/api/m1/v1'
const token = authToken
export const signedIn = computed(() => Boolean(token.value))
export const sessionGeneration = readonly(authGeneration)
export function setStudentToken(value: string | null) { setAuthToken(value) }

export type Power = 'FIXED' | 'RAIL' | 'NONE'
export type BookingStatus = 'RESERVED' | 'CHECKED_IN' | 'COMPLETED' | 'VIOLATED' | 'CANCELLED'

export interface WindowRange { from: string; to: string }
export interface Room {
  roomId: number
  name: string
  location: string
  openWindows: WindowRange[]
  availableSeatCount: number
}
export interface Seat {
  seatId: number
  roomId: number
  seatNo: string
  floor: number
  roomCapacity: number
  powerSocketType: Power
}
export interface Booking {
  reservationId: number
  roomName: string
  seatNo: string
  timeFrom: string
  timeTo: string
  checkinDeadline: string
  checkedInAt?: string | null
  status: BookingStatus
  maintenanceCancellation?: { reason: string; noViolation: true; cancelledAt: string }
}
export interface BookingPage { items: Booking[]; total: number; page: number; size: number }

export const powerLabels: Record<Power, string> = { FIXED: '固定插座', RAIL: '轨道插座', NONE: '无插座' }
export const statusLabels: Record<BookingStatus, string> = {
  RESERVED: '待签到', CHECKED_IN: '已签到', COMPLETED: '已完成', VIOLATED: '已违约', CANCELLED: '已取消',
}

export function requestKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('')
}

function expireSession(error: unknown, issuedToken: string | null) {
  if (error instanceof ApiError && error.status === 401 && issuedToken === token.value) {
    setStudentToken(null)
  }
}

export async function readSeat<T>(path: string): Promise<T> {
  const issuedToken = token.value
  try {
    return await http.get<T>(base + path)
  } catch (error) {
    expireSession(error, issuedToken)
    throw error
  }
}

export function errorMessage(error: unknown): string {
  if (!(error instanceof ApiError)) return '暂时无法完成操作，请重试。'
  switch (error.code) {
    case 'TIMEOUT': return '请求超时，请重试。'
    case 'NETWORK_ERROR': return '连接失败，请检查网络后重试。'
    case 'CHECKIN_CODE_INVALID': return '签到码无效或已更新。请核对预约教室，重新读取屏幕上的 12 位签到码后重试。'
    case 'CHECKIN_CODE_ROOM_MISMATCH': return '这是其他教室的签到码。请到预约教室，重新读取屏幕上的 12 位签到码。'
    case 'CHECKIN_WINDOW_EXPIRED': return '这笔预约已超过签到截止时间，无法补签。请到我的预约刷新处理结果。'
    case 'SEAT_ALREADY_TAKEN': return '这个座位在所选时段已被预约，请更换座位或时间。'
    case 'SEAT_BLOCKED_BY_ROOM': return error.details?.blockSource === 'M3_MAINTENANCE'
      ? '教室在这个时段维修，请更换教室或时间。' : '教室在这个时段已被整室占用，请更换教室或时间。'
    case 'SEAT_OUT_OF_OPEN_WINDOW': return '预约时段超出教室开放时间。'
    case 'SEAT_VIOLATION_LIMIT_REACHED': return typeof error.details?.suspendedUntil === 'string'
      ? '违约封禁尚未结束，可再次预约时间：' + formatTime(error.details.suspendedUntil)
      : '违约封禁尚未结束，暂时无法预约。'
    default: return error.message
  }
}

export function useSeatWrite() {
  const pending = ref(false)
  const error = ref('')
  const errorCode = ref('')
  const attempts = new Map<string, string>()
  let alive = true, version = 0
  const stop = watch(authGeneration, () => {
    version++; attempts.clear(); pending.value = false; error.value = ''; errorCode.value = ''
  }, { flush: 'sync' })
  const dispose = () => { alive = false; version++; stop(); attempts.clear() }
  if (getCurrentScope()) onScopeDispose(dispose)
  async function run<T>(path: string, body?: unknown): Promise<T | undefined> {
    if (!alive || pending.value) return undefined
    const request = ++version, generation = authGeneration.value
    const current = () => alive && version === request && generation === authGeneration.value
    const intent = JSON.stringify([path, body])
    const key = attempts.get(intent) ?? requestKey()
    attempts.set(intent, key)
    const issuedToken = token.value
    pending.value = true
    error.value = ''; errorCode.value = ''
    try {
      const result = await http.post<T>(base + path, body, { idempotencyKey: key })
      if (!current()) return undefined
      attempts.delete(intent)
      return result
    } catch (failure) {
      if (current()) {
        error.value = errorMessage(failure)
        errorCode.value = failure instanceof ApiError ? failure.code : ''
        expireSession(failure, issuedToken)
      }
      return undefined
    } finally {
      if (current()) pending.value = false
    }
  }
  return { pending, error, errorCode, run, dispose }
}

const shanghaiDate = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
})
const shanghaiTime = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

export function localDay(date = new Date()) {
  const parts = Object.fromEntries(shanghaiDate.formatToParts(date).map(part => [part.type, part.value]))
  return [parts.year, parts.month, parts.day].join('-')
}

export function startAt(day: string, hour: number) {
  return new Date(day + 'T' + String(hour).padStart(2, '0') + ':00:00+08:00')
}

export function futureStart(day: string, hour: number): Date {
  const start = startAt(day, hour)
  if (!Number.isFinite(start.getTime()) || start.getTime() <= Date.now()) {
    throw new Error('请选择未来的整点开始时间。')
  }
  return start
}

export function formatTime(value: string) { return shanghaiTime.format(new Date(value)) }
export function formatRange(from: string, to: string) { return formatTime(from) + ' 至 ' + formatTime(to) }
export const hours = Array.from({ length: 24 }, (_, hour) => hour)

export function checkinState(booking: Pick<Booking, 'status' | 'timeFrom' | 'checkinDeadline'>, now = Date.now()) {
  if (booking.status !== 'RESERVED') return 'done'
  if (now < Date.parse(booking.timeFrom)) return 'before'
  return now < Date.parse(booking.checkinDeadline) ? 'open' : 'expired'
}
export const checkinLabels = { before: '还未到签到时间', open: '现在可以签到', expired: '签到窗口已结束', done: '无需签到' }
export function nextHour(now = Date.now()) {
  const start = new Date((Math.floor(now / 3600_000) + 1) * 3600_000)
  return { date: localDay(start), hour: Number(new Intl.DateTimeFormat('en-GB', {
    timeZone: 'Asia/Shanghai', hour: '2-digit', hourCycle: 'h23',
  }).format(start)) }
}
