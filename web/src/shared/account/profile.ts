import { computed, reactive, ref, watch } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { createIntent } from '@/admin/identity/intent'
export interface Preferences {
  defaultWorkspace: string; preferredRoomId: number | null; powerSocketType: string; favoriteRoomIds: number[]
}
export interface OwnProfile {
  id: number; username: string; displayName: string; departmentId: number | null
  departmentName: string | null; departmentStatus: string; phone: string | null; email: string | null
  contactsVerified: boolean; avatar: string | null; preferences: Preferences; version: number; updatedAt: string | null
}
export const ownProfileCache = ref<OwnProfile | null>(null)
watch([authGeneration, () => identitySession.profile.value?.id], () => { ownProfileCache.value = null }, { flush: 'sync' })
const defaults = (): Preferences => ({ defaultWorkspace: 'personal', preferredRoomId: null, powerSocketType: '', favoriteRoomIds: [] })
export function useOwnProfile() {
  const current = ref<OwnProfile | null>(null), loading = ref(false), busy = ref(false), error = ref(''), notice = ref('')
  const form = reactive({ displayName: '', phone: '', email: '', avatar: null as string | null, preferences: defaults() })
  const intent = createIntent()
  let version = 0, disposed = false, baseline = ''
  const dirty = computed(() => JSON.stringify(form) !== baseline && current.value !== null)
  const snapshot = () => `${authGeneration.value}:${identitySession.profile.value?.id ?? ''}`
  function reset(value: OwnProfile | null) {
    current.value = value
    Object.assign(form, { displayName: value?.displayName ?? '', phone: value?.phone ?? '', email: value?.email ?? '',
      avatar: value?.avatar ?? null, preferences: value ? JSON.parse(JSON.stringify(value.preferences)) : defaults() })
    baseline = JSON.stringify(form)
  }
  const stop = watch([authGeneration, () => identitySession.profile.value?.id], (value, old) => {
    if (value[0] === old[0] && value[1] === current.value?.id) return
    version++; reset(null); error.value = ''; notice.value = ''; loading.value = false; busy.value = false
  }, { flush: 'sync' })
  async function load() {
    const run = ++version, actor = snapshot()
    loading.value = true; error.value = ''
    try {
      const value = await http.get<OwnProfile>('/api/d/identity/v1/me/profile')
      if (disposed || run !== version || actor !== snapshot()) return
      reset(value); ownProfileCache.value = value
    } catch (failure) { if (run === version) error.value = failure instanceof ApiError ? failure.message : '个人资料暂不可读，请重试。' }
    finally { if (run === version) loading.value = false }
  }
  async function save(): Promise<boolean> {
    if (busy.value || !current.value) return false
    const run = version, actor = snapshot()
    busy.value = true; error.value = ''; notice.value = ''
    const body = { expectedVersion: current.value.version, displayName: form.displayName.trim(),
      phone: form.phone.trim() || null, email: form.email.trim() || null, avatar: form.avatar,
      preferences: structuredClone(JSON.parse(JSON.stringify(form.preferences))) }
    try {
      const value = await intent.run(body, key => http.put<OwnProfile>('/api/d/identity/v1/me/profile', body, { idempotencyKey: key }))
      if (disposed || run !== version || actor !== snapshot()) return false
      reset(value); ownProfileCache.value = value
      await identitySession.refresh().catch(() => {})
      if (disposed || run !== version) return false
      notice.value = '个人资料已保存。'; return true
    } catch (failure) {
      if (run === version) error.value = failure instanceof ApiError && failure.status === 409
        ? '资料已更新或请求冲突。你的输入已保留，请重新载入最新资料后再修改。'
        : failure instanceof ApiError && failure.status === 0 ? '尚未确认保存结果，输入已保留，请重试。'
          : failure instanceof ApiError ? failure.message : '保存失败，请重试。'
      return false
    } finally { if (run === version) busy.value = false }
  }
  function cancel() { reset(current.value); error.value = ''; notice.value = '' }
  function dispose() { disposed = true; version++; stop() }
  return { current, form, loading, busy, error, notice, dirty, load, save, cancel, dispose }
}
