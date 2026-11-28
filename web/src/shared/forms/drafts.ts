import { computed, ref, watch, type Ref } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
const drafts = new Map<string, Record<string, unknown>>()
watch([authGeneration, () => identitySession.profile.value?.id], () => drafts.clear(), { flush: 'sync' })
/** 仅白名单字段保存在会话内存，切换账号即清理，不写浏览器存储。 */
export function useSessionDraft<T extends object>(kind: string, form: T, fields: (keyof T)[]) {
  const actor = identitySession.profile.value?.id
  const key = `${actor}:${kind}`
  const saved = ref(drafts.get(key))
  const baseline = ref(JSON.stringify(form))
  const dirty = computed(() => JSON.stringify(form) !== baseline.value)
  const available = computed(() => Boolean(saved.value))
  const stop = watch(form, () => {
    if (actor !== identitySession.profile.value?.id || !dirty.value) return
    const value = Object.fromEntries(fields.map(field => [field, form[field]]))
    drafts.set(key, JSON.parse(JSON.stringify(value)))
  }, { deep: true, flush: 'sync' })
  const stopActor = watch(() => identitySession.profile.value?.id, () => { saved.value = undefined }, { flush: 'sync' })
  function restore() {
    if (saved.value && actor === identitySession.profile.value?.id) Object.assign(form, saved.value)
    saved.value = undefined
  }
  function discard() { drafts.delete(key); saved.value = undefined; baseline.value = JSON.stringify(form) }
  function dispose() { stop(); stopActor() }
  return { dirty, available, restore, discard, dispose }
}
/** 离开提醒只拦截有未保存输入的导航；取消后保持原页。 */
export function beforeUnload(dirty: Ref<boolean>) {
  const listener = (event: BeforeUnloadEvent) => {
    if (dirty.value) { event.preventDefault(); event.returnValue = '' }
  }
  if (typeof window !== 'undefined') window.addEventListener('beforeunload', listener)
  return () => { if (typeof window !== 'undefined') window.removeEventListener('beforeunload', listener) }
}
