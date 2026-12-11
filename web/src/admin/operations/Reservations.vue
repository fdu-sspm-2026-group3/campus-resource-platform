<script setup lang="ts">
import { onBeforeUnmount } from 'vue'
import { useResourceReservations } from './reservations-model'
import { reservationStatuses, reservationStatusLabel } from '@/shared/api/resource-reservations'
import { campusTime } from '@/shared/api/seat-operations'
import RoomPicker from '@/shared/components/RoomPicker.vue'
import SeatChoice from '@/shared/components/SeatChoice.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import ResourceSources from './ResourceSources.vue'
import { maintenanceDeliveryPath, resourceTracePath } from './trace-links'
import './operations.css'
const model = useResourceReservations()
const { filter, result, loading, error, allowed } = model
onBeforeUnmount(model.dispose)
</script>
<template>
  <section class="m1-operations">
    <h2>座位预约日程</h2>
    <p v-if="!allowed">当前账号缺少 STATISTICS_READ 权限。</p>
    <template v-else>
      <p>查看全校座位预约时段。上海日期：开始日包含，结束日不含，最多31天；返回与范围重叠的完整预约。</p>
      <form class="m1-filters" @submit.prevent="model.search">
        <label>开始日期<input v-model="filter.from" type="date" required /></label>
        <label>结束日期（不含）<input v-model="filter.to" type="date" required /></label>
        <label>教室<RoomPicker v-model="filter.roomId" @update:model-value="filter.seatId = ''" /></label>
        <label>座位<SeatChoice v-model="filter.seatId" :room-id="filter.roomId" /></label>
        <label>预约状态<select v-model="filter.status">
          <option value="">全部状态</option>
          <option v-for="status in reservationStatuses" :key="status" :value="status">{{ reservationStatusLabel(status) }}</option>
        </select></label>
        <button class="csp-btn" :disabled="loading">查询日程</button>
      </form>
      <p v-if="error" role="alert" class="m1-error">{{ error }}</p>
      <p v-if="loading" role="status">查询中…</p>
      <template v-if="result">
        <p>共 {{ result.total }} 条 · 第 {{ result.page + 1 }} 页 · 按开始时间、预约编号升序</p>
        <p v-if="!result.items.length">暂无匹配预约。</p>
        <div class="reservation-list">
          <article v-for="item in result.items" :key="item.reservationId" class="csp-card">
            <h2>预约 #{{ item.reservationId }} · {{ reservationStatusLabel(item.status) }}</h2>
            <p><RoomLabel :room-id="item.roomId" /> · 座位 #{{ item.seatId }}</p>
            <p>{{ campusTime(item.timeFrom) }} 至 {{ campusTime(item.timeTo) }}（上海时间）</p>
            <RouterLink v-if="resourceTracePath(item.roomId, item.seatId)" :to="resourceTracePath(item.roomId, item.seatId)!">查看座位状态来源</RouterLink>
            <p v-if="item.status === 'CANCELLED' && maintenanceDeliveryPath(item.reservationId)">
              <RouterLink :to="maintenanceDeliveryPath(item.reservationId)!">查找维修取消通知</RouterLink>
              <span> · 若非维修取消或消息尚未入库，可能暂无记录。</span>
            </p>
          </article>
        </div>
        <nav class="reservation-pages" aria-label="预约日程分页">
          <button class="csp-btn" :disabled="loading || result.page === 0" @click="model.next(result.page - 1)">上一页</button>
          <button class="csp-btn" :disabled="loading || (result.page + 1) * result.size >= result.total"
            @click="model.next(result.page + 1)">下一页</button>
        </nav>
      </template>
      <ResourceSources :room-id="filter.roomId" />
    </template>
  </section>
</template>
<style scoped>
.m1-filters select { min-width: 0; width: 100%; padding: .55rem; border: 1px solid var(--csp-border); border-radius: 6px; }
.reservation-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr)); gap: 1rem; }
.reservation-list article { margin: 0; }
.reservation-list h2 { font-size: 1rem; }
.reservation-pages { display: flex; gap: .8rem; margin: 1rem 0; }
</style>
