<script setup lang="ts">
import { onBeforeUnmount } from 'vue'
import { useSeatOperations } from './model'
import { rate } from '@/shared/api/seat-operations'
import './operations.css'
import RoomChoice from '@/shared/components/RoomChoice.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
const model = useSeatOperations()
const { statistics, statisticsFilter: filter, loading, error, canStatistics } = model
function chooseDays(days: number) {
  const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())
  filter.to = new Date(Date.parse(today) + 86400000).toISOString().slice(0, 10)
  filter.from = new Date(Date.parse(filter.to) - days * 86400000).toISOString().slice(0, 10)
}
onBeforeUnmount(model.dispose)
</script>
<template>
  <section class="m1-operations">
    <h2>运营统计</h2>
    <p v-if="!canStatistics">当前账号缺少 STATISTICS_READ 权限。</p>
    <template v-else>
      <p>上海日期：开始日包含，结束日不包含。统计使用查询时的在用空间和计划开放窗口。</p>
      <form class="m1-filters" @submit.prevent="model.loadStatistics">
        <div class="m1-quick-ranges"><button type="button" class="csp-btn" @click="chooseDays(1)">今日</button>
          <button type="button" class="csp-btn" @click="chooseDays(7)">近7天</button></div>
        <label>开始日期<input v-model="filter.from" type="date" required /></label>
        <label>结束日期（不含）<input v-model="filter.to" type="date" required /></label>
        <label>教室（留空查询全部）<RoomChoice v-model="filter.roomId" /></label>
        <button class="csp-btn" :disabled="loading">查询统计</button>
      </form>
      <p v-if="error" role="alert" class="m1-error">{{ error }}</p>
      <p v-if="loading" role="status">查询中…</p>
      <template v-if="statistics">
        <p>{{ statistics.from }} 至 {{ statistics.to }}（不含） · {{ statistics.timezone }}</p>
        <p v-if="!statistics.rooms.length">暂无未注销教室。</p>
        <article v-for="room in statistics.rooms" :key="room.roomId" class="csp-card">
          <h3><RoomLabel :room-id="room.roomId" /></h3>
          <dl class="m1-metrics">
            <div><dt>预约利用率</dt><dd>{{ rate(room.utilizationRate, true) }}</dd></div>
            <div><dt>开放座位小时</dt><dd>{{ room.openSeatHours }}</dd></div>
            <div><dt>有效预约座位小时</dt><dd>{{ room.reservedSeatHours }}</dd></div>
            <div><dt>周转率（完成预约 / 开放座位）</dt><dd>{{ rate(room.turnoverRate) }}</dd></div>
            <div><dt>开始于区间内的完成预约</dt><dd>{{ room.completedReservations }}</dd></div>
            <div><dt>至少开放一次的在用座位</dt><dd>{{ room.activeSeatCount }}</dd></div>
            <div><dt>区间内发生的违约</dt><dd>{{ room.violationCount }}</dd></div>
          </dl>
          <h3>按上海本地小时累计的有效预约座位小时</h3>
          <div class="peak-chart" aria-label="预约高峰小时图">
            <div v-for="peak in room.peakHours" :key="peak.hour"><span>{{ peak.hour }} 时</span>
              <meter :value="peak.reservedSeatHours" :max="Math.max(1, ...room.peakHours.map(p => p.reservedSeatHours))">{{ peak.reservedSeatHours }}</meter>
              <strong>{{ peak.reservedSeatHours }}</strong></div>
          </div>
          <p v-if="!room.peakHours.length">暂无非零小时。</p>
          <ul><li v-for="peak in room.peakHours" :key="peak.hour">{{ peak.hour }} 时：{{ peak.reservedSeatHours }} 座位小时</li></ul>
        </article>
      </template>
      <details><summary>统计口径</summary>
        <p>有效预约为 RESERVED、CHECKED_IN、COMPLETED，与计划开放窗口相交并按座位合并重叠。
          临时阻断不减少计划开放小时。周转与违约事件按原记录教室归属，包含已停用座位。
          零分母的比率由服务端返回空值。</p>
        <p>预约利用率反映已预约时间，并不等于实际在场或签到使用率。所有总量由服务端计算，图表只呈现返回结果。</p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.peak-chart { display: grid; gap: .4rem; }
.peak-chart > div { display: grid; grid-template-columns: 3rem minmax(0,1fr) 4rem; gap: .7rem; align-items: center; }
meter { width: 100%; height: 1.2rem; accent-color: var(--csp-accent); }
</style>
