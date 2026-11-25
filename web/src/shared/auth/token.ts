import { readonly, shallowRef } from 'vue'
const key = 'csp.token'
const token = shallowRef<string | null>(typeof localStorage === 'undefined' ? null : localStorage.getItem(key))
const generation = shallowRef(0)
function update(value: string | null) {
  if (value !== token.value) { token.value = value; generation.value++ }
}
export function setAuthToken(value: string | null) {
  if (typeof localStorage !== 'undefined') {
    if (value) localStorage.setItem(key, value)
    else localStorage.removeItem(key)
  }
  update(value)
}
export function syncAuthToken(): string | null {
  if (typeof localStorage !== 'undefined') update(localStorage.getItem(key))
  return token.value
}
if (typeof window !== 'undefined') window.addEventListener('storage', event => {
  if (event.key === key || event.key === null) syncAuthToken()
})
export const authToken = readonly(token)
export const authGeneration = readonly(generation)
