import { http, ApiError } from './http'
export const seatPermissions = {
  statistics: 'STATISTICS_READ', violations: 'SEAT_VIOLATION_READ_ALL', history: 'SEAT_STATE_HISTORY_READ',
} as const
export interface Violation {
  violationId: number; reservationId: number; userId: number; roomId: number; seatId: number
  roomName: string; seatNo: string; reason: string; occurredAt: string
}
export interface ViolationPage { items: Violation[]; page: number; size: number; total: number }
export interface RestrictionView {
  userId: number
  restriction: { triggerViolationId: number; suspendedUntil: string } | null
}
export interface Statistics {
  version: 'v1'; timezone: 'Asia/Shanghai'; from: string; to: string
  rooms: Array<{ roomId: number; openSeatHours: number; reservedSeatHours: number
    utilizationRate: number | null; completedReservations: number; activeSeatCount: number
    turnoverRate: number | null; violationCount: number
    peakHours: Array<{ hour: number; reservedSeatHours: number }> }>
}
export interface StateHistory {
  seatId: number; seatNo: string; roomId: number
  records: Array<{ occurredAt: string; fromStatus: string | null; toStatus: string; source: string
    sourceRef: string | null; reason: string | null; operator: string | null }>
}
export function positiveId(value: string): string {
  if (!/^[1-9][0-9]*$/.test(value) || BigInt(value) > 9223372036854775807n)
    throw new Error('编号必须是有效的正整数。')
  return value
}
function date(value: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || !Number.isFinite(Date.parse(value))
    || new Date(value).toISOString().slice(0, 10) !== value) throw new Error('请输入有效日期。')
}
export const seatOperationsApi = {
  statistics(from: string, to: string, roomId: string) {
    date(from); date(to)
    if (from >= to) throw new Error('结束日期必须晚于开始日期（结束日不包含在内）。')
    const query = new URLSearchParams({ from, to })
    if (roomId) query.set('roomId', positiveId(roomId))
    return http.get<Statistics>('/api/m1/v1/statistics/rooms?' + query)
  },
  violations(page: number, userId = '') {
    if (!Number.isInteger(page) || page < 0) throw new Error('分页参数无效。')
    const query = new URLSearchParams({ page: String(page), size: '20' })
    if (userId) query.set('userId', positiveId(userId))
    return http.get<ViolationPage>('/api/m1/v1/violations?' + query)
  },
  restriction(userId = '') {
    return http.get<RestrictionView>('/api/m1/v1/violations/restriction'
      + (userId ? '?' + new URLSearchParams({ userId: positiveId(userId) }) : ''))
  },
  releaseRestriction(userId: string, triggerViolationId: number, reason: string, key: string) {
    return http.post<{ userId: number; releasedAt: string }>(
      `/api/m1/v1/violations/restrictions/${positiveId(userId)}:release`,
      { triggerViolationId, reason }, { idempotencyKey: key })
  },
  history(seatId: string, from: string, to: string) {
    const query = new URLSearchParams()
    if (Boolean(from) !== Boolean(to)) throw new Error('追溯开始与结束时间必须成对填写。')
    if (from) {
      const offset = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/
      if (!offset.test(from) || !offset.test(to) || !Number.isFinite(Date.parse(from))
        || !Number.isFinite(Date.parse(to)) || Date.parse(from) >= Date.parse(to))
        throw new Error('请输入带时区的有效时间，结束时间须晚于开始时间。')
      query.set('from', from); query.set('to', to)
    }
    return http.get<StateHistory>(`/api/m1/v1/seat-states/${positiveId(seatId)}/history${from ? '?' + query : ''}`)
  },
}
export function describeSeatError(failure: unknown): string {
  if (failure instanceof ApiError) return `${failure.message}（${failure.code}${failure.traceId ? ' · ' + failure.traceId : ''}）`
  return failure instanceof Error ? failure.message : '查询失败，请重试。'
}
export function campusTime(value: string): string {
  return new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' }).format(new Date(value))
}
export const violationReason = (reason: string) => reason === 'CHECKIN_TIMEOUT' ? '未在规定时间内签到' : reason
export const rate = (value: number | null, percent = false) =>
  value === null ? '无可用分母' : percent ? `${(value * 100).toFixed(2)}%` : String(value)
