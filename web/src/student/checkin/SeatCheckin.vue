<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { useRoute } from 'vue-router'
import {
  errorMessage, formatRange, formatTime, localDay, readSeat, startAt, useSeatWrite, checkinState, checkinLabels,
  type Booking, type BookingPage,
} from '@/student/seat/seatApi'

const route = useRoute()
const choices = ref<Booking[]>([])
const reservationId = ref<number | null>(null)
const code = ref('')
const loading = ref(false)
const error = ref('')
const signed = ref<{ booking: Booking; at: string } | null>(null)
const { pending: saving, error: writeError, run } = useSeatWrite()
const now = ref(Date.now())
const selected = computed(() => choices.value.find(b => b.reservationId === reservationId.value))
const state = computed(() => selected.value ? checkinState(selected.value, now.value) : 'done')
let timer: ReturnType<typeof setInterval>
let alive = true, revision = 0
const actor = () => identitySession.profile.value?.id
const current = (id: number | undefined, version: number) => alive && id !== undefined
  && actor() === id && version === revision
watch(actor, () => {
  revision++; choices.value = []; reservationId.value = null; code.value = ''
  signed.value = null; error.value = ''; loading.value = false
}, { flush: 'sync' })
watch(reservationId, () => { code.value = ''; writeError.value = '' }, { flush: 'sync' })

async function load() {
  if (loading.value) return
  const user = actor(), version = ++revision
  loading.value = true
  error.value = ''
  try {
    const today = startAt(localDay(), 0)
    const end = new Date(today.getTime() + 24 * 3600_000)
    const params = new URLSearchParams({ from: today.toISOString(), to: end.toISOString(), size: '100' })
    const result = await readSeat<BookingPage>('/reservations?' + params)
    if (!current(user, version)) return
    const options = result.items.filter(booking => booking.status === 'RESERVED')
    const value = route.query.reservationId
    const id = typeof value === 'string' && /^[1-9]\d*$/.test(value) ? Number(value) : null
    if (id !== null && Number.isSafeInteger(id) && !options.some(booking => booking.reservationId === id)) {
      const detail = await readSeat<Booking>('/reservations/' + id)
      if (!current(user, version)) return
      if (detail.status === 'RESERVED') options.unshift(detail)
    }
    choices.value = options
    reservationId.value = options.find(booking => booking.reservationId === id)?.reservationId
      ?? options[0]?.reservationId ?? null
  } catch (failure) {
    if (current(user, version)) error.value = errorMessage(failure)
  } finally {
    if (current(user, version)) loading.value = false
  }
}

async function checkin() {
  const booking = selected.value
  if (!booking) return
  if (state.value !== 'open') { error.value = checkinLabels[state.value]; return }
  const id = booking.reservationId
  const user = actor(), version = revision
  const result = await run<{ checkedInAt: string }>('/checkins', {
    reservationId: id, code: code.value.trim().toLowerCase(),
  })
  if (!result || !current(user, version)) return
  signed.value = { booking, at: result.checkedInAt }
  code.value = ''
  choices.value = choices.value.filter(booking => booking.reservationId !== id)
  reservationId.value = choices.value[0]?.reservationId ?? null
}

onMounted(() => { void load(); timer = setInterval(() => { now.value = Date.now() }, 1000) })
onBeforeUnmount(() => { alive = false; revision++; clearInterval(timer) })
</script>

<template>
  <section class="m1-panel">
    <h2>预约签到</h2>
    <p class="m1-muted">到达教室后，输入屏幕上的 12 位签到码。</p>
    <p v-if="loading" class="m1-muted" role="status">正在读取待签到预约…</p>
    <p v-if="error" class="m1-error" role="alert">{{ error }}</p>
    <button v-if="error && !loading" class="m1-button m1-secondary" type="button" @click="load">重新加载</button>
    <p v-if="signed" class="m1-success" role="status">签到成功：{{ signed.booking.roomName }} {{ signed.booking.seatNo }}。
      签到于 {{ formatTime(signed.at) }}，预约结束 {{ formatTime(signed.booking.timeTo) }}。
      <RouterLink :to="{ path: '/student/booking', query: { reservationId: signed.booking.reservationId } }">我的预约</RouterLink>
    </p>
    <p v-if="!signed && !loading && !error && !choices.length">当前没有待签到的预约。<RouterLink to="/student/booking">查看我的预约</RouterLink></p>
    <form v-if="choices.length" class="m1-form" @submit.prevent="checkin">
      <fieldset :disabled="saving">
        <label>待签到预约
          <select v-model="reservationId">
            <option v-for="booking in choices" :key="booking.reservationId" :value="booking.reservationId">
              {{ booking.roomName }} {{ booking.seatNo }} · {{ formatRange(booking.timeFrom, booking.timeTo) }}
            </option>
          </select>
        </label>
        <div v-if="selected" class="csp-callout" role="status">
          <strong>{{ checkinLabels[state] }}</strong>
          <p v-if="state === 'before'">从 {{ formatTime(selected.timeFrom) }} 起可以签到。</p>
          <p>签到截止 {{ formatTime(selected.checkinDeadline) }}（北京时间）。</p>
          <p v-if="state === 'open'">请在截止前完成；剩余约 {{ Math.max(0, Math.ceil((Date.parse(selected.checkinDeadline) - now) / 60000)) }} 分钟。</p>
          <p v-if="state === 'expired'">已超过截止时间，无法补签。<RouterLink to="/student/booking">查看预约处理结果</RouterLink></p>
        </div>
        <label>签到码
          <input v-model="code" name="checkinCode" autocomplete="off" autocapitalize="none"
            spellcheck="false" maxlength="12" pattern="[0-9a-fA-F]{12}" required />
        </label>
        <button class="m1-button" type="submit" :disabled="state !== 'open'">确认签到</button>
      </fieldset>
      <p v-if="writeError" class="m1-error" role="alert">{{ writeError }}</p>
    </form>
  </section>
</template>
