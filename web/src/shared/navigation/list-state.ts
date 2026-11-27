import { watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
type ListState = { page: number; filter: string; scroll: number; queue?: string }
const states = new Map<string, ListState>()
const key = (kind: string) => `${identitySession.profile.value?.id}:${kind}`
watch([authGeneration, () => identitySession.profile.value?.id], () => states.clear(), { flush: 'sync' })
export function rememberList(kind: string, state: ListState) {
  if (identitySession.profile.value?.id) states.set(key(kind), { ...state })
}
export function restoreList(kind: string): ListState | null { return states.get(key(kind)) ?? null }
export function restoreScroll(kind: string) {
  const state = restoreList(kind)
  if (state && typeof window !== 'undefined') requestAnimationFrame(() => window.scrollTo(0, state.scroll))
}
