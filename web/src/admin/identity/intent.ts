import { newRequestKey } from '@/shared/api/request-key'
export function createIntent(nextKey: () => string = newRequestKey) {
  let key = nextKey()
  let signature: string | undefined
  let pending: Promise<unknown> | null = null
  return {
    reset() {
      if (pending) throw new Error('请求尚未完成')
      key = nextKey()
      signature = undefined
    },
    run<T>(body: unknown, operation: (key: string) => Promise<T>): Promise<T> {
      const current = JSON.stringify(body)
      if (pending) {
        if (signature !== current) return Promise.reject(new Error('请求尚未完成，请稍后再修改'))
        return pending as Promise<T>
      }
      if (signature !== undefined && signature !== current) key = nextKey()
      signature = current
      const requestKey = key
      pending = Promise.resolve().then(() => operation(requestKey)).finally(() => { pending = null })
      return pending as Promise<T>
    },
  }
}
