<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { useRoute } from 'vue-router'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import { downloadBooking } from '@/shared/calendar/booking'
import { rememberList, restoreList, restoreScroll } from '@/shared/navigation/list-state'
import {
  errorMessage, formatRange, formatTime, futureStart, hours, localDay, readSeat, statusLabels, useSeatWrite,
  checkinState, checkinLabels, nextHour, type Booking, type BookingPage,
} from '@/student/seat/seatApi'

const size = 20
const page = ref(0)
const total = ref(0)
const items = ref<Booking[]>([])
const detail = ref<Booking | null>(null)
const action = ref<{ type: 'cancel' | 'reuse'; booking: Booking } | null>(null)
const date = ref('')
const hour = ref(8)
const alternative = ref<{ from: string; to: string } | null>(null)
const dateField = ref<HTMLInputElement | null>(null)
const reuseButton = ref<HTMLButtonElement | null>(null)
const loading = ref(false)
const loadingDetail = ref(false)
const error = ref('')
const success = ref('')
const { pending: saving, error: writeError, errorCode, run } = useSeatWrite()
const lastPage = computed(() => Math.max(0, Math.ceil(total.value / size) - 1))
const route = useRoute()
const now = ref(Date.now())
let timer: ReturnType<typeof setInterval>
let alive = true, listVersion = 0, detailVersion = 0
const actor = () => identitySession.profile.value?.id
const current = (id: number | undefined) => alive && id !== undefined && actor() === id
watch([date, hour], () => { alternative.value = null; writeError.value = '' }, { flush: 'sync' })
watch(actor, () => {
  listVersion++; detailVersion++; items.value = []; total.value = 0; detail.value = null
  action.value = null; loading.value = false; loadingDetail.value = false
}, { flush: 'sync' })

async function load(index: number) {
  if (loading.value) return
  const id = actor(), version = ++listVersion
  loading.value = true
  error.value = ''
  try {
    const result = await readSeat<BookingPage>('/reservations?page=' + index + '&size=' + size)
    if (!current(id) || version !== listVersion) return
    items.value = result.items
    total.value = result.total
    page.value = result.page
  } catch (failure) {
    if (current(id) && version === listVersion) error.value = errorMessage(failure)
  } finally {
    if (current(id) && version === listVersion) loading.value = false
  }
}

async function showDetail(booking: Booking) {
  const id = actor(), version = ++detailVersion
  loadingDetail.value = true
  detail.value = null
  error.value = ''
  try {
    const result = await readSeat<Booking>('/reservations/' + booking.reservationId)
    if (current(id) && version === detailVersion) detail.value = result
  } catch (failure) {
    if (current(id) && version === detailVersion) error.value = errorMessage(failure)
  } finally {
    if (current(id) && version === detailVersion) loadingDetail.value = false
  }
}

function select(type: 'cancel' | 'reuse', booking: Booking) {
  action.value = { type, booking }
  alternative.value = null
  if (type === 'reuse') {
    const next = nextHour()
    date.value = next.date
    hour.value = next.hour
    void nextTick(() => dateField.value?.focus?.())
  }
  writeError.value = ''
  success.value = ''
}

function closeDetail() {
  if (saving.value) return
  if (action.value?.type === 'reuse') action.value = null
  detail.value = null
}

function backToDetail() {
  action.value = null
  void nextTick(() => reuseButton.value?.focus?.())
}

async function confirm() {
  const selected = action.value
  if (!selected) return
  const user = actor()
  const id = selected.booking.reservationId
  if (selected.type === 'cancel') {
    const result = await run<Booking>('/reservations/' + id + ':cancel')
    if (!result || !current(user) || action.value !== selected) return
    const update = (item: Booking) => item.reservationId === id ? { ...item, status: result.status } : item
    items.value = items.value.map(update)
    if (detail.value) detail.value = update(detail.value)
    success.value = '预约已取消。'
  } else {
    if (saving.value) return
    alternative.value = null
    let timeFrom: string
    try {
      timeFrom = futureStart(date.value, hour.value).toISOString()
    } catch (failure) {
      writeError.value = failure instanceof Error ? failure.message : '请选择有效时段。'
      return
    }
    const result = await run<Booking>('/reservations:reuse', { reservationId: id, timeFrom })
    if (!current(user) || action.value !== selected) return
    if (!result) {
      if (['SEAT_ALREADY_TAKEN', 'SEAT_BLOCKED_BY_ROOM', 'SEAT_NOT_AVAILABLE'].includes(errorCode.value)) {
        const duration = Date.parse(selected.booking.timeTo) - Date.parse(selected.booking.timeFrom)
        const start = Date.parse(timeFrom)
        if (duration > 0 && duration % 3600_000 === 0 && hour.value + duration / 3600_000 <= 24)
          alternative.value = { from: timeFrom, to: new Date(start + duration).toISOString() }
      }
      return
    }
    success.value = '再次预约成功：' + result.roomName + ' ' + result.seatNo
    action.value = null
    detail.value = null
    await load(0)
    return
  }
  action.value = null
}

onMounted(() => {
  void load(restoreList('booking')?.page ?? 0).then(() => restoreScroll('booking'))
  const id = Number(route.query.reservationId)
  if (Number.isSafeInteger(id) && id > 0) void showDetail({ reservationId: id } as Booking)
  timer = setInterval(() => { now.value = Date.now() }, 1000)
})
onBeforeUnmount(() => {
  rememberList('booking', { page: page.value, filter: '', scroll: typeof window === 'undefined' ? 0 : window.scrollY })
  alive = false; listVersion++; detailVersion++; clearInterval(timer)
})
</script>

