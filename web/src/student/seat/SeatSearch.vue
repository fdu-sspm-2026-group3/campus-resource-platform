<script setup lang="ts">
import { onMounted, onBeforeUnmount } from 'vue'
import { formatRange, formatTime, hours, localDay, powerLabels } from './seatApi'
import { useSeatSearch } from './search-model'
const model = useSeatSearch()
const { date, hour, duration, immediate, immediateEnabled, socket, floor, capacity, maxHours, rooms, roomId, seats, selection,
  range, loading, error, booked, saving, writeError, selectedRoom } = model
const { roomQuery, filteredRooms, favoritesOnly, favorites, favoriteBusy } = model
const { findRooms, findSeats, book } = model
onMounted(() => void model.initialize())
onBeforeUnmount(model.dispose)
</script>

<template>
  <section class="m1-panel">
    <h2><span class="m1-step">01</span> 查找自习座位</h2>
    <p class="m1-muted">预约时段以北京时间为准。当前最多 {{ maxHours ?? '正在加载' }} 小时，选教室和插座后自动更新座位。</p>
    <form class="m1-form" @submit.prevent="findRooms">
      <fieldset :disabled="loading || saving">
        <label v-if="immediateEnabled"><input v-model="immediate" type="checkbox" />立即预约</label>
        <p v-if="immediate" class="m1-muted">确认预约后立即开始，请在 15 分钟内完成签到。</p>
        <div class="m1-fields">
          <label v-if="!immediate">预约日期<input v-model="date" name="bookingDate" type="date" :min="localDay()" required /></label>
          <label v-if="!immediate">开始时间
            <select v-model="hour" name="bookingHour">
              <option v-for="value in hours" :key="value" :value="value">{{ String(value).padStart(2, '0') }}:00</option>
            </select>
          </label>
          <label>预约时长（小时）<input v-model.number="duration" type="number" min="1" :max="maxHours ?? 1" step="1" required /></label>
        </div>
        <button type="submit" class="m1-button">查找可用座位</button>
      </fieldset>
    </form>
    <p v-if="loading" class="m1-muted" role="status">正在查询…</p>
    <p v-if="error" class="m1-error" role="alert">{{ error }}</p>
    <button v-if="error && !loading" class="csp-btn" @click="model.initialize">重新查询</button>
  </section>

  <section v-if="rooms" class="m1-panel">
    <h2><span class="m1-step">02</span> 选择教室</h2>
    <p v-if="!rooms.length">没有可见的在用教室。</p>
    <form v-else class="m1-form" @submit.prevent="findSeats">
      <fieldset :disabled="loading || saving">
        <label>搜索教室<input v-model="roomQuery" type="search" placeholder="教室名称、楼栋或位置" /></label>
        <label><input v-model="favoritesOnly" type="checkbox" />只看收藏教室</label>
        <button type="button" class="csp-btn" @click="model.clearFilters">清除筛选</button>
        <p v-if="!filteredRooms.length">没有匹配的教室，可清除筛选或调整时段。</p>
        <label>教室
          <select v-model="roomId" name="roomId">
            <option v-for="room in filteredRooms" :key="room.roomId" :value="room.roomId">
              {{ room.name }} · {{ room.availableSeatCount }} 个可用座位
            </option>
          </select>
        </label>
        <template v-if="selectedRoom">
          <p>{{ selectedRoom.location }}</p>
          <button type="button" class="csp-btn" :disabled="favoriteBusy" :aria-busy="favoriteBusy" @click="model.toggleFavorite">
            {{ favorites.includes(selectedRoom.roomId) ? '取消收藏教室' : '收藏教室' }}</button>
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
        <button type="submit" class="m1-button">刷新座位</button>
      </fieldset>
    </form>
  </section>

  <section v-if="seats || booked" class="m1-panel">
    <h2><span class="m1-step">03</span> 可预约座位</h2>
    <p v-if="booked" class="m1-success" role="status">
      预约成功：{{ booked.roomName }} {{ booked.seatNo }}。<RouterLink to="/student/booking">查看我的安排</RouterLink> · <RouterLink to="/student/checkin">前往签到</RouterLink><br />签到截止 {{ formatTime(booked.checkinDeadline) }}，请到教室输入屏幕签到码。
    </p>
    <p v-if="seats && !seats.length">没有符合条件的剩余座位。<button class="csp-btn" @click="model.clearFilters">清除插座等筛选</button>也可换教室或时段。</p>
    <ul v-else-if="seats" class="m1-list m1-seat-grid">
      <li v-for="seat in seats" :key="seat.seatId">
        <h3>{{ seat.seatNo }}</h3>
        <p class="m1-muted">{{ powerLabels[seat.powerSocketType] }} · {{ seat.floor }} 层</p>
        <button type="button" class="m1-button m1-secondary" :disabled="saving"
          @click="selection = seat; writeError = ''">选择此座位</button>
      </li>
    </ul>
    <template v-if="selection && range">
      <p>确认 {{ selectedRoom?.name }} {{ selection.seatNo }} · {{ immediate ? '立即开始，预约 ' + duration + ' 小时' : formatRange(range.from, range.to) }}</p>
      <div class="m1-actions">
        <button type="button" class="m1-button" :disabled="saving" @click="book">确认预约</button>
        <button type="button" class="m1-button m1-secondary" :disabled="saving"
          @click="selection = null; writeError = ''">取消选择</button>
      </div>
      <p v-if="writeError" class="m1-error" role="alert">{{ writeError }}</p>
    </template>
  </section>
</template>
