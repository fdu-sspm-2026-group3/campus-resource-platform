import { http } from './http'
export type SocketType = 'FIXED' | 'RAIL' | 'NONE'
export interface ManagedRoom {
  roomId: number
  name: string
  location: string
  departmentId: number | null
  capacity: number
  floor: number | null
  visibility: 'CAMPUS' | 'DEPARTMENT'
  active: boolean
  roomType?: string
}
export interface ManagedSeat {
  seatId: number
  roomId: number
  seatNo: string | null
  legacySeatNo: string
  powerSocketType: SocketType
  active: boolean
}
export interface Window { from: string; to: string }
export interface WeeklyRule { dayOfWeek: number; windows: Window[] }
export interface ExceptionRule { date: string; reason: string; windows: Window[] }
export interface OpeningRules {
  weeklyOpenWindows: WeeklyRule[]
  openWindowExceptions: ExceptionRule[]
}
export type RoomInput = Omit<ManagedRoom, 'roomId' | 'active'> & OpeningRules
export interface SeatInput { seatNo: string; powerSocketType: SocketType; active: boolean }
const base = '/api/d/space/v2'
export const spaceAdmin = {
  rooms: () => http.get<ManagedRoom[]>(`${base}/rooms`),
  room: (id: number) => http.get<ManagedRoom>(`${base}/rooms/${id}`),
  rules: (id: number) => http.get<OpeningRules>(`${base}/rooms/${id}/opening-rules`),
  seats: (id: number) => http.get<ManagedSeat[]>(`${base}/rooms/${id}/seats`),
  create: (body: RoomInput, key: string) => http.post<ManagedRoom>(`${base}/rooms`, body, { idempotencyKey: key }),
  update: (id: number, body: RoomInput, key: string) => http.put<ManagedRoom>(`${base}/rooms/${id}`, body, { idempotencyKey: key }),
  remove: (id: number, key: string) => http.del<void>(`${base}/rooms/${id}`, { idempotencyKey: key }),
  active: (id: number, body: { active: boolean; reason: string }, key: string) =>
    http.put<ManagedRoom>(`${base}/rooms/${id}/availability`, body, { idempotencyKey: key }),
  batch: (room: number, seats: Omit<SeatInput, 'active'>[], key: string) =>
    http.post<ManagedSeat[]>(`${base}/rooms/${room}/seats:batch`, { seats }, { idempotencyKey: key }),
  updateSeat: (id: number, body: SeatInput, key: string) =>
    http.put<ManagedSeat>(`${base}/seats/${id}`, body, { idempotencyKey: key }),
}
