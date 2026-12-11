import { ref } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { createIntent } from './intent'
import type { DirectoryEntry, Page } from './types'
export const ROOT = '/api/d/identity/v1'
export function describe(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code === 'BAD_CREDENTIALS') return '账号或密码不正确。'
    if (error.status === 401) return '登录已过期，请重新登录。'
    return error.message + (error.traceId ? '（查询编号：' + error.traceId + '）' : '')
  }
  return error instanceof Error ? error.message : '操作失败，请重试。'
}
export function useAction() {
  const busy = ref(false), error = ref(''), note = ref('')
  const intent = createIntent()
  return {
    busy, error, note,
    open() { intent.reset(); error.value = ''; note.value = '' },
    async run<T>(body: unknown, operation: (key: string) => Promise<T>): Promise<T | null> {
      if (busy.value) return null
      busy.value = true; error.value = ''; note.value = ''
      try {
        const result = await intent.run(body, operation)
        note.value = '操作成功'
        return result
      } catch (failure) { error.value = describe(failure); return null }
      finally { busy.value = false }
    },
  }
}
export async function directories(kind: string): Promise<DirectoryEntry[]> {
  const result: DirectoryEntry[] = []
  for (let page = 0; ; page++) {
    const next = await http.get<Page<DirectoryEntry>>(ROOT + '/admin/' + kind + '?size=100&page=' + page)
    result.push(...next.items)
    if (!next.items.length || result.length >= next.total) return result
  }
}
export const permissionName: Record<string, string> = {
  IDENTITY_MANAGE: '维护用户与授权', IDENTITY_AUTHORIZE_ANY: '查询其他用户权限',
  AUDIT_SUBMIT: '服务审计上报', AUDIT_READ: '查看操作审计', NOTIFY_ADMIN: '维护通知模板',
  SEAT_BOOK: '预约自习座位', SEAT_STATE_HISTORY_READ: '座位状态追溯',
  SEAT_VIOLATION_READ_ALL: '查询全校座位违约', SEAT_VIOLATION_RELEASE: '提前解除座位预约限制',
  ROOM_BOOKING_SUBMIT: '申请整教室',
  ROOM_BOOKING_APPROVE: '审批整教室', FACILITY_ADMIN: '物业管理', SPACE_ADMIN: '维护教室与座位',
  SYSTEM_CONFIG_WRITE: '修改系统参数', STATISTICS_READ: '查看运营统计',
}
export function query(values: Record<string, string | number | undefined>): string {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(values)) if (value !== '' && value !== undefined) params.set(key, String(value))
  return '?' + params.toString()
}