<template>
  <section class="m1-panel">
    <h2>我的预约</h2>
    <p v-if="success" class="m1-success" role="status">{{ success }}</p>
    <p v-if="error" class="m1-error" role="alert">{{ error }}</p>
    <p v-if="loading" class="m1-muted" role="status">正在读取预约…</p>
    <button v-if="error && !loading" class="m1-button m1-secondary" type="button" @click="load(page)">重新加载</button>
    <p v-if="!loading && !error && !items.length">暂无预约记录。<RouterLink to="/student/seat">去找座位 →</RouterLink></p>
    <ul v-if="items.length" class="m1-list">
      <li v-for="booking in items" :key="booking.reservationId">
        <h3>{{ booking.roomName }} · {{ booking.seatNo }}</h3>
        <p>{{ formatRange(booking.timeFrom, booking.timeTo) }} · {{ statusLabels[booking.status] }}</p>
        <p v-if="booking.status === 'RESERVED'"><strong>{{ checkinLabels[checkinState(booking, now)] }}</strong> · 截止 {{ formatTime(booking.checkinDeadline) }}</p>
        <div class="m1-actions">
          <button class="m1-button m1-secondary" type="button" @click="downloadBooking(booking)">导出到日历</button>
          <button class="m1-button m1-secondary" type="button" :disabled="loadingDetail || saving"
            @click="showDetail(booking)">查看详情</button>
          <RouterLink v-if="booking.status === 'RESERVED' && checkinState(booking, now) !== 'expired'"
            :to="{ path: '/student/checkin', query: { reservationId: booking.reservationId } }">去签到</RouterLink>
          <button v-if="booking.status === 'RESERVED' || booking.status === 'CHECKED_IN'"
            class="m1-button m1-secondary" type="button" :disabled="saving" @click="select('cancel', booking)">取消预约</button>
        </div>
      </li>
    </ul>
    <div v-if="lastPage" class="m1-actions">
      <button class="m1-button m1-secondary" type="button" :disabled="loading || saving || page === 0"
        @click="load(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} / {{ lastPage + 1 }} 页</span>
      <button class="m1-button m1-secondary" type="button" :disabled="loading || saving || page >= lastPage"
        @click="load(page + 1)">下一页</button>
    </div>
  </section>

  <DetailDialog v-if="detail" :title="action?.type === 'reuse' ? '再次预约' : '预约详情'" @close="closeDetail">
    <p>{{ detail.roomName }} · {{ detail.seatNo }} · {{ statusLabels[detail.status] }}</p>
    <p>{{ formatRange(detail.timeFrom, detail.timeTo) }}</p>
    <p v-if="detail.checkedInAt">签到时间 {{ formatTime(detail.checkedInAt) }}</p>
    <p v-if="detail.status === 'RESERVED'">签到截止：<strong>{{ formatTime(detail.checkinDeadline) }}</strong></p>
    <div v-if="detail.status === 'CANCELLED' && detail.maintenanceCancellation" class="csp-callout">
      <strong>因教室维修取消 · 不计违约</strong>
      <p>{{ detail.maintenanceCancellation.reason }} · {{ formatTime(detail.maintenanceCancellation.cancelledAt) }}</p>
    </div>
    <p v-if="detail.status === 'CANCELLED' && Date.parse(detail.timeFrom) > now">
      <RouterLink :to="{ path: '/student/seat', query: { from: detail.timeFrom, to: detail.timeTo } }">按原时段找其他座位</RouterLink>
    </p>
    <form v-if="action?.type === 'reuse'" class="m1-form" @submit.prevent="confirm">
      <fieldset :disabled="saving">
        <p class="m1-muted">沿用原座位和时长，开始时间以北京时间为准。</p>
        <div class="m1-fields">
          <label>新预约日期<input ref="dateField" v-model="date" type="date" :min="localDay()" required /></label>
          <label>新开始时间
            <select v-model="hour">
              <option v-for="value in hours" :key="value" :value="value">{{ String(value).padStart(2, '0') }}:00</option>
            </select>
          </label>
        </div>
        <div class="m1-actions">
          <button class="m1-button" type="submit">确认再次预约</button>
          <button class="m1-button m1-secondary" type="button" @click="backToDetail">返回预约详情</button>
        </div>
      </fieldset>
      <RouterLink v-if="alternative" :to="{ path: '/student/seat', query: alternative }">在同一时段换座</RouterLink>
      <p v-if="writeError" class="m1-error" role="alert">{{ writeError }}</p>
    </form>
    <button v-else ref="reuseButton" class="m1-button" type="button" :disabled="saving" @click="select('reuse', detail)">再次预约</button>
  </DetailDialog>

  <section v-if="action?.type === 'cancel'" class="m1-panel">
    <h2>取消这笔预约？</h2>
    <p>{{ action.booking.roomName }} · {{ action.booking.seatNo }}</p>
    <form class="m1-form" @submit.prevent="confirm">
      <fieldset :disabled="saving">
        <div class="m1-actions">
          <button class="m1-button" type="submit">确认取消</button>
          <button class="m1-button m1-secondary" type="button" @click="action = null">返回</button>
        </div>
      </fieldset>
      <p v-if="writeError" class="m1-error" role="alert">{{ writeError }}</p>
    </form>
  </section>
</template>
