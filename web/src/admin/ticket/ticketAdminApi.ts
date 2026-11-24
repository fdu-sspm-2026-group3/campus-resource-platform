/**
 * 管理端工单页的契约镜像与调用封装
 *
 * Owner: G3（P5）｜ 契约 contracts/m3-ticket.v1.yaml
 *
 * ★ 类型是契约 components.schemas 的手写镜像，契约变更时必须同步。
 *   与 `student/repair/repairApi.ts` 刻意分开：那个页面的类型是上报用的子集，
 *   这里要的是管理端视角（列表、详情、时间线、待补偿），混在一起会让两边
 *   都带着对方的字段走，最后谁也不知道哪个字段真的被用到了。
 */
import { http, ApiError } from '@/shared/api/http'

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

/** 契约 components.schemas.TicketStatus */
export type TicketStatus =
  | 'REPORTED'
  | 'DISPATCHED'
  | 'IN_REPAIR'
  | 'COMPLETED'
  | 'ACCEPTED'
  | 'CANCELLED'

export const statusLabels: Record<TicketStatus, string> = {
  REPORTED: '已上报',
  DISPATCHED: '已派单',
  IN_REPAIR: '维修中',
  COMPLETED: '待验收',
  ACCEPTED: '已验收',
  CANCELLED: '已取消',
}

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

/** 契约 components.schemas.TicketSummary */
export interface TicketSummary {
  ticketId: number
  ticketNo: string
  status: TicketStatus
  roomId: number
  seatId?: number | null
  category: FaultCategory
  description: string
  createdAt: string
  updatedAt: string
}

/** 契约 components.schemas.TicketPage */
export interface TicketPage {
  items: TicketSummary[]
  page: number
  size: number
  total: number
}

/** 契约 components.schemas.TicketDetail（只列本页用到的字段） */
export interface TicketDetail {
  ticketId: number
  ticketNo: string
  status: TicketStatus
  roomId: number
  seatId?: number | null
  category: FaultCategory
  description: string
  images?: string[]
  reporterId: number
  /** 后端出参已按 R-07 脱敏（138****0000），原始号码不出库 */
  contactPhoneMasked: string
  assigneeId?: number | null
  repairNote?: string | null
  roomBlockActive: boolean
  createdAt: string
  dispatchedAt?: string | null
  startedAt?: string | null
  completedAt?: string | null
  acceptedAt?: string | null
  cancelledAt?: string | null
}

/** 契约 components.schemas.TimelineRecord */
export interface TimelineRecord {
  occurredAt: string
  fromStatus: TicketStatus | null
  toStatus: TicketStatus
  action: string
  source: 'USER' | 'SYSTEM'
  operatorId?: number | null
  note?: string | null
}

/** 契约 components.schemas.TicketTimeline */
export interface TicketTimeline {
  ticketId: number
  ticketNo: string
  currentStatus: TicketStatus
  records: TimelineRecord[]
}

/** 契约 components.schemas.OutboxEntry */
export interface OutboxEntry {
  outboxId: number
  ticketId: number
  ticketNo: string
  action: string
  status: 'PENDING' | 'SENT' | 'DEAD'
  attempts: number
  nextRetryAt?: string | null
  lastError?: string | null
  recipientId?: number | null
  createdAt: string
  sentAt?: string | null
}

/** 契约 components.schemas.OutboxPage */
export interface OutboxPage {
  items: OutboxEntry[]
  total: number
}

/** 契约 components.schemas.DispatchRequest */
export interface DispatchRequest {
  assigneeId: number
  note?: string
  reassign?: boolean
}

export interface TicketQuery {
  status?: TicketStatus[]
  category?: FaultCategory | ''
  page?: number
  size?: number
}

/**
 * 拼查询串。
 *
 * 空数组与空字符串都要**省略**而不是传空值：后端把 `status=` 当成"筛选一个空状态"，
 * 结果是一条都不匹配 —— 页面会看起来像"没有工单"。
 */
function queryString(query: TicketQuery): string {
  const params = new URLSearchParams()
  for (const status of query.status ?? []) {
    params.append('status', status)
  }
  if (query.category) {
    params.set('category', query.category)
  }
  params.set('page', String(query.page ?? 0))
  params.set('size', String(query.size ?? 20))
  return params.toString()
}

export function listTickets(query: TicketQuery): Promise<TicketPage> {
  return http.get<TicketPage>(`/api/m3/v1/tickets?${queryString(query)}`)
}

export function getTicket(ticketId: number): Promise<TicketDetail> {
  return http.get<TicketDetail>(`/api/m3/v1/tickets/${ticketId}`)
}

export function getTimeline(ticketId: number): Promise<TicketTimeline> {
  return http.get<TicketTimeline>(`/api/m3/v1/tickets/${ticketId}/timeline`)
}

export function dispatchTicket(
  ticketId: number,
  body: DispatchRequest,
  idempotencyKey: string,
): Promise<unknown> {
  return http.post<unknown>(`/api/m3/v1/tickets/${ticketId}:dispatch`, body, { idempotencyKey })
}

/**
 * 待补偿列表（REQ-X-007）。
 *
 * 需要 `TICKET_MANAGE`；该权限码尚未在 d-identity 登记，所以现在一定会拿到 403。
 * 页面据此显示"需要管理员权限"而不是空列表 —— 空列表会被误读成"没有待补偿"。
 */
export function listOutbox(status?: string[]): Promise<OutboxPage> {
  const params = new URLSearchParams()
  for (const value of status ?? []) {
    params.append('status', value)
  }
  const suffix = params.toString()
  return http.get<OutboxPage>(`/api/m3/v1/outbox${suffix ? `?${suffix}` : ''}`)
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
    if (error.status === 403) {
      return `${error.message}（需要管理员账号；TICKET_MANAGE 尚未在身份服务登记）`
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

/** 本地时区展示；后端一律回 `+08:00` 偏移，这里统一成 `MM-DD HH:mm`。 */
export function formatTime(value?: string | null): string {
  if (!value) {
    return '—'
  }
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) {
    return value
  }
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}
