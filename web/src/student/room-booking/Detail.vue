<script setup lang="ts">
import { campusTime, statusLabel, syncLabels, type Booking, type TimelineRecord } from './types'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import PersonLabel from '@/shared/components/PersonLabel.vue'
import BusinessPeople from '@/shared/components/BusinessPeople.vue'
import { actionLabel, nodeLabel } from '@/shared/workspace/labels'
defineProps<{ booking: Booking; records: TimelineRecord[] }>()
defineEmits<{ refresh: [] }>()
</script>
<template>
  <section class="m2-panel">
    <BusinessPeople kind="room-booking" :record-id="booking.bookingId">
    <h2>申请 #{{ booking.bookingId }} <button class="csp-btn" @click="$emit('refresh')">刷新详情</button></h2>
    <p>{{ statusLabel(booking.status) }} · {{ syncLabels[booking.syncStatus] }}</p>
    <p><RoomLabel :room-id="booking.roomId" /> · {{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }}</p>
    <p>用途：{{ booking.purpose }} · 预计 {{ booking.expectedAttendees }} 人</p>
    <p>申请人：<PersonLabel :person-id="booking.applicantId" /></p>
    <p v-if="booking.syncStatus === 'PENDING'" role="status">操作已保存，资源同步待确认，请刷新详情查看实际进展。</p>
    <p v-if="booking.syncStatus === 'DEAD'" role="alert">同步重试已耗尽，请联系管理员处理；不要重新提交申请。</p>
    <p v-if="booking.ruleVersion">审批规则版本 #{{ booking.ruleVersion }}</p>
    <ul><li v-for="node in booking.approvalChain" :key="node.level">第 {{ node.level }} 级 · <PersonLabel :person-id="node.assignedApproverId ?? node.approverId" permission="ROOM_BOOKING_APPROVE" /> · {{ nodeLabel(node.status) }}
      <span v-if="node.timeoutMinutes"> · 超时 {{ node.timeoutMinutes }} 分钟</span><span v-if="node.deadlineAt"> · 截止 {{ campusTime(node.deadlineAt) }}</span></li></ul>
    <template v-if="booking.cancellationChain?.length"><h3>撤销审批链</h3>
      <p>原占用保留至撤销末级通过，拒绝或超时保留已批准申请。</p>
      <ul><li v-for="node in booking.cancellationChain" :key="node.level">第 {{ node.level }} 级 · <PersonLabel :person-id="node.assignedApproverId ?? node.approverId" permission="ROOM_BOOKING_APPROVE" /> · {{ nodeLabel(node.status) }}
        <span v-if="node.deadlineAt"> · 截止 {{ campusTime(node.deadlineAt) }}</span></li></ul></template>
    <h3>审批时间线</h3>
    <ol><li v-for="record in records" :key="record.id">{{ campusTime(record.occurredAt) }} · {{ actionLabel(record.action) }}
      <span v-if="record.actorId"> · <PersonLabel :person-id="record.actorId" /></span><p v-if="record.opinion">{{ record.opinion }}</p></li></ol>
    </BusinessPeople>
  </section>
</template>
