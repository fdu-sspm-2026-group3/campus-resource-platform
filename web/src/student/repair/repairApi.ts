/**
 * 学生报修页的契约镜像与调用封装
 *
 * Owner: G3（P6）｜ 契约 contracts/m3-ticket.v1.yaml
 *
 * ★ 类型是契约 components.schemas 的手写镜像。契约变更时必须同步，
 *   否则前端会拿错误的字段名访问后端，表现为"页面空白"而不是报错。
 */
import { ApiError } from '@/shared/api/http'

/** 契约 components.schemas.FaultCategory */
export type FaultCategory =
  | 'AIR_CONDITIONER'
  | 'LIGHTING'
  | 'PROJECTOR'
  | 'NETWORK'
  | 'PLUMBING'
  | 'FURNITURE'
  | 'CLEANING'
  | 'OTHER'

export const categoryLabels: Record<FaultCategory, string> = {
  AIR_CONDITIONER: '空调',
  LIGHTING: '照明',
  PROJECTOR: '投影设备',
  NETWORK: '网络',
  PLUMBING: '水暖',
  FURNITURE: '家具',
  CLEANING: '清洁',
  OTHER: '其他',
}

/** 契约 components.schemas.ReportTicketRequest */
export interface ReportTicketRequest {
  roomId: number
  seatId?: number
  category: FaultCategory
  description: string
  images?: string[]
  contactPhone: string
}

/** 契约 components.schemas.TicketCreatedResponse */
export interface TicketCreatedResponse {
  ticketId: number
  ticketNo: string
  status: string
  roomId: number
  seatId?: number | null
  category: FaultCategory
  createdAt: string
  alreadyProcessed: boolean
}

/** 契约 components.schemas.TicketStatus 的展示用子集（学生只需看到初始态与终态） */
export const statusLabels: Record<string, string> = {
  REPORTED: '已上报',
  DISPATCHED: '已派单',
  IN_REPAIR: '维修中',
  COMPLETED: '待验收',
  ACCEPTED: '已完成',
  CANCELLED: '已取消',
}

/** d-space 契约 components.schemas.Room 的最小投影（报修只需选教室） */
export interface RoomOption {
  roomId: number
  name: string
  location: string
  active: boolean
}

/** d-space 契约 components.schemas.Seat 的最小投影（报修只需选座位） */
export interface SeatOption {
  seatId: number
  seatNo: string
  active: boolean
}

/** 把任意异常转成可读文案；ApiError 优先取后端 message（契约 R-13：不含堆栈）。 */
export function describe(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code === 'IDEMPOTENCY_KEY_REQUIRED') {
      return '页面配置错误：写操作缺少幂等键，请刷新后重试。'
    }
    if (error.status === 401) {
      return '登录已过期，请重新登录。'
    }
    return error.message || `请求失败（HTTP ${error.status}，${error.code}）`
  }
  if (error instanceof Error) {
    return error.message
  }
  return '请求失败，请稍后重试。'
}

/** 生成一次性幂等键：一个用户意图一个键，成功后丢弃（docs/02 §1.3）。 */
export function requestKey(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) {
    return crypto.randomUUID()
  }
  return `req-${Date.now()}-${Math.random().toString(16).slice(2)}`
}
