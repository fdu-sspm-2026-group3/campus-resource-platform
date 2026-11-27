<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  errorMessage, formatRange, futureStart, hours, localDay, powerLabels, readSeat, useSeatWrite,
  type Booking, type Power, type Room, type Seat, type WindowRange,
} from './seatApi'

const date = ref(localDay(new Date(Date.now() + 24 * 3600_000)))
const hour = ref(8)
const duration = ref(2)
const socket = ref<Power | ''>('')
const floor = ref<number | ''>('')
const capacity = ref<number | ''>('')
const rooms = ref<Room[] | null>(null)
const roomId = ref<number | null>(null)
const seats = ref<Seat[] | null>(null)
const selection = ref<Seat | null>(null)
const range = ref<WindowRange | null>(null)
const loading = ref(false)
const error = ref('')
const booked = ref<Booking | null>(null)
const { pending: saving, error: writeError, run } = useSeatWrite()
const selectedRoom = computed(() => rooms.value?.find(room => room.roomId === roomId.value))

watch([date, hour, duration], () => {
  rooms.value = null
  roomId.value = null
  seats.value = null
  selection.value = null
  range.value = null
  error.value = ''
})
watch([roomId, socket, floor, capacity], () => {
  seats.value = null
  selection.value = null
  writeError.value = ''
})

async function findRooms() {
  if (loading.value) return
  error.value = ''
  booked.value = null
  seats.value = null
  selection.value = null
  try {
    const from = futureStart(date.value, hour.value)
    if (!Number.isInteger(duration.value) || duration.value < 1 || hour.value + duration.value > 24) {
      throw new Error('请选择整数小时，结束时间不得跨过当天午夜。')
    }
    range.value = { from: from.toISOString(), to: new Date(from.getTime() + duration.value * 3600_000).toISOString() }
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '请选择有效时段。'
    return
  }
  loading.value = true
  rooms.value = null
  try {
    rooms.value = await readSeat<Room[]>('/rooms?' + new URLSearchParams({ ...range.value }))
    roomId.value = (rooms.value.find(room => room.availableSeatCount > 0) ?? rooms.value[0])?.roomId ?? null
  } catch (failure) {
    error.value = errorMessage(failure)
  } finally {
    loading.value = false
  }
}

async function findSeats() {
  if (!range.value || roomId.value === null || loading.value) return
  error.value = ''
  booked.value = null
  seats.value = null
  selection.value = null
  loading.value = true
  try {
    const params = new URLSearchParams({ ...range.value })
    if (socket.value) params.set('powerSocketType', socket.value)
    if (floor.value !== '') params.set('floor', String(floor.value))
    if (capacity.value !== '') params.set('minCapacity', String(capacity.value))
    seats.value = await readSeat<Seat[]>('/rooms/' + roomId.value + '/available-seats?' + params)
  } catch (failure) {
    error.value = errorMessage(failure)
  } finally {
    loading.value = false
  }
}

async function book() {
  if (!selection.value || !range.value) return
  const seatId = selection.value.seatId
  const result = await run<Booking>('/reservations', {
    seatId, timeFrom: range.value.from, timeTo: range.value.to,
  })
  if (!result) return
  booked.value = result
  seats.value = seats.value?.filter(seat => seat.seatId !== seatId) ?? null
  selection.value = null
}
</script>

<template>
  <section class="m1-panel">
    <h2><span class="m1-step">01</span> 查找自习座位</h2>
    <p class="m1-muted">预约时段以北京时间为准。</p>
    <form class="m1-form" @submit.prevent="findRooms">
      <fieldset :disabled="loading || saving">
        <div class="m1-fields">
          <label>预约日期<input v-model="date" name="bookingDate" type="date" :min="localDay()" required /></label>
          <label>开始时间
            <select v-model="hour" name="bookingHour">
              <option v-for="value in hours" :key="value" :value="value">{{ String(value).padStart(2, '0') }}:00</option>
            </select>
          </label>
          <label>预约时长（小时）<input v-model.number="duration" type="number" min="1" max="24" step="1" required /></label>
        </div>
        <button type="submit" class="m1-button">查询教室</button>
      </fieldset>
    </form>
    <p v-if="loading" class="m1-muted" role="status">正在查询…</p>
    <p v-if="error" class="m1-error" role="alert">{{ error }}</p>
  </section>

  <section v-if="rooms" class="m1-panel">
    <h2><span class="m1-step">02</span> 选择教室</h2>
    <p v-if="!rooms.length">没有可见的在用教室。</p>
    <form v-else class="m1-form" @submit.prevent="findSeats">
      <fieldset :disabled="loading || saving">
        <label>教室
          <select v-model="roomId" name="roomId">
            <option v-for="room in rooms" :key="room.roomId" :value="room.roomId">
              {{ room.name }} · {{ room.availableSeatCount }} 个可用座位
            </option>
          </select>
        </label>
        <template v-if="selectedRoom">
          <p>{{ selectedRoom.location }}</p>
          <p v-if="!selectedRoom.openWindows.length" class="m1-muted">所选日期无开放时段。</p>
          <p v-for="window in selectedRoom.openWindows" :key="window.from" class="m1-muted">
            开放 {{ formatRange(window.from, window.to) }}
          </p>
        </template>
        <div class="m1-fields">
          <label>插座
            <select v-model="socket">
              <option value="">不限</option>
              <option v-for="(label, value) in powerLabels" :key="value" :value="value">{{ label }}</option>
            </select>
          </label>
          <label>楼层<input v-model.number="floor" type="number" min="1" step="1" placeholder="不限" /></label>
          <label>教室最少座位数<input v-model.number="capacity" type="number" min="1" step="1" placeholder="不限" /></label>
        </div>
        <button type="submit" class="m1-button">查询座位</button>
      </fieldset>
    </form>
  </section>

  <section v-if="seats || booked" class="m1-panel">
    <h2><span class="m1-step">03</span> 可预约座位</h2>
    <p v-if="booked" class="m1-success" role="status">
      预约成功：{{ booked.roomName }} {{ booked.seatNo }}。<RouterLink to="/student/booking">查看预约历史</RouterLink>
    </p>
    <p v-if="seats && !seats.length">没有符合条件的剩余座位。</p>
    <ul v-else-if="seats" class="m1-list m1-seat-grid">
      <li v-for="seat in seats" :key="seat.seatId">
        <h3>{{ seat.seatNo }}</h3>
        <p class="m1-muted">{{ powerLabels[seat.powerSocketType] }} · {{ seat.floor }} 层</p>
        <button type="button" class="m1-button m1-secondary" :disabled="saving"
          @click="selection = seat; writeError = ''">选择此座位</button>
      </li>
    </ul>
    <template v-if="selection && range">
      <p>确认 {{ selectedRoom?.name }} {{ selection.seatNo }} · {{ formatRange(range.from, range.to) }}</p>
      <div class="m1-actions">
        <button type="button" class="m1-button" :disabled="saving" @click="book">确认预约</button>
        <button type="button" class="m1-button m1-secondary" :disabled="saving"
          @click="selection = null; writeError = ''">取消选择</button>
      </div>
      <p v-if="writeError" class="m1-error" role="alert">{{ writeError }}</p>
    </template>
  </section>
</template>
