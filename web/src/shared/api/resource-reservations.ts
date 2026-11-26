import { http } from './http'
import { positiveId } from './seat-operations'

export const reservationStatuses = ['RESERVED', 'CHECKED_IN', 'COMPLETED', 'VIOLATED', 'CANCELLED'] as const
export type ReservationStatus = typeof reservationStatuses[number]
export interface ResourceReservation {
  reservationId: number; roomId: number; seatId: number
  timeFrom: string; timeTo: string; status: ReservationStatus
}
export interface ResourceReservationPage {
  items: ResourceReservation[]; page: number; size: number; total: number
}
export interface ResourceReservationFilter {
  from: string; to: string; roomId: string; seatId: string; status: string
}
const labels: Record<ReservationStatus, string> = {
  RESERVED: '已预约', CHECKED_IN: '已签到', COMPLETED: '已完成', VIOLATED: '已违约', CANCELLED: '已取消',
}
export const reservationStatusLabel = (status: ReservationStatus) => labels[status]

function date(value: string): number {
  const instant = Date.parse(value)
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || !Number.isFinite(instant)
      || new Date(instant).toISOString().slice(0, 10) !== value)
    throw new Error('请输入有效的上海日期。')
  return instant
}
export async function resourceReservations(filter: ResourceReservationFilter, page: number): Promise<ResourceReservationPage> {
  const days = (date(filter.to) - date(filter.from)) / 86400000
  if (days <= 0 || days > 31) throw new Error('结束日期须晚于开始日期，范围最多31天（结束日不含）。')
  if (!Number.isSafeInteger(page) || page < 0 || page > 2147483647) throw new Error('分页参数无效。')
  if (filter.status && !reservationStatuses.includes(filter.status as ReservationStatus))
    throw new Error('预约状态无效。')
  const query = new URLSearchParams({ from: filter.from, to: filter.to })
  if (filter.roomId) query.set('roomId', positiveId(filter.roomId))
  if (filter.seatId) query.set('seatId', positiveId(filter.seatId))
  if (filter.status) query.set('status', filter.status)
  query.set('page', String(page)); query.set('size', '20')
  return http.get<ResourceReservationPage>('/api/m1/v1/operations/reservations?' + query)
}
