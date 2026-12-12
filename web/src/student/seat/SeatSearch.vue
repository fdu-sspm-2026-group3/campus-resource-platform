<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { useRoute } from 'vue-router'
import { formatRange, formatTime, hours, localDay, powerLabels } from './seatApi'
import { useSeatSearch } from './search-model'
const model = useSeatSearch(useRoute()?.query)
const { date, hour, duration, immediate, immediateEnabled, socket, floor, capacity, maxHours, rooms, roomId, seats, selection,
  range, loading, error, booked, saving, writeError, selectedRoom, prefillNotice, needsDepartment } = model
const { roomQuery, filteredRooms, favoritesOnly, favorites, favoriteBusy } = model
const { findRooms, findSeats, book } = model
const withinOpening = computed(() => {
  const interval = range.value
  return interval && selectedRoom.value?.openWindows.some(window =>
    Date.parse(window.from) <= Date.parse(interval.from) && Date.parse(window.to) >= Date.parse(interval.to))
})
const roomPicker = ref<HTMLSelectElement | null>(null)
function focusRoom() { roomPicker.value?.focus() }
onMounted(() => void model.initialize())
onBeforeUnmount(model.dispose)
</script>

<template>
  <section class="m1-panel">
    <h2><span class="m1-step">01</span> 查找自习座位</h2>
    <p class="m1-muted">预约时段以北京时间为准。当前最多 {{ maxHours ?? '正在加载' }} 小时，选教室和插座后自动更新座位。</p>
    <p v-if="prefillNotice" class="csp-callout" role="status">{{ prefillNotice }}</p>
    <div v-if="needsDepartment" class="csp-callout" role="status">
      <strong>登记院系后即可查询座位</strong>
      <p>当前座位预约需要有效院系。请到个人中心查看账号，联系项目管理员核验并登记院系，办理完成后重新登录。</p>
      <RouterLink to="/student/account">查看账号和办理说明</RouterLink>
    </div>
    <form v-else class="m1-form" @submit.prevent="findRooms">
      <fieldset :disabled="loading || saving">
        <label v-if="immediateEnabled" class="m1-checkbox"><input v-model="immediate" type="checkbox" /><span>立即预约</span></label>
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
        <label class="m1-checkbox"><input v-model="favoritesOnly" type="checkbox" /><span>只看收藏教室</span></label>
        <button type="button" class="csp-btn" @click="model.clearFilters">清除筛选</button>
        <p v-if="!filteredRooms.length">没有匹配的教室，可清除筛选或调整时段。</p>
        <label>教室
          <select ref="roomPicker" v-model="roomId" name="roomId" :disabled="!filteredRooms.length">
            <option v-for="room in filteredRooms" :key="room.roomId" :value="room.roomId">
              {{ room.name }} · {{ room.availableSeatCount ? `${room.availableSeatCount} 个空位` : '所选时段不可预约' }}
            </option>
          </select>
        </label>
        <template v-if="selectedRoom">
          <p>{{ selectedRoom.location }}</p>
          <button type="button" class="csp-btn" :disabled="favoriteBusy" :aria-busy="favoriteBusy" @click="model.toggleFavorite">
            {{ favorites.includes(selectedRoom.roomId) ? '取消收藏教室' : '收藏教室' }}</button>
          <div class="csp-callout" aria-live="polite">
            <strong>教室开放时间</strong>
            <span class="m1-availability" :class="{ 'm1-available': selectedRoom.availableSeatCount > 0 }">
              {{ selectedRoom.availableSeatCount > 0 ? '所选时段可预约' : '所选时段不可预约' }}
            </span>
            <p v-if="!selectedRoom.openWindows.length">所选日期无开放安排。</p>
            <p v-for="window in selectedRoom.openWindows" :key="window.from">{{ formatRange(window.from, window.to) }}</p>
            <p v-if="range && selectedRoom.openWindows.length && !selectedRoom.availableSeatCount">
              {{ withinOpening ? '这个时段没有可约座位，可以换教室或调整时段。'
                : '所选时段未完整落在开放时间内，可以调整时段。' }}
            </p>
          </div>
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
    <p v-if="seats && selectedRoom && !loading" class="m1-muted" role="status">
      {{ selectedRoom.name }}：共 {{ selectedRoom.availableSeatCount }} 个空位，符合当前筛选 {{ seats.length }} 个。
      <span v-if="socket">插座：{{ powerLabels[socket] }}。</span>
      <span v-if="floor !== ''">楼层：{{ floor }} 层。</span>
      <span v-if="capacity !== ''">教室至少 {{ capacity }} 个座位。</span>
    </p>
    <div v-if="seats && !seats.length">
      <p>{{ selectedRoom?.availableSeatCount ? '没有座位符合当前筛选。' : '所选教室在这个时段没有空位。' }}</p>
      <div class="m1-actions">
        <button v-if="socket" type="button" class="csp-btn" @click="socket = ''">取消插座筛选</button>
        <button type="button" class="csp-btn" @click="focusRoom">换教室</button>
      </div>
    </div>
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
<style scoped>
.m1-availability { display: inline-block; margin-inline-start: .65rem; padding: .15rem .6rem; border-radius: 1rem; background: #f2ece4; color: #6b481f; }
.m1-available { background: #e7f3eb; color: #245842; }
.m1-student label.m1-checkbox {
  display: flex;
  align-items: center;
  gap: .55rem;
  width: fit-content;
  min-height: 44px;
  cursor: pointer;
}
.m1-student .m1-checkbox input {
  flex: none;
  width: 1.125rem;
  height: 1.125rem;
  min-height: 0;
  padding: 0;
  margin: 0;
}
</style>
