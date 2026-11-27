import { ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { newRequestKey } from '@/shared/api/request-key'
import { notificationsApi, describeNotificationError } from '@/shared/api/notifications'
import type { InboxMessage, NotifyChannel, ChannelInfo } from '@/shared/api/notifications'
import { notificationsChanged } from '@/shared/notifications/changed'

export function useNotifications() {
  const items = ref<InboxMessage[]>([])
  const total = ref(0), unreadCount = ref(0), page = ref(0)
  const unreadOnly = ref(false), loading = ref(false), saving = ref(false)
  const channels = ref<NotifyChannel[]>([]), available = ref<ChannelInfo[]>([])
  const error = ref(''), notice = ref(''), preferenceError = ref(''), channelError = ref('')
  const preferencesLoaded = ref(false)
  const reading = ref<string[]>([])
  let generation = 0
  let preferenceIntent: { order: string; key: string } | null = null
  const readKeys = new Map<string, string>()
  let preferenceRequest: string | null = null
  const readRequests = new Map<string, string>()
  const userId = () => identitySession.profile.value?.id
  const clear = () => {
    generation++
    items.value = []; total.value = 0; unreadCount.value = 0; page.value = 0
    channels.value = []; available.value = []; reading.value = []
    loading.value = false; saving.value = false; error.value = ''; notice.value = ''
    preferenceError.value = ''; channelError.value = ''; preferencesLoaded.value = false
    readKeys.clear(); preferenceIntent = null
    readRequests.clear(); preferenceRequest = null
  }
  watch(userId, clear, { flush: 'sync' })
  async function load() {
    const user = userId(), run = ++generation
    items.value = []; total.value = 0; unreadCount.value = 0; error.value = ''
    preferenceError.value = ''; channelError.value = ''
    if (!user) { loading.value = false; return }
    loading.value = true
    try {
      const result = await notificationsApi.inbox(page.value, unreadOnly.value)
      if (run !== generation || userId() !== user) return
      items.value = result.items; total.value = result.total; unreadCount.value = result.unreadCount
    } catch (failure) {
      if (run !== generation || userId() !== user) return
      items.value = []; total.value = 0; unreadCount.value = 0
      error.value = describeNotificationError(failure)
    } finally { if (run === generation) loading.value = false }
    if (run !== generation || userId() !== user) return
    // 辅助信息独立降级，偏好故障不能抹掉成功取得的业务通知。
    const [preferences, config] = await Promise.allSettled([
      notificationsApi.preferences(), notificationsApi.channels(),
    ])
    if (run !== generation || userId() !== user) return
    if (preferences.status === 'fulfilled') {
      channels.value = preferences.value.channels; preferencesLoaded.value = true
    } else { preferenceError.value = describeNotificationError(preferences.reason); preferencesLoaded.value = false }
    if (config.status === 'fulfilled') available.value = config.value
    else { channelError.value = describeNotificationError(config.reason); available.value = [] }
  }
  async function read(item: InboxMessage) {
    const user = userId()
    if (!user || item.readAt || reading.value.includes(item.messageId)) return
    const run = generation
    const key = readKeys.get(item.messageId) ?? newRequestKey()
    readKeys.set(item.messageId, key)
    readRequests.set(item.messageId, key)
    reading.value = [...reading.value, item.messageId]; error.value = ''
    try {
      const receipt = await notificationsApi.read(item.messageId, key)
      if (userId() !== user || run !== generation) return
      items.value = items.value.map(row => row.messageId === item.messageId ? { ...row, readAt: receipt.readAt } : row)
      unreadCount.value = Math.max(0, unreadCount.value - 1)
      notice.value = '通知已标记为已读。'
      notificationsChanged()
      if (unreadOnly.value) { items.value = items.value.filter(row => row.messageId !== item.messageId); total.value-- }
    } catch (failure) {
      if (userId() === user && run === generation) error.value = describeNotificationError(failure)
    } finally {
      if (userId() === user && readRequests.get(item.messageId) === key) {
        reading.value = reading.value.filter(id => id !== item.messageId)
        readRequests.delete(item.messageId)
      }
    }
  }
  async function savePreferences() {
    const user = userId()
    if (!user || saving.value) return
    const order = [...channels.value], serialized = JSON.stringify(order), run = generation
    if (preferenceIntent?.order !== serialized) preferenceIntent = { order: serialized, key: newRequestKey() }
    const key = preferenceIntent.key
    preferenceRequest = key
    saving.value = true; error.value = ''
    try {
      await notificationsApi.savePreferences(order, key)
      if (userId() !== user || run !== generation) return
      notice.value = '渠道偏好已保存。'; preferenceIntent = null
    } catch (failure) {
      if (userId() === user && run === generation) error.value = describeNotificationError(failure)
    } finally {
      if (userId() === user && preferenceRequest === key) { saving.value = false; preferenceRequest = null }
    }
  }
  function choosePage(value: number) { page.value = value; return load() }
  function filterUnread() { page.value = 0; return load() }
  return { items, total, unreadCount, page, unreadOnly, loading, saving, reading, channels, available,
    preferenceError, channelError, preferencesLoaded,
    error, notice, load, read, savePreferences, choosePage, filterUnread }
}
