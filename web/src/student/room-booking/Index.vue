<script setup lang="ts">
import { onMounted, onBeforeUnmount, watch } from 'vue'
import { useRoute } from 'vue-router'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import { useRoomBooking } from './model'
import { campusTime, PAGE_SIZE, cancellable, statuses, statusLabel, syncLabels } from './types'
import Detail from './Detail.vue'
import './booking.css'
const model = useRoomBooking()
const route = useRoute()
function openQuery() { const id = Number(route?.query.bookingId); if (Number.isSafeInteger(id) && id > 0) void model.open(id) }
const { form, rooms, selectedRoom, preview, previewError, previewBusy,
  opening, openingError, openingBusy,
  items, total, page, filter, detail, records, busy, loading, error, notice, roomError, canSubmit } = model
const hours = Array.from({ length: 24 }, (_, hour) => String(hour).padStart(2, '0'))
onMounted(() => { void model.load(); void model.loadRooms(); openQuery() })
watch(() => route?.query.bookingId, openQuery)
watch(() => [form.roomId, form.date], () => void model.loadWindows())
onBeforeUnmount(model.dispose)
function changePage(delta: number) { page.value += delta; void model.load() }
function changeFilter() { page.value = 1; void model.load() }
</script>
<template>
  <section class="m2-page">
    <h2>整教室申请</h2>
    <p>申请提交后等待指定审批人处理；时间采用北京时间，时长上限由所选教室配置决定。</p>
    <p v-if="error" class="m2-error" role="alert">{{ error }}</p>
    <p v-if="notice" class="m2-notice" role="status">{{ notice }}</p>
    <form v-if="canSubmit" class="m2-panel m2-form" @submit.prevent="model.submit">
      <h2>提交申请</h2>
      <p v-if="roomError" class="m2-error" role="alert">{{ roomError }} <button type="button" class="csp-btn" @click="model.loadRooms">重试</button></p>
      <fieldset :disabled="busy">
        <label>教室<select v-model="form.roomId" required><option :value="0" disabled>请选择教室</option>
          <option v-for="room in rooms" :key="room.roomId" :value="room.roomId">{{ room.name }} · {{ room.location }}</option></select></label>
        <label>日期<input v-model="form.date" type="date" required /></label>
        <label>开始时间<select v-model="form.fromHour"><option v-for="hour in hours" :key="hour" :value="hour">{{ hour }}:00</option></select></label>
        <label>结束时间<select v-model="form.toHour"><option v-for="hour in hours" :key="hour" :value="hour">{{ hour }}:00</option></select></label>
        <label class="m2-wide">用途<textarea v-model="form.purpose" required /></label>
        <label>预计人数<input v-model.number="form.expectedAttendees" type="number" min="1" step="1" required /></label>
        <label>联系电话<input v-model="form.contactPhone" type="tel" autocomplete="tel" required /></label>
        <div class="m2-wide csp-callout" v-if="selectedRoom">
          <strong>{{ selectedRoom.name }} · {{ selectedRoom.location }}</strong>
          <p>容量 {{ selectedRoom.capacity ?? '暂不可读' }} 人 · {{ selectedRoom.visibility === 'DEPARTMENT' ? '院系空间' : '校级空间' }} · {{ selectedRoom.roomType }}</p>
          <p v-if="openingBusy" role="status">正在读取所选日期的开放安排…</p>
          <p v-if="openingError" role="alert">{{ openingError }} <button type="button" @click="model.loadWindows">重试</button></p>
          <p v-if="opening">当日计划开放：{{ opening.windows.length ? opening.windows.map(w => `${w.from}–${w.to}`).join('、') : '关闭' }}
            <span v-if="opening.exceptionReason"> · {{ opening.exceptionReason }}</span>。实际冲突由预检与提交确认。</p>
          <button type="button" class="csp-btn" :disabled="previewBusy" @click="model.checkPreview">{{ previewBusy ? '检查中…' : '检查时段与审批流程' }}</button>
          <p v-if="previewError" role="alert">{{ previewError }}</p>
          <template v-if="preview"><p>当前时段可申请，最长 {{ preview.maxMinutes }} 分钟。预检不占用资源，提交时再次校验。</p>
            <ol><li v-for="node in preview.approvalChain" :key="node.level">第 {{ node.level }} 级 · {{ node.timeoutMinutes }} 分钟处理期限</li></ol></template>
        </div>
        <button class="csp-btn m2-wide" type="submit">{{ busy ? '提交中…' : '提交申请' }}</button>
      </fieldset>
    </form>
    <p v-else>当前账号没有整教室申请权限，可查看已有申请。</p>
    <section class="m2-panel">
      <h2>我的申请</h2>
      <div class="m2-actions">
        <label>状态<select v-model="filter" @change="changeFilter"><option value="">全部</option>
          <option v-for="status in statuses" :key="status" :value="status">{{ statusLabel(status) }}</option></select></label>
        <button class="csp-btn" :disabled="loading" @click="model.load">刷新列表</button>
      </div>
      <p v-if="loading" role="status">加载中…</p><p v-else-if="!items.length">暂无申请。</p>
      <ul class="m2-list"><li v-for="booking in items" :key="booking.bookingId">
        <strong>{{ rooms.find(r => r.roomId === booking.roomId)?.name ?? `历史教室 #${booking.roomId}` }} · {{ statusLabel(booking.status) }}</strong>
        <p>{{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }} · {{ booking.purpose }}</p>
        <p>{{ syncLabels[booking.syncStatus] }}</p>
        <div class="m2-actions"><button class="csp-btn" @click="model.open(booking.bookingId)">详情与时间线</button>
          <button v-if="cancellable(booking) && canSubmit" class="csp-btn" :disabled="busy" @click="model.cancel(booking)">{{ booking.status === 'APPROVED' ? '申请撤销（需审批）' : '撤销申请' }}</button></div>
      </li></ul>
      <div class="m2-actions"><button class="csp-btn" :disabled="loading || page === 1" @click="changePage(-1)">上一页</button>
        <span>第 {{ page }} 页 · 共 {{ total }} 条</span><button class="csp-btn" :disabled="loading || page * PAGE_SIZE >= total" @click="changePage(1)">下一页</button></div>
    </section>
    <DetailDialog v-if="detail" title="教室申请进度" @close="detail = null">
      <Detail :booking="detail" :records="records" @refresh="model.open(detail.bookingId)" />
    </DetailDialog>
  </section>
</template>
