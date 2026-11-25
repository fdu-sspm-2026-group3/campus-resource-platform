import { computed, ref } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { ROOT, useAction } from './ui'
import type { ConfigEntry } from './types'

export interface ConfigInitializeBody { value: number }

const permissionError = () => new ApiError(403, {
  code: 'FORBIDDEN_MISSING_PERMISSION', message: '当前账号没有系统配置修改权限，请刷新当前权限。',
})

function initializationError(failure: unknown): unknown {
  if (!(failure instanceof ApiError)) return failure
  let message = failure.message
  if (failure.status === 409 && failure.code === 'CONFLICT')
    message = '该教室已有配置，请在下方查询并使用“修改”；初始化不会覆盖已有配置。'
  else if (failure.status === 403)
    message = '当前账号没有系统配置修改权限，请刷新当前权限。'
  else if (failure.status === 0)
    message = '暂未确认初始化结果，请保留当前输入并重试；重试不会重复创建配置。'
  return new ApiError(failure.status, { code: failure.code, message, traceId: failure.traceId, details: failure.details })
}

export function useConfigInitialize(permissions: () => readonly string[]) {
  const roomId = ref(''), minutes = ref('60')
  const allowed = computed(() => permissions().includes('SYSTEM_CONFIG_WRITE'))
  const action = useAction()
  async function submit(): Promise<ConfigEntry | null> {
    if (action.busy.value) return null
    action.error.value = ''; action.note.value = ''
    if (!allowed.value) { action.error.value = permissionError().message; return null }
    const room = roomId.value.trim(), duration = minutes.value.trim()
    if (!/^[1-9][0-9]{0,18}$/.test(room) || BigInt(room) > 9223372036854775807n) {
      action.error.value = '请输入空间管理中实际教室的正整数教室 ID（不含前导零）。'
      return null
    }
    const value = Number(duration)
    if (!/^[0-9]+$/.test(duration) || !Number.isInteger(value) || value < 60 || value > 2147483647) {
      action.error.value = '最长预约时间必须是 60 至 2147483647 的整数分钟。'
      return null
    }
    const path = ROOT + '/configs/' + ['m2', 'room', room, 'max-booking-minutes'].join('.') + ':initialize'
    const body: ConfigInitializeBody = { value }
    const result = await action.run({ path, body }, async key => {
      // useAction schedules the operation; recheck live permissions immediately before fetch.
      if (!allowed.value) throw permissionError()
      try { return await http.post<ConfigEntry>(path, body, { idempotencyKey: key }) }
      catch (failure) { throw initializationError(failure) }
    })
    if (result !== null)
      action.note.value = `教室 ${room} 的最长预约时间已初始化为 ${value} 分钟。请同时确认审批链和开放时间已配置。`
    return result
  }
  return { roomId, minutes, allowed, busy: action.busy, error: action.error, note: action.note, submit }
}
