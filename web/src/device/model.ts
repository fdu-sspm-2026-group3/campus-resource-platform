import { ref, watch } from 'vue'
import { fetchDailyCode, DeviceFailure } from './transport'
import type { DailyCode } from './transport'
type Timer = ReturnType<typeof setTimeout>
interface ScreenClock { now(): number; setTimer(fn: () => void, delay: number): Timer; clearTimer(id: Timer): void }
const defaultClock: ScreenClock = { now: () => Date.now(), setTimer: (fn, delay) => setTimeout(fn, delay), clearTimer: clearTimeout }
export function useCheckinScreen(clock: ScreenClock = defaultClock) {
  const room = ref(''), bearerInput = ref(''), code = ref<DailyCode | null>(null)
  const loading = ref(false), error = ref(''), active = ref(false)
  let bearer = '', boundRoom = '', generation = 0, controller: AbortController | null = null
  let timer: Timer | null = null, expiryTimer: Timer | null = null, disposed = false
  function cancelTimer() { if (timer !== null) clock.clearTimer(timer); timer = null }
  function hideCode() {
    code.value = null
    if (expiryTimer !== null) clock.clearTimer(expiryTimer)
    expiryTimer = null
  }
  function armExpiry() {
    if (expiryTimer !== null) clock.clearTimer(expiryTimer)
    if (code.value) expiryTimer = clock.setTimer(() => { hideCode(); void refresh() },
      Math.max(1, Date.parse(code.value.expiresAt) - clock.now()))
  }
  function disconnect() {
    generation++; cancelTimer(); controller?.abort(); controller = null
    bearer = ''; boundRoom = ''; bearerInput.value = ''; hideCode()
    loading.value = false; active.value = false; error.value = ''
  }
  const stop = watch(room, disconnect, { flush: 'sync' })
  function valid(value: DailyCode) {
    const now = clock.now(), date = new Date(now + 8 * 3600_000).toISOString().slice(0, 10)
    const midnight = Date.parse(date + 'T00:00:00+08:00') + 86400_000
    return value && String(value.roomId) === boundRoom && value.date === date
      && /^[0-9a-f]{12}$/.test(value.code) && Date.parse(value.expiresAt) === midnight && midnight > now
  }
  async function refresh() {
    if (disposed || !bearer || !active.value || loading.value) return
    cancelTimer()
    if (code.value && (!valid(code.value) || clock.now() >= Date.parse(code.value.expiresAt))) hideCode()
    const current = ++generation, request = new AbortController()
    controller = request; loading.value = true; error.value = ''
    const timeout = clock.setTimer(() => request.abort(), 10_000)
    try {
      const value = await fetchDailyCode(boundRoom, bearer, request.signal)
      if (current !== generation || disposed) return
      if (!valid(value)) throw new DeviceFailure(0)
      code.value = value; armExpiry()
    } catch (failure) {
      if (current !== generation || disposed) return
      hideCode()
      if (failure instanceof DeviceFailure && (failure.status === 401 || failure.status === 403)) {
        disconnect(); error.value = failure.message
      } else error.value = '日码暂不可用，请检查设备网络后重试。'
    } finally {
      clock.clearTimer(timeout)
      if (current === generation) { loading.value = false; controller = null }
      if (!disposed && active.value && !loading.value) {
        const delay = code.value ? Math.max(1, Math.min(60_000, Date.parse(code.value.expiresAt) - clock.now())) : 10_000
        timer = clock.setTimer(() => { timer = null; void refresh() }, delay)
      }
    }
  }
  async function connect() {
    const input = bearerInput.value
    disconnect()
    if (!/^[1-9][0-9]*$/.test(room.value) || BigInt(room.value) > 9223372036854775807n
      || !/^[0-9a-f]{64}$/.test(input)) { error.value = '请输入有效教室编号和离线工具发行的设备凭证。'; return }
    if (disposed) return
    bearer = input; boundRoom = room.value; active.value = true
    await refresh()
  }
  function wake() {
    if (code.value && !valid(code.value)) hideCode()
    void refresh()
  }
  return { room, bearerInput, code, loading, error, active, connect, refresh, disconnect, wake,
    dispose() { disposed = true; disconnect(); stop() } }
}
