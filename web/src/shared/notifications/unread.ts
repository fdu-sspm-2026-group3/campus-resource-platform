import { ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { http } from '@/shared/api/http'
import { notificationRevision } from './changed'
export function useUnreadNotifications() {
  const count = ref<number | null>(null), unavailable = ref(false)
  let alive = true, revision = 0
  const actor = () => identitySession.profile.value?.id
  const stop = watch(actor, () => { revision++; count.value = null; unavailable.value = false }, { flush: 'sync' })
  async function refresh() {
    const user = actor(), run = ++revision
    if (!alive || !user) return
    try {
      const result = await http.get<{ unreadCount: number }>('/api/d/notify/v1/inbox?page=0&size=1')
      if (!alive || run !== revision || actor() !== user) return
      if (!Number.isSafeInteger(result.unreadCount) || result.unreadCount < 0) throw new Error('未读数无效')
      count.value = result.unreadCount; unavailable.value = false
    } catch {
      if (alive && run === revision && actor() === user) unavailable.value = true
    }
  }
  const stopChanged = watch(notificationRevision, () => void refresh())
  return { count, unavailable, refresh, dispose() { alive = false; revision++; stop(); stopChanged() } }
}
