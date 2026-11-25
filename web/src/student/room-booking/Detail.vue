<script setup lang="ts">
import { campusTime, statusLabel, syncLabels, type Booking, type TimelineRecord } from './types'
defineProps<{ booking: Booking; records: TimelineRecord[] }>()
defineEmits<{ refresh: [] }>()
</script>
<template>
  <section class="m2-panel">
    <h2>申请 #{{ booking.bookingId }} <button class="csp-btn" @click="$emit('refresh')">刷新详情</button></h2>
    <p>{{ statusLabel(booking.status) }} · {{ syncLabels[booking.syncStatus] }}</p>
    <p>教室 #{{ booking.roomId }} · {{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }}</p>
    <p>用途：{{ booking.purpose }} · 预计 {{ booking.expectedAttendees }} 人</p>
    <p v-if="booking.syncStatus === 'PENDING'" role="status">审批已保存，正在同步座位占用，请刷新详情查看进展。</p>
    <p v-if="booking.syncStatus === 'DEAD'" role="alert">同步重试已耗尽，请联系管理员处理；不要重新提交申请。</p>
    <ul><li v-for="node in booking.approvalChain" :key="node.level">第 {{ node.level }} 级 · 审批人 #{{ node.approverId }} · {{ node.status }}</li></ul>
    <h3>审批时间线</h3>
    <ol><li v-for="record in records" :key="record.id">{{ campusTime(record.occurredAt) }} · {{ record.action }}
      <span v-if="record.actorId"> · 操作人 #{{ record.actorId }}</span><p v-if="record.opinion">{{ record.opinion }}</p></li></ol>
  </section>
</template>
