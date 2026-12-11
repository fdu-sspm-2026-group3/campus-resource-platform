<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { mayVisit, workspaces } from '@/shared/auth/policy'
import { checkinState, checkinLabels, formatRange, formatTime, type BookingPage } from '@/student/seat/seatApi'
import { statusLabel, currentChain, type Booking as Application } from '@/student/room-booking/types'
import { statusLabels, type FaultCategory } from '@/student/repair/repairApi'
import { deadlineLabel } from './deadline'
const route = useRoute()
const profile = identitySession.profile
const view = computed(() => profile.value ? (workspaces(profile.value).find(v => v.key === route.query.view)
  ?? workspaces(profile.value)[0]!) : { key: 'personal', label: '我的日常' })
type Task = { key: string; title: string; body: string; deadline?: string; path: string; action: string }
const tasks = ref<Task[]>([]), errors = ref<string[]>([]), loading = ref(false)
const links = [
  { path: '/student/seat', title: '找一个座位', body: '选择时段与插座，预约下一段专注时间。' },
  { path: '/student/booking', title: '我的安排', body: '查看预约、签到和再次预约。' },
  { path: '/student/room-booking', title: '教室申请', body: '申请活动空间并跟进审批进度。' },
  { path: '/student/repair', title: '报修与维修', body: '上报问题、处理维修或验收结果。' },
  { path: '/admin/room', title: '审批待办', body: '处理当前指派给你的审批节点。' },
  { path: '/admin/ticket', title: '维修调度', body: '派单、维护人员范围并处理异常。' },
  { path: '/admin/seat', title: '空间管理', body: '维护教室、座位和开放安排。' },
  { path: '/admin/operations/statistics', title: '运营概览', body: '了解预约利用与高峰时段。' },
  { path: '/admin/identity', title: '账号与配置', body: '核验院系、维护权限与系统参数。' },
]
const viewPaths: Record<string, string[]> = {
  personal: ['/student/seat', '/student/booking', '/student/room-booking', '/student/repair'],
  approval: ['/admin/room', '/student/room-booking'],
  repair: ['/student/repair'],
  management: ['/admin/ticket', '/admin/seat', '/admin/operations/statistics', '/admin/identity', '/admin/room'],
}
const available = computed(() => profile.value
  ? links.filter(l => viewPaths[view.value.key]?.includes(l.path) && mayVisit(profile.value!, l.path)) : [])
