import { newRequestKey } from '@/shared/api/request-key'
export interface DailyCode { roomId: number; date: string; code: string; expiresAt: string }
export class DeviceFailure extends Error {
  constructor(readonly status: number) {
    super(status === 401 || status === 403 ? '设备凭证无效或未绑定此教室，请重新输入。'
      : '日码暂不可用，请检查设备网络后重试。')
  }
}
export async function fetchDailyCode(room: string, bearer: string, signal: AbortSignal): Promise<DailyCode> {
  const base = (import.meta.env.VITE_API_BASE ?? '').replace(/\/$/, '')
  let response: Response
  try {
    response = await fetch(`${base}/api/m1/v1/rooms/${room}/checkin-code`, {
      method: 'GET', headers: { Authorization: `Bearer ${bearer}`, 'X-Request-Id': newRequestKey() },
      credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer', signal,
    })
  } catch { throw new DeviceFailure(0) }
  // Device responses and raw exceptions can contain reflected secrets; never surface them.
  if (!response.ok) throw new DeviceFailure(response.status)
  try { return await response.json() as DailyCode } catch { throw new DeviceFailure(0) }
}
