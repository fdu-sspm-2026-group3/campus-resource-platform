<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute } from 'vue-router'
import FormErrors from '@/shared/components/FormErrors.vue'
import { useSessionDraft, beforeUnload } from '@/shared/forms/drafts'
import { loadOwnPreferences } from '@/shared/account/preferences'
import type { Booking } from './types'
import { rememberList, restoreList, restoreScroll } from '@/shared/navigation/list-state'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import { applicationInterval, useRoomBooking } from './model'
import { campusTime, PAGE_SIZE, cancellable, statuses, statusLabel } from './types'
import Detail from './Detail.vue'
import './booking.css'
const model = useRoomBooking()
const route = useRoute()
function openQuery() { const id = Number(route?.query.bookingId); if (Number.isSafeInteger(id) && id > 0) void model.open(id) }
const { form, rooms, selectedRoom, preview, previewError, previewBusy,
  opening, openingError, openingBusy,
  items, total, page, filter, detail, records, busy, loading, error, notice, roomError, canSubmit } = model
const hours = Array.from({ length: 24 }, (_, hour) => String(hour).padStart(2, '0'))
const submitted = ref(false), reviewing = ref(false), cancellation = ref<Booking | null>(null)
const roomQuery = ref(''), contactHint = ref(''), readingContact = ref(false)
const choices = computed(() => rooms.value.filter(room =>
  `${room.name} ${room.location}`.toLowerCase().includes(roomQuery.value.trim().toLowerCase())))
