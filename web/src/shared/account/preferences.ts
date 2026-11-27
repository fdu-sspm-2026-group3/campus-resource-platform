import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { ownProfileCache, type OwnProfile } from './profile'
export async function loadOwnPreferences(): Promise<OwnProfile | null> {
  const actor = identitySession.profile.value?.id, generation = authGeneration.value
  if (!actor) return null
  if (ownProfileCache.value?.id === actor) return ownProfileCache.value
  try {
    const value = await http.get<OwnProfile>('/api/d/identity/v1/me/profile')
    if (actor !== identitySession.profile.value?.id || generation !== authGeneration.value || value.id !== actor) return null
    ownProfileCache.value = value
    return value
  } catch { return null }
}
export async function favoriteRoom(roomId: number): Promise<boolean> {
  const value = await loadOwnPreferences()
  if (!value) throw new Error('个人偏好暂不可读，请重试。')
  const favorites = [...value.preferences.favoriteRoomIds]
  const index = favorites.indexOf(roomId)
  if (index >= 0) favorites.splice(index, 1)
  else {
    if (favorites.length >= 20) throw new Error('最多收藏20间教室，请先移除一个收藏。')
    favorites.push(roomId)
  }
  const actor = value.id, generation = authGeneration.value
  const { newRequestKey } = await import('@/shared/api/request-key')
  const response = await http.put<OwnProfile>('/api/d/identity/v1/me/profile', {
    expectedVersion: value.version, displayName: value.displayName, phone: value.phone, email: value.email,
    avatar: value.avatar, preferences: { ...value.preferences, favoriteRoomIds: favorites },
  }, { idempotencyKey: newRequestKey() })
  if (actor !== identitySession.profile.value?.id || generation !== authGeneration.value) return false
  ownProfileCache.value = response
  return favorites.includes(roomId)
}
