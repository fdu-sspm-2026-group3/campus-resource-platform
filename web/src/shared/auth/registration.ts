import { computed, reactive, ref } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { createIntent } from '@/admin/identity/intent'
import { passwordError, passwordProgress } from '@/shared/forms/validation'

export interface RegistrationResult { id: number; username: string; displayName: string }
export function useRegistration() {
  const form = reactive({ username: '', displayName: '', password: '', confirmPassword: '' })
  const busy = ref(false), error = ref('')
  const submitted = ref(false), touched = reactive<Record<string, boolean>>({})
  const validation = computed(() => {
    const issues: Record<string, string> = {}
    if (!form.displayName.trim() || [...form.displayName.trim()].length > 128) issues.displayName = '请填写显示名称，最多128个字符。'
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{2,63}$/.test(form.username.trim()))
      issues.username = '账号需为3–64位字母、数字、下划线或连字符，首位为字母或数字。'
    if (passwordError(form.password)) issues.password = passwordError(form.password)
    if (!form.confirmPassword || form.password !== form.confirmPassword) issues.confirmPassword = '两次输入的密码不一致。'
    return issues
  })
  const fieldErrors = computed(() => Object.fromEntries(Object.entries(validation.value)
    .filter(([field]) => submitted.value || touched[field])))
  const passwordHint = computed(() => passwordProgress(form.password))
  const intent = createIntent()
  async function submit(): Promise<RegistrationResult | null> {
    if (busy.value) return null
    error.value = ''
    submitted.value = true
    if (Object.keys(validation.value).length) { error.value = Object.values(validation.value).join(' '); return null }
    busy.value = true
    try {
      const body = { username: form.username.trim(), displayName: form.displayName.trim(), password: form.password }
      const result = await intent.run(body, key =>
        http.post<RegistrationResult>('/api/d/identity/v1/auth/register', body, { idempotencyKey: key, anonymous: true }))
      form.password = ''; form.confirmPassword = ''
      return result
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 'USERNAME_UNAVAILABLE') error.value = '这个账号已不可用，请换一个账号。'
      else if (failure instanceof ApiError && failure.status === 429) error.value = '注册请求过于频繁，请稍后再试。'
      else if (failure instanceof ApiError && failure.status === 0) error.value = '暂未确认注册结果，请保留资料并重试。'
      else error.value = failure instanceof ApiError ? failure.message : '暂时无法注册，请稍后重试。'
      return null
    } finally { busy.value = false }
  }
  return { form, busy, error, submit, fieldErrors, passwordHint, touched }
}
