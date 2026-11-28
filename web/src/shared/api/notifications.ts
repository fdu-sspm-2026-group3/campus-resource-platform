import { http, ApiError } from './http'

export type NotifyChannel = 'LOG' | 'EMAIL'
export interface InboxMessage {
  messageId: string
  subject: string
  body: string
  status: 'SENT' | 'FAILED'
  channel: string
  createdAt: string
  readAt?: string
  businessTarget?: { kind: 'reservation' | 'room-booking' | 'ticket'; id: number }
}
export function notificationPath(target: InboxMessage['businessTarget'], permissions: readonly string[] = []): string | null {
  if (!target || !Number.isSafeInteger(target.id) || target.id < 1) return null
  const routes = { reservation: '/student/booking?reservationId=',
    'room-booking': permissions.some(p => ['ROOM_BOOKING_APPROVE', 'IDENTITY_MANAGE'].includes(p))
      ? '/admin/room?bookingId=' : '/student/room-booking?bookingId=',
    ticket: permissions.includes('TICKET_MANAGE') ? '/admin/ticket?ticketId=' : '/student/repair?ticketId=' }
  const prefix = routes[target.kind]
  return prefix ? prefix + target.id : null
}
export interface InboxPage {
  items: InboxMessage[]
  total: number
  unreadCount: number
  page: number
  size: number
}
export interface ChannelInfo { channel: string; enabled: boolean; priority: number }
const base = '/api/d/notify/v1'
export const notificationsApi = {
  inbox: (page: number, unreadOnly: boolean) =>
    http.get<InboxPage>(`${base}/inbox?${new URLSearchParams({ page: String(page), size: '20', unreadOnly: String(unreadOnly) })}`),
  read: (messageId: string, key: string) =>
    http.put<{ messageId: string; readAt: string }>(`${base}/inbox/${encodeURIComponent(messageId)}/read`,
      undefined, { idempotencyKey: key }),
  preferences: () => http.get<{ channels: NotifyChannel[] }>(`${base}/preferences`),
  savePreferences: (channels: NotifyChannel[], key: string) =>
    http.put<{ channels: NotifyChannel[] }>(`${base}/preferences`, { channels }, { idempotencyKey: key }),
  channels: () => http.get<ChannelInfo[]>(`${base}/channels`),
  deliveryAddress: () => http.get<{ email: string | null }>(`${base}/delivery-address`),
  saveDeliveryAddress: (email: string | null, key: string) =>
    http.put<{ email: string | null }>(`${base}/delivery-address`, { email }, { idempotencyKey: key }),
}
export function describeNotificationError(error: unknown): string {
  return error instanceof ApiError ? error.message : '通知请求失败，请稍后重试。'
}
