/**
 * 统一 HTTP 客户端
 *
 * ★ 本文件属全组共同维护（docs/03 B-05），变更需三组中任意 2 人 approve。
 *
 * 约定（docs/02 §1.2 / §1.3 / §1.4）：
 *   - 请求头必带 X-Request-Id
 *   - 写操作必带 Idempotency-Key（AGENTS.md R-12）
 *   - 错误响应统一结构 { code, message, traceId, details }
 */

export interface ApiErrorBody {
  code: string
  message: string
  traceId?: string
  details?: Record<string, unknown>
}

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly traceId?: string
  readonly details?: Record<string, unknown>

  constructor(status: number, body: ApiErrorBody) {
    super(body.message || `请求失败（HTTP ${status}）`)
    this.name = 'ApiError'
    this.status = status
    this.code = body.code || 'UNKNOWN'
    this.traceId = body.traceId
    this.details = body.details
  }
}

const API_BASE = import.meta.env.VITE_API_BASE ?? ''

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) {
    return crypto.randomUUID()
  }
  return `req-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: unknown
  /** 写操作必须提供（AGENTS.md R-12）；相同键重复提交不会产生第二条副作用 */
  idempotencyKey?: string
  headers?: Record<string, string>
  signal?: AbortSignal
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { method = 'GET', body, idempotencyKey, headers = {}, signal } = options

  const isWrite = method !== 'GET'

  const finalHeaders: Record<string, string> = {
    'X-Request-Id': newRequestId(),
    ...headers,
  }

  if (body !== undefined) {
    finalHeaders['Content-Type'] = 'application/json; charset=utf-8'
  }

  if (isWrite && idempotencyKey) {
    finalHeaders['Idempotency-Key'] = idempotencyKey
  }

  const token = localStorage.getItem('csp.token')
  if (token) {
    finalHeaders['Authorization'] = `Bearer ${token}`
  }

  const response = await fetch(`${API_BASE}${path}`, {
    method,
    headers: finalHeaders,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal,
  })

  if (response.status === 204) {
    return undefined as T
  }

  const text = await response.text()
  const payload = text ? (JSON.parse(text) as unknown) : undefined

  if (!response.ok) {
    const errBody = (payload ?? {}) as ApiErrorBody
    throw new ApiError(response.status, {
      code: errBody.code ?? 'UNKNOWN',
      message: errBody.message ?? `请求失败（HTTP ${response.status}）`,
      traceId: errBody.traceId,
      details: errBody.details,
    })
  }

  return payload as T
}

export const http = {
  get: <T>(path: string, options?: Omit<RequestOptions, 'method' | 'body'>) =>
    request<T>(path, { ...options, method: 'GET' }),

  post: <T>(path: string, body?: unknown, options?: Omit<RequestOptions, 'method' | 'body'>) =>
    request<T>(path, { ...options, method: 'POST', body }),

  put: <T>(path: string, body?: unknown, options?: Omit<RequestOptions, 'method' | 'body'>) =>
    request<T>(path, { ...options, method: 'PUT', body }),

  del: <T>(path: string, options?: Omit<RequestOptions, 'method' | 'body'>) =>
    request<T>(path, { ...options, method: 'DELETE' }),
}
