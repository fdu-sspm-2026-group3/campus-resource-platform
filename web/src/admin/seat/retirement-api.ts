import { http } from '@/shared/api/http'
const SEAT_RETIREMENT_PATH = '/api/d/space/v2/seats'

export const retireSeat = (seatId: number, key: string) =>
  http.del<void>(`${SEAT_RETIREMENT_PATH}/${seatId}`, { idempotencyKey: key })
