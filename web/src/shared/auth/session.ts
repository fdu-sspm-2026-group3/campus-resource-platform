import { shallowRef, watch } from 'vue'
import { ApiError, http } from '@/shared/api/http'
import { authToken, setAuthToken, syncAuthToken } from './token'
import type { IdentityProfile } from '@/admin/identity/types'
const profile = shallowRef<IdentityProfile | null>(null)
let managedLogin = false
function clear() { setAuthToken(null); profile.value = null }
async function refresh(throwAuth = false): Promise<IdentityProfile | null> {
  const issuedToken = syncAuthToken()
  if (!issuedToken) { profile.value = null; return null }
  try {
    const current = await http.get<IdentityProfile>('/api/d/identity/v1/me')
    if (authToken.value !== issuedToken) return null
    profile.value = current
    return current
  } catch (failure) {
    if (failure instanceof ApiError && (failure.status === 401 || failure.status === 403)) {
      if (authToken.value === issuedToken) clear()
      if (!throwAuth) return null
    }
    throw failure
  }
}
watch(authToken, value => {
  profile.value = null
  if (value && !managedLogin && typeof document !== 'undefined') void refresh().catch(() => {})
}, { flush: 'sync' })
async function login(username: string, password: string, key: string): Promise<IdentityProfile> {
  clear(); managedLogin = true
  try {
    const result = await http.post<{ accessToken: string }>('/api/d/identity/v1/auth/login',
      { username, password, channel: 'WEB' }, { idempotencyKey: key })
    setAuthToken(result.accessToken)
    const current = await refresh(true)
    if (!current) throw new ApiError(401, { code: 'UNAUTHENTICATED', message: '登录凭证已过期，请重试。' })
    return current
  } finally { managedLogin = false }
}
export const identitySession = { profile, refresh, login, clear }
