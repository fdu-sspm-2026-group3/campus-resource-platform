import { ApiError } from '@/shared/api/http'
export interface Booking {
  bookingId: number
  roomId: number
  applicantId: number
  date: string
  timeFrom: string
  timeTo: string
  purpose: string
  expectedAttendees: number
  status: string
  currentLevel?: number | null
  approvalChain: { level: number; approverId: number; status: string }[]
  syncStatus: 'NOT_REQUIRED' | 'PENDING' | 'SYNCED' | 'DEAD'
}
export interface BookingPage { items: Booking[]; total: number; page: number; pageSize: number }
export interface TimelineRecord {
  id: number; action: string; actorId?: number | null; level?: number | null
  opinion?: string; occurredAt: string
}
export interface SyncPending {
  code: 'DOWNSTREAM_SYNC_PENDING'; message: string
  details: { bookingId: number; status: string; syncStatus: 'PENDING' }
}
export const root = '/api/m2/v1'
export const PAGE_SIZE = 20
export const pending = (booking: Booking) => booking.status.startsWith('PENDING_L')
export function statusLabel(status: string): string {
  if (status.startsWith('PENDING_L')) return `待第 ${status.slice(9)} 级审批`
  return ({ APPROVED: '已通过', REJECTED: '已驳回', CANCELLED: '已撤销', EXPIRED: '已过期' } as Record<string, string>)[status] ?? status
}
export const syncLabels = { NOT_REQUIRED: '尚无需占用', PENDING: '待同步占用', SYNCED: '占用已同步', DEAD: '同步失败，需管理员处理' }
export function describe(failure: unknown): string {
  if (failure instanceof ApiError && failure.status === 401) return '登录已过期，请重新登录。'
  return failure instanceof Error ? failure.message : '操作失败，请重试。'
}
export function campusTime(value: string): string {
  return new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' }).format(new Date(value))
}