let generation = 0, alive = true
async function load() {
  const p = profile.value, run = ++generation
  if (!p) return
  loading.value = true; errors.value = []; tasks.value = []
  const has = (code: string) => p.permissions.includes(code)
  const queries: { label: string; get: () => Promise<Task[]> }[] = []
  if (has('SEAT_BOOK') && view.value.key === 'personal') queries.push({ label: '当前预约', get: async () => {
    const now = Date.now(), from = new Date(now).toISOString(), to = new Date(now + 30 * 86400000).toISOString()
    const result = await http.get<BookingPage>('/api/m1/v1/reservations?' + new URLSearchParams({ from, to, size: '100' }))
    return result.items.filter(b => ['RESERVED', 'CHECKED_IN'].includes(b.status)).sort((a, b) => a.timeFrom.localeCompare(b.timeFrom)).slice(0, 3).map(b => ({
      key: 'seat' + b.reservationId, title: b.roomName + ' · ' + b.seatNo, body: formatRange(b.timeFrom, b.timeTo),
      deadline: b.status === 'RESERVED' ? checkinLabels[checkinState(b, now)] + ' · 截止 ' + formatTime(b.checkinDeadline) : '已签到，安心使用',
      path: b.status === 'RESERVED' && checkinState(b, now) === 'open'
        ? '/student/checkin?reservationId=' + b.reservationId : '/student/booking?reservationId=' + b.reservationId,
      action: b.status === 'RESERVED' && checkinState(b, now) === 'open' ? '立即签到' : '查看预约',
    }))
  } })
  if (view.value.key === 'approval' && has('ROOM_BOOKING_APPROVE') || view.value.key === 'personal' && has('ROOM_BOOKING_SUBMIT')) queries.push({ label: '教室申请', get: async () => {
    const params = new URLSearchParams({ page: '1', pageSize: '100' })
    const approval = view.value.key === 'approval'
    if (approval) params.set('pendingForMe', 'true')
    if (!approval) params.set('applicantId', String(p.id))
    const result = await http.get<{ items: Application[] }>('/api/m2/v2/room-bookings?' + params)
    return result.items.filter(b => approval
      ? currentChain(b).some(n => n.level === b.currentLevel && n.status === 'PENDING' && (n.assignedApproverId ?? n.approverId) === p.id)
      : b.status.startsWith('PENDING_L') || b.status.startsWith('CANCEL_PENDING') || b.syncStatus === 'PENDING').slice(0, 5).map(b => ({
        key: 'room' + b.bookingId, title: b.purpose, body: statusLabel(b.status),
        deadline: currentChain(b).find(n => n.level === b.currentLevel)?.deadlineAt
          ? '当前节点截止 ' + deadlineLabel(currentChain(b).find(n => n.level === b.currentLevel)!.deadlineAt!, Date.now()) : undefined,
        path: (approval ? '/admin/room' : '/student/room-booking') + '?bookingId=' + b.bookingId,
        action: approval ? '处理审批' : '查看进度',
      }))
  } })
  if (has('TICKET_READ') && ['personal', 'repair'].includes(view.value.key)) queries.push({ label: '工单待办', get: async () => {
    type Ticket = { ticketId: number; ticketNo: string; status: keyof typeof statusLabels; description: string; category: FaultCategory }
    const result = await http.get<{ items: Ticket[] }>('/api/m3/v1/tickets?page=0&size=100&ownScope=' + (view.value.key === 'repair' ? 'assigned' : 'reported'))
    return result.items.filter(t => view.value.key === 'repair'
      ? ['DISPATCHED', 'IN_REPAIR'].includes(t.status) : t.status === 'COMPLETED').slice(0, 5).map(t => ({
        key: 'ticket' + t.ticketId, title: t.description, body: t.ticketNo + ' · ' + statusLabels[t.status],
        path: '/student/repair?ticketId=' + t.ticketId, action: t.status === 'COMPLETED' ? '验收或返修' : '处理维修',
      }))
  } })
  if (view.value.key === 'management') {
    if (has('TICKET_MANAGE')) queries.push({ label: '待派单', get: async () => {
      const result = await http.get<{ total: number }>('/api/m3/v1/tickets?status=REPORTED&page=0&size=1')
      return result.total ? [{ key: 'dispatch', title: '待派单', body: `${result.total} 张工单等待安排处理人`,
        path: '/admin/ticket', action: '安排维修人员' }] : []
    } })
    if (has('TICKET_MANAGE')) queries.push({ label: '工单同步', get: async () => {
      const result = await http.get<{ total: number }>('/api/m3/v1/outbox')
      return result.total ? [{ key: 'ticket-sync', title: '工单同步', body: `${result.total} 条外发记录待确认或处理`,
        path: '/admin/ticket', action: '查看同步详情' }] : []
    } })
    if (has('IDENTITY_MANAGE')) queries.push({ label: '申请同步', get: async () => {
      const result = await http.get<{ items: unknown[] }>('/api/m2/v2/compensations')
      return result.items.length ? [{ key: 'room-sync', title: '申请同步', body: `当前返回 ${result.items.length} 条待处理记录`,
        path: '/admin/room', action: '查看申请同步' }] : []
    } })
  }
  const results = await Promise.allSettled(queries.map(q => q.get()))
  if (!alive || run !== generation || p.id !== profile.value?.id) return
  results.forEach((r, i) => {
    if (r.status === 'fulfilled') tasks.value.push(...r.value)
    else errors.value.push(queries[i]!.label + '暂不可用，请从对应入口重试。')
  })
  loading.value = false
}
watch(() => route.query.view, () => void load())
onMounted(() => void load())
onBeforeUnmount(() => { alive = false; generation++ })
</script>
<template>
  <section v-if="profile" class="workspace-home">
    <div class="workspace-welcome"><div><h2>{{ profile.displayName }}，欢迎回来</h2>
      <p>{{ view.label }} · 先完成下一件事，再安排新的计划。</p></div>
      <button class="csp-btn" :disabled="loading" @click="load">刷新待办</button></div>
    <p v-if="!profile.departmentId && profile.permissions.includes('SEAT_BOOK') && view.key === 'personal'" class="csp-callout">
      院系尚未登记。首次查找座位前，请联系项目管理员核验院系，登记后重新登录。
      <RouterLink to="/student/account">查看账号与办理说明</RouterLink>
    </p>
    <p v-if="loading" role="status">正在整理你的待办…</p>
    <p v-for="error in errors" :key="error" role="alert" class="csp-callout">{{ error }}</p>
    <h3>接下来要做</h3>
    <p v-if="!loading && !tasks.length && !errors.length" class="csp-empty">暂时没有待办，可以从下面的入口开始。管理配置和异常请进入对应模块查看。</p>
    <div class="workspace-grid"><article v-for="task in tasks" :key="task.key" class="csp-card workspace-task">
      <h3>{{ task.title }}</h3><p>{{ task.body }}</p><strong v-if="task.deadline">{{ task.deadline }}</strong>
      <RouterLink :to="task.path" class="csp-btn csp-btn-primary">{{ task.action }} →</RouterLink>
    </article></div>
    <p class="csp-muted">首页展示最近记录中的待办摘要，完整记录及数量请进入对应模块。</p>
    <h3>常用入口</h3><div class="workspace-grid"><RouterLink v-for="link in available" :key="link.path" :to="link.path" class="csp-card workspace-link">
      <h3>{{ link.title }} <span>↗</span></h3><p>{{ link.body }}</p></RouterLink></div>
  </section>
</template>
