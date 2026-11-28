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

import { newRequestKey } from './request-key'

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
  return newRequestKey()
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: unknown
  /**
   * 写操作**必须**提供（AGENTS.md R-12 / docs/02 §1.3）。
   *
   * ★ 一次用户意图只应生成一个键：在打开表单时 `crypto.randomUUID()` 并 ref 住，
   *   成功后再丢弃。若在点击回调里每次现生成，双击就是两个键、两条记录 ——
   *   服务端的「同键重放返回首次结果」保护将完全失效。
   */
  idempotencyKey?: string
  headers?: Record<string, string>
  signal?: AbortSignal
  /** 超时毫秒数，默认 {@link DEFAULT_TIMEOUT_MS}；传 0 表示不限时 */
  timeoutMs?: number
  /** 公开入口可省略存储中的会话凭证，不影响已有会话。 */
  anonymous?: boolean
}

/** 默认超时：不设会让后端未启动时 `loading` 永远为 true，页面卡死在「加载中…」。 */
export const DEFAULT_TIMEOUT_MS = 10_000

export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const {
    method = 'GET',
    body,
    idempotencyKey,
    headers = {},
    signal,
    timeoutMs = DEFAULT_TIMEOUT_MS,
    anonymous = false,
  } = options

  const isWrite = method !== 'GET'

  // ★ 写操作缺幂等键时必须**快速失败**，不能静默跳过。
  //   契约要求所有写操作必填 Idempotency-Key；静默跳过会让开发者以为
  //   "客户端已经处理好了"，直到联调时吃到 400 INVALID_ARGUMENT。
  if (isWrite && !idempotencyKey) {
    throw new ApiError(0, {
      code: 'IDEMPOTENCY_KEY_REQUIRED',
      message: `写操作必须提供 idempotencyKey（${method} ${path}），见 AGENTS.md R-12`,
    })
  }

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

  const token = anonymous ? null : localStorage.getItem('csp.token')
  if (token) {
    finalHeaders['Authorization'] = `Bearer ${token}`
  }

  // 合并调用方的 signal 与超时 signal；AbortSignal.any 在较老的浏览器缺失时降级为仅超时
  let effectiveSignal = signal
  if (timeoutMs > 0) {
    const timeoutSignal = AbortSignal.timeout(timeoutMs)
    effectiveSignal =
      signal && 'any' in AbortSignal ? AbortSignal.any([signal, timeoutSignal]) : timeoutSignal
  }

  let response: Response
  try {
    response = await fetch(`${API_BASE}${path}`, {
      method,
      headers: finalHeaders,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: effectiveSignal,
    })
  } catch (e) {
    // 超时 / 主动中断统一转成 ApiError，便于页面用 describe() 展示
    const aborted = e instanceof DOMException && e.name === 'TimeoutError'
    throw new ApiError(0, {
      code: aborted ? 'TIMEOUT' : 'NETWORK_ERROR',
      message: aborted
        ? `请求超时（${timeoutMs}ms）：${method} ${path}`
        : `网络请求失败：${method} ${path}`,
    })
  }

  if (response.status === 204) {
    return undefined as T
  }

  const text = await response.text()
  // 兼容尚未更新的网关或外层代理，不向用户展示HTML和内部上游信息。
  let payload: unknown
  if (text) {
    try {
      payload = JSON.parse(text) as unknown
    } catch {
      const gatewayFailure = [502, 503, 504].includes(response.status)
      throw new ApiError(response.status, {
        code: gatewayFailure ? (response.status === 504 ? 'BACKEND_TIMEOUT' : 'BACKEND_UNAVAILABLE')
          : response.ok ? 'NON_JSON_RESPONSE' : 'NON_JSON_ERROR_BODY',
        message: gatewayFailure
          ? `${response.status === 504 ? '服务响应超时' : '服务暂时不可用'}，请稍后重试。${isWrite ? '若刚执行提交，请先核对记录，重试时保留原操作。' : '可刷新当前页面重新加载。'}`
          : `响应格式异常（HTTP ${response.status}），请刷新页面后重试。`,
        traceId: response.headers.get('X-Request-Id') ?? finalHeaders['X-Request-Id'],
      })
    }
  }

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
