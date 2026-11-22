/**
 * 通知中心共享类型与格式化工具
 *
 * Owner: G3（P6）
 * 契约：contracts/d-notify.v1.yaml
 *
 * ★ 这些类型是契约 components.schemas 的手写镜像。契约变更时这里必须同步，
 *   否则前端会拿错误的字段名去访问后端，表现为"页面空白"而不是报错。
 */
import { ApiError } from '@/shared/api/http'

export type Channel = 'AUTO' | 'LOG' | 'EMAIL' | 'WECHAT'
export type MessageStatus = 'SCHEDULED' | 'SENT' | 'FAILED' | 'CANCELLED'

/** 契约 components.schemas.Message */
export interface Message {
  messageId: string
  bizKey: string
  templateCode: string
  channel: Channel
  status: MessageStatus
  subject?: string
  body?: string
  scheduledAt?: string
  sentAt?: string
  attemptCount: number
  nextRetryAt?: string | null
  lastError?: string
  createdAt: string
  updatedAt: string
}

/** 契约 components.schemas.MessagePage */
export interface MessagePage {
  items: Message[]
  total: number
  page: number
  size: number
}

/** 契约 components.schemas.Template */
export interface Template {
  code: string
  name: string
  subject: string
  body: string
  variables: string[]
  enabled: boolean
  createdAt?: string
  updatedAt?: string
}

/** 契约 components.schemas.ChannelInfo */
export interface ChannelInfo {
  channel: Channel
  enabled: boolean
  priority: number
}

/**
 * 把统一错误结构转成一句人能读的话。
 *
 * 不吞掉 code 与 details：管理端排查"为什么发不出去"时，
 * TEMPLATE_VARIABLE_MISSING 附带的 missing 清单比一句"请求失败"有用得多。
 */
export function describe(e: unknown): string {
  if (e instanceof ApiError) {
    const details = e.details && Object.keys(e.details).length ? ` ${JSON.stringify(e.details)}` : ''
    return `${e.code}（HTTP ${e.status}）：${e.message}${details}`
  }
  return e instanceof Error ? e.message : String(e)
}

export function formatTime(value?: string | null): string {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return d.toLocaleString('zh-CN', { hour12: false })
}

export function statusClass(status: MessageStatus): string {
  switch (status) {
    case 'SENT':
      return 'pill pill--ok'
    case 'FAILED':
      return 'pill pill--bad'
    case 'SCHEDULED':
      return 'pill pill--wait'
    default:
      return 'pill'
  }
}

/** 变量输入框：逗号（中英文）或空白分隔 */
export function parseVariables(raw: string): string[] {
  return raw
    .split(/[,，\s]+/)
    .map((v) => v.trim())
    .filter(Boolean)
}
