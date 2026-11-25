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
  approvalChain: ApprovalNode[]
  cancellationChain?: ApprovalNode[]
  ruleVersion?: number
  syncStatus: 'NOT_REQUIRED' | 'PENDING' | 'SYNCED' | 'DEAD'
}
export interface ApprovalNode {
  level: number; approverId: number; assignedApproverId?: number; status: string
  timeoutMinutes?: number; deadlineAt?: string | null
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
export const root = '/api/m2/v2'
export const PAGE_SIZE = 20
export const pending = (booking: Booking) => booking.status.startsWith('PENDING_L') || booking.status.startsWith('CANCEL_PENDING_L')
export const cancellable = (booking: Booking) => booking.status.startsWith('PENDING_L') || booking.status === 'APPROVED'
export const currentChain = (booking: Booking) => booking.status.startsWith('CANCEL_PENDING_L')
  ? booking.cancellationChain ?? [] : booking.approvalChain
export const statuses = [...Array.from({ length: 8 }, (_, i) => `PENDING_L${i + 1}`),
  ...Array.from({ length: 8 }, (_, i) => `CANCEL_PENDING_L${i + 1}`), 'APPROVAL_PENDING_SYNC', 'APPROVED', 'REJECTED', 'CANCELLED', 'EXPIRED']
export function statusLabel(status: string): string {
  if (status.startsWith('PENDING_L')) return `待第 ${status.slice(9)} 级审批`
  if (status.startsWith('CANCEL_PENDING_L')) return `撤销申请待第 ${status.slice(16)} 级审批`
  return ({ APPROVAL_PENDING_SYNC: '终审已通过，待确认占用', APPROVED: '已通过', REJECTED: '已驳回', CANCELLED: '已撤销', EXPIRED: '已过期' } as Record<string, string>)[status] ?? status
}
export const syncLabels = { NOT_REQUIRED: '尚无需资源同步', PENDING: '资源待同步', SYNCED: '资源同步已确认', DEAD: '同步失败，需管理员处理' }
export function describe(failure: unknown): string {
  if (failure instanceof ApiError && failure.status === 401) return '登录已过期，请重新登录。'
  return failure instanceof Error ? failure.message : '操作失败，请重试。'
}
export function campusTime(value: string): string {
  return new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' }).format(new Date(value))
}
