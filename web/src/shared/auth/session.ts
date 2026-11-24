import { shallowRef } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import type { IdentityProfile } from '@/admin/identity/types'
const profile = shallowRef<IdentityProfile | null>(null)
function clear() {
  localStorage.removeItem('csp.token')
  profile.value = null
}
async function refresh(throwAuth = false): Promise<IdentityProfile | null> {
  if (!localStorage.getItem('csp.token')) { profile.value = null; return null }
  try {
    profile.value = await http.get<IdentityProfile>('/api/d/identity/v1/me')
    return profile.value
  } catch (failure) {
    if (failure instanceof ApiError && (failure.status === 401 || failure.status === 403)) {
      clear()
      if (!throwAuth) return null
    }
    throw failure
  }
}
async function login(username: string, password: string, key: string): Promise<IdentityProfile> {
  clear()
  const result = await http.post<{ accessToken: string }>('/api/d/identity/v1/auth/login',
    { username, password, channel: 'WEB' }, { idempotencyKey: key })
  localStorage.setItem('csp.token', result.accessToken)
  const current = await refresh(true)
  if (!current) throw new ApiError(401, { code: 'UNAUTHENTICATED', message: '登录凭证已过期，请重试。' })
  return current
}
export const identitySession = { profile, refresh, login, clear }
