type CalendarBooking = { reservationId: number; roomName: string; seatNo: string; timeFrom: string; timeTo: string; status: string }
const escape = (value: string) => value.replaceAll('\\', '\\\\').replaceAll('\r', '')
  .replaceAll('\n', '\\n').replaceAll(';', '\\;').replaceAll(',', '\\,')
const stamp = (value: string) => {
  const date = new Date(value)
  if (!Number.isFinite(date.getTime())) throw new Error('预约时间无效，无法导出。')
  return date.toISOString().replace(/[-:]/g, '').replace(/\.\d{3}Z$/, 'Z')
}
function fold(line: string): string {
  let bytes = 0, result = ''
  for (const character of line) {
    const size = new TextEncoder().encode(character).length
    if (bytes + size > 73) { result += '\r\n '; bytes = 1 }
    result += character; bytes += size
  }
  return result
}
export function bookingCalendar(booking: CalendarBooking): string {
  if (!Number.isSafeInteger(booking.reservationId) || booking.reservationId < 1
    || Date.parse(booking.timeTo) <= Date.parse(booking.timeFrom)) throw new Error('预约时间无效，无法导出。')
  return ['BEGIN:VCALENDAR', 'VERSION:2', 'PRODID:-//CSP//Campus Booking//ZH', 'CALSCALE:GREGORIAN',
    'BEGIN:VEVENT', `UID:reservation-${booking.reservationId}@csp.local`, `DTSTAMP:${stamp(new Date().toISOString())}`,
    `DTSTART:${stamp(booking.timeFrom)}`, `DTEND:${stamp(booking.timeTo)}`,
    `SUMMARY:${escape(`${booking.roomName} · ${booking.seatNo}`)}`,
    `DESCRIPTION:${escape('校园预约；以系统内当前状态和签到截止时间为准。')}`,
    `STATUS:${booking.status === 'CANCELLED' ? 'CANCELLED' : 'CONFIRMED'}`, 'END:VEVENT', 'END:VCALENDAR',
  ].map(fold).join('\r\n') + '\r\n'
}
export function downloadBooking(booking: CalendarBooking) {
  const url = URL.createObjectURL(new Blob([bookingCalendar(booking)], { type: 'text/calendar;charset=utf-8' }))
  const anchor = document.createElement('a')
  anchor.href = url; anchor.download = `campus-booking-${booking.reservationId}.ics`; anchor.click()
  setTimeout(() => URL.revokeObjectURL(url), 0)
}
