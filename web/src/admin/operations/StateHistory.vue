<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useSeatOperations } from './model'
import { campusTime } from '@/shared/api/seat-operations'
import RoomPicker from '@/shared/components/RoomPicker.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import SeatChoice from '@/shared/components/SeatChoice.vue'
import ResourceSources from './ResourceSources.vue'
import { sourceRecordPath, traceId } from './trace-links'
import './operations.css'
const model = useSeatOperations()
const { history, historyFilter: filter, loading, error, canHistory } = model
const roomId = ref('')
const from = ref(''), to = ref('')
const route = useRoute()
const campusOffset = (value: string) => value ? `${value}:00+08:00` : ''
function loadHistory() {
  filter.from = campusOffset(from.value)
  filter.to = campusOffset(to.value)
  return model.loadHistory()
}
function chooseRoom(value: string) {
  model.clearHistory()
  roomId.value = value
  filter.seatId = ''
}
watch(() => [route?.query.roomId, route?.query.seatId, canHistory.value] as const, ([room, seat, allowed]) => {
  chooseRoom(allowed ? traceId(room) : '')
  from.value = ''; to.value = ''
  if (roomId.value && (filter.seatId = traceId(seat))) void loadHistory()
}, { immediate: true })
const sources: Record<string, string> = { M1_SELF: '个人座位预约', M2_APPROVAL: '教室审批占用', M3_MAINTENANCE: '维修下架', M3_REPAIR: '维修下架' }
onBeforeUnmount(model.dispose)
</script>
<template>
  <section class="m1-operations">
    <h2>座位状态来源追溯</h2>
    <p v-if="!canHistory">当前账号缺少 SEAT_STATE_HISTORY_READ 权限。</p>
    <template v-else>
      <p>选择教室和座位后查询状态日志。时间按北京时间填写，可同时留空，查询范围包含开始、不含结束。</p>
      <form class="m1-filters" @submit.prevent="loadHistory">
        <label>教室<RoomPicker :model-value="roomId" empty-label="请选择教室" @update:model-value="chooseRoom" /></label>
        <label>座位<SeatChoice v-model="filter.seatId" :room-id="roomId" empty-label="请选择座位" @update:model-value="model.clearHistory" /></label>
        <label>开始时间（北京时间）<input v-model="from" type="datetime-local" /></label>
        <label>结束时间（北京时间，不含）<input v-model="to" type="datetime-local" /></label>
        <button class="csp-btn" :disabled="loading || !roomId || !filter.seatId">查询来源</button>
      </form>
      <p v-if="error" role="alert" class="m1-error">{{ error }}</p><p v-if="loading" role="status">查询中…</p>
      <template v-if="history">
        <h3><RoomLabel :room-id="history.roomId" /> · {{ history.seatNo }}</h3>
        <p v-if="!history.records.length">暂无状态日志。</p>
        <ol class="m1-history">
          <li v-for="(record, index) in history.records" :key="index" class="csp-card">
            <p>{{ campusTime(record.occurredAt) }}（上海）</p>
            <p>{{ record.fromStatus ?? '历史未记录' }} → {{ record.toStatus }}</p>
            <dl><dt>来源</dt><dd>{{ sources[record.source] ?? record.source }}</dd><dt>来源引用</dt><dd>
              <RouterLink v-if="sourceRecordPath(record.source, record.sourceRef)" :to="sourceRecordPath(record.source, record.sourceRef)!">
                查看来源单据 #{{ record.sourceRef }}
              </RouterLink><template v-else>{{ record.sourceRef ?? '历史未记录' }}</template>
            </dd>
              <dt>原因</dt><dd>{{ record.reason ?? '历史未记录' }}</dd><dt>操作账号</dt><dd>{{ record.operator ?? '历史未记录' }}</dd></dl>
          </li>
        </ol>
        <p>此处展示原始来源日志，不根据最后一条日志推导当前可预约状态。</p>
      </template>
      <ResourceSources :room-id="roomId" />
    </template>
  </section>
</template>
