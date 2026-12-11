import { identitySession } from '@/shared/auth/session'
import { mayVisit } from '@/shared/auth/policy'

const historyPath = '/admin/operations/history'

export function traceId(value: unknown): string {
  const id = typeof value === 'number' ? String(value) : value
  return typeof id === 'string' && /^[1-9]\d{0,15}$/.test(id) && Number.isSafeInteger(Number(id)) ? id : ''
}

function permitted(path: string) {
  const profile = identitySession.profile.value
  return profile !== null && mayVisit(profile, path)
}

export function resourceTracePath(roomId: number, seatId?: number | null): string | null {
  const room = traceId(roomId), seat = traceId(seatId)
  if (!room || !permitted(historyPath)) return null
  return `${historyPath}?roomId=${room}${seat ? `&seatId=${seat}` : ''}`
}

export function sourceRecordPath(source: string, ref: string | null): string | null {
  const id = traceId(ref)
  if (!id) return null
  if (source === 'M2_APPROVAL' && permitted('/admin/room')) return `/admin/room?bookingId=${id}`
  if (source === 'M3_MAINTENANCE' && permitted('/admin/ticket')) return `/admin/ticket?ticketId=${id}`
  return null
}

function deliveryPath(key: string) {
  return permitted('/admin/notify') ? `/admin/notify?${new URLSearchParams({ bizKey: key })}` : null
}

export function approvalDeliveryPath(recordId: number, applicantId: number) {
  const record = traceId(recordId), applicant = traceId(applicantId)
  return record && applicant ? deliveryPath(`m2-room:record:${record}:user:${applicant}`) : null
}

export function ticketDeliveryPath(ticketId: number, kind: 'dispatched' | 'accepted') {
  const id = traceId(ticketId)
  return id ? deliveryPath(`M3_NOTIFY:${id}:${kind}`) : null
}

export function maintenanceDeliveryPath(reservationId: number) {
  const id = traceId(reservationId)
  return id ? deliveryPath(`m1:reservation:${id}:maintenance-cancelled`) : null
}