const draft = useSessionDraft('room-booking', form, ['roomId', 'date', 'fromHour', 'toHour', 'purpose', 'expectedAttendees'])
const { available: draftAvailable, dirty: draftDirty } = draft
const stopUnload = beforeUnload(draftDirty)
const issues = computed(() => {
  if (!submitted.value) return []
  const values = []
  if (!form.roomId) values.push({ id: 'application-room', label: '教室', message: '请选择教室。' })
  if (!applicationInterval(form.date, form.fromHour, form.toHour)) values.push({ id: 'application-date', label: '时段', message: '请选择日期，结束时间须晚于开始时间。' })
  if (!form.purpose.trim()) values.push({ id: 'application-purpose', label: '用途', message: '请说明用途。' })
  if (!Number.isInteger(form.expectedAttendees) || form.expectedAttendees < 1 || selectedRoom.value?.capacity && form.expectedAttendees > selectedRoom.value.capacity)
    values.push({ id: 'application-attendees', label: '人数', message: '人数须为正整数且不超过教室容量。' })
  if (!form.contactPhone.trim()) values.push({ id: 'application-phone', label: '联系电话', message: '请填写联系电话。' })
  return values
})
function review() {
  submitted.value = true
  if (issues.value.length || busy.value) return
  detail.value = null
  reviewing.value = true
  if (!preview.value && !previewBusy.value) void model.checkPreview()
}
async function confirmSubmission() {
  await model.submit()
  if (notice.value) { reviewing.value = false; draft.discard() }
}
async function useContact() {
  if (readingContact.value) return
  const previousPhone = form.contactPhone
  readingContact.value = true
  contactHint.value = ''
  const own = await loadOwnPreferences()
  readingContact.value = false
  if (previousPhone !== form.contactPhone) return
  if (own?.phone) form.contactPhone = own.phone
  else contactHint.value = '未能读取个人资料中的手机号，请手动填写。'
}
async function confirmCancellation() {
  if (!cancellation.value) return
  await model.cancel(cancellation.value)
  if (!error.value) cancellation.value = null
}
onBeforeRouteLeave(() => !draftDirty.value || window.confirm('申请尚未提交。离开后可在本次登录期间恢复草稿，确认离开？'))
onBeforeUnmount(() => { draft.dispose(); stopUnload() })
onMounted(() => {
  const state = restoreList('application')
  if (state) { page.value = state.page; filter.value = state.filter }
  void model.load().then(() => restoreScroll('application')); void model.loadRooms(); openQuery()
})
watch(() => route?.query.bookingId, openQuery)
watch(() => [form.roomId, form.date], () => void model.loadWindows())
onBeforeUnmount(() => {
  rememberList('application', { page: page.value, filter: filter.value, scroll: typeof window === 'undefined' ? 0 : window.scrollY })
  model.dispose()
})
function changePage(delta: number) { page.value += delta; void model.load() }
function changeFilter() { page.value = 1; void model.load() }
</script>
<template>
  <section class="m2-page">
    <h2>整教室申请</h2>
    <p>申请提交后等待指定审批人处理；时间采用北京时间，时长上限由所选教室配置决定。</p>
    <p v-if="error" class="m2-error" role="alert">{{ error }}</p>
    <p v-if="notice" class="m2-notice" role="status">{{ notice }}</p>
    <form v-if="canSubmit" class="m2-panel m2-form" novalidate @submit.prevent="review">
      <h2>提交申请</h2>
      <div v-if="draftAvailable" class="draft-banner"><span>有一份未提交的申请。恢复后请重新填写联系电话。</span>
        <button type="button" class="csp-btn" :disabled="busy" @click="draft.restore">恢复草稿</button>
        <button type="button" class="csp-btn" :disabled="busy" @click="draft.discard">丢弃草稿</button></div>
      <FormErrors :issues="issues" />
      <p v-if="roomError" class="m2-error" role="alert">{{ roomError }} <button type="button" class="csp-btn" @click="model.loadRooms">重试</button></p>
      <fieldset :disabled="busy">
        <label>搜索教室<input v-model="roomQuery" type="search" placeholder="名称或楼栋位置" /></label>
        <label>教室<select id="application-room" v-model="form.roomId" required><option :value="0" disabled>请选择教室</option>
          <option v-for="room in choices" :key="room.roomId" :value="room.roomId">{{ room.name }} · {{ room.location }}</option></select></label>
        <label>日期<input id="application-date" v-model="form.date" type="date" required /></label>
        <div class="m2-time-fields">
          <label>开始时间<select v-model="form.fromHour"><option v-for="hour in hours" :key="hour" :value="hour">{{ hour }}:00</option></select></label>
          <label>结束时间<select v-model="form.toHour"><option v-for="hour in hours" :key="hour" :value="hour">{{ hour }}:00</option>
            <option value="24">24:00（次日 00:00）</option></select></label>
        </div>
        <label>用途（必填）<textarea id="application-purpose" v-model="form.purpose" placeholder="例如：课程讨论、社团活动（必填）" required /></label>
        <label>预计人数<input id="application-attendees" v-model.number="form.expectedAttendees" type="number" min="1" step="1" required /></label>
        <div class="m2-contact">
          <label>联系电话<input id="application-phone" v-model="form.contactPhone" type="tel" autocomplete="tel" required @input="contactHint = ''" /></label>
          <button type="button" class="csp-btn" :disabled="readingContact" @click="useContact">{{ readingContact ? '正在读取…' : '使用个人资料中的电话' }}</button>
          <small v-if="contactHint" role="status">{{ contactHint }}</small>
        </div>
        <div class="csp-callout" v-if="selectedRoom">
          <strong>{{ selectedRoom.name }} · {{ selectedRoom.location }}</strong>
          <p>容量 {{ selectedRoom.capacity ?? '暂不可读' }} 人 · {{ selectedRoom.visibility === 'DEPARTMENT' ? '院系空间' : '校级空间' }} · {{ selectedRoom.roomType }}</p>
          <p v-if="openingBusy" role="status">正在读取所选日期的开放安排…</p>
          <p v-if="openingError" role="alert">{{ openingError }} <button type="button" @click="model.loadWindows">重试</button></p>
          <p v-if="opening">当日计划开放：{{ opening.windows.length ? opening.windows.map(w => `${w.from}–${w.to}`).join('、') : '关闭' }}
            <span v-if="opening.exceptionReason"> · {{ opening.exceptionReason }}</span>。实际冲突由预检与提交确认。</p>
          <button type="button" class="csp-btn" :disabled="previewBusy" @click="model.checkPreview">{{ previewBusy ? '检查中…' : '检查时段与审批流程' }}</button>
          <p v-if="previewError" role="alert">{{ previewError }}</p>
          <template v-if="preview"><p>当前时段可申请，最长 {{ preview.maxMinutes }} 分钟。预检不占用资源，提交时再次校验。</p>
            <p v-if="preview.ruleVersion">审批规则版本 #{{ preview.ruleVersion }}</p>
            <p v-else-if="preview.legacyVersion">教室单级流程版本 #{{ preview.legacyVersion }}</p>
            <ol><li v-for="node in preview.approvalChain" :key="node.level">第 {{ node.level }} 级 ·
              {{ node.approverDisplayName || `审批人 #${node.approverId}（姓名未确认）` }} · {{ node.timeoutMinutes }} 分钟处理期限</li></ol></template>
        </div>
        <button class="csp-btn csp-btn-primary" type="submit">{{ busy ? '提交中…' : '核对申请' }}</button>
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
      <p v-if="loading" role="status">加载中…</p>
      <p v-else-if="!items.length && !error">{{ filter ? '没有符合该状态的申请。' : '暂无申请，可从上方开始创建。' }}
        <button v-if="filter" class="csp-btn" @click="filter = ''; changeFilter()">清除筛选</button></p>
      <ul class="m2-list"><li v-for="booking in items" :key="booking.bookingId">
        <div class="m2-record-head">
          <strong>{{ rooms.find(r => r.roomId === booking.roomId)?.name ?? `教室 #${booking.roomId}` }}</strong>
          <span>{{ statusLabel(booking.status) }}</span>
        </div>
        <p>{{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }} · {{ booking.purpose }}</p>
        <p v-if="booking.syncStatus === 'DEAD'">教室占用尚未确认，请联系管理员。</p>
        <p v-else-if="booking.syncStatus === 'PENDING' && booking.status !== 'APPROVAL_PENDING_SYNC'">正在更新教室占用，请稍后查看。</p>
        <div class="m2-actions"><button class="csp-btn" @click="model.open(booking.bookingId)">详情与时间线</button>
          <button v-if="cancellable(booking) && canSubmit" class="csp-btn" :disabled="busy" @click="cancellation = booking">{{ booking.status === 'APPROVED' ? '申请撤销（需审批）' : '撤销申请' }}</button></div>
      </li></ul>
      <div class="m2-actions"><button class="csp-btn" :disabled="loading || page === 1" @click="changePage(-1)">上一页</button>
        <span>第 {{ page }} 页 · 共 {{ total }} 条</span><button class="csp-btn" :disabled="loading || page * PAGE_SIZE >= total" @click="changePage(1)">下一页</button></div>
    </section>
    <DetailDialog v-if="detail && !reviewing" title="教室申请进度" @close="detail = null">
      <Detail :booking="detail" :records="records" @refresh="model.open(detail.bookingId)" />
    </DetailDialog>
    <DetailDialog v-if="reviewing" title="核对申请信息" @close="!busy && (reviewing = false)">
      <dl><dt>教室</dt><dd>{{ selectedRoom?.name }} · {{ selectedRoom?.location }}</dd><dt>日期与时段</dt><dd>{{ form.date }} {{ form.fromHour }}:00–{{ form.toHour }}:00（北京时间）</dd>
        <dt>用途与人数</dt><dd>{{ form.purpose }} · {{ form.expectedAttendees }}人</dd><dt>联系电话</dt><dd>{{ form.contactPhone }}</dd></dl>
      <p>提交后等待审批；预检不占用资源，实际流程以提交时保存的快照为准。</p>
      <p v-if="previewBusy" role="status">正在检查时段和审批流程…</p>
      <p v-else-if="previewError" role="alert">{{ previewError }}
        <button class="csp-btn" type="button" @click="model.checkPreview">重新预检</button>
      </p>
      <template v-else-if="preview?.bookable">
        <h3>当前匹配的审批流程</h3>
        <p v-if="preview.ruleVersion">审批规则版本 #{{ preview.ruleVersion }}</p>
        <p v-else-if="preview.legacyVersion">教室单级流程版本 #{{ preview.legacyVersion }}</p>
        <ol><li v-for="node in preview.approvalChain" :key="node.level">
          第 {{ node.level }} 级 · {{ node.approverDisplayName || `审批人 #${node.approverId}（姓名未确认）` }} · {{ node.timeoutMinutes }} 分钟处理期限
        </li></ol>
        <p>提交后可在申请详情查看实际分派人员。</p>
      </template>
      <p v-if="error" role="alert">{{ error }}</p>
      <button class="csp-btn csp-btn-primary" :disabled="busy || previewBusy || !preview?.bookable" :aria-busy="busy" @click="confirmSubmission">确认提交</button>
      <button class="csp-btn" :disabled="busy" @click="reviewing = false">返回修改</button>
    </DetailDialog>
    <DetailDialog v-if="cancellation" title="确认撤销申请" @close="cancellation = null">
      <p>{{ cancellation.status === 'APPROVED' ? '撤销需要逐级审批。在末级通过且释放同步确认前，原教室占用仍保留。' : '撤销后停止后续审批；已保存的申请历史仍可查看。' }}</p>
      <p v-if="error" role="alert">{{ error }}</p><button class="csp-btn" :disabled="busy" @click="confirmCancellation">确认撤销</button>
    </DetailDialog>
  </section>
</template>
<style scoped>
.m2-form fieldset { grid-template-columns: minmax(0, 1fr); gap: .85rem; }
.m2-time-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: .75rem; }
.m2-contact { display: grid; gap: .4rem; justify-items: start; }
.m2-contact label { width: 100%; }
.m2-list > li { border: 1px solid var(--csp-border); border-radius: var(--csp-radius); padding: .9rem; }
.m2-record-head { display: flex; justify-content: space-between; align-items: baseline; gap: .5rem; flex-wrap: wrap; }
.m2-record-head span { background: #edf4f0; padding: .2rem .55rem; border-radius: 1rem; }
@media (max-width: 480px) { .m2-time-fields { grid-template-columns: minmax(0, 1fr); } }
</style>
