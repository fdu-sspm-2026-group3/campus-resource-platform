<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { http } from '@/shared/api/http'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import PersonLabel from '@/shared/components/PersonLabel.vue'
import BusinessPeople from '@/shared/components/BusinessPeople.vue'
import { actionLabel } from '@/shared/workspace/labels'
import { statusLabels, categoryLabels } from './repairApi'
import { useTicketWorkflow } from './workflow'
import { rememberList, restoreList, restoreScroll } from '@/shared/navigation/list-state'
const model = useTicketWorkflow()
const route = useRoute()
const { items, total, page, filter, queue, detail, records, note, repairNote, reason, score, comment,
  loading, busy, error, notice, readAllowed } = model
const confirmingStart = ref(false)
const estimating = ref(false)
const estimate = ref<number | null>(null)
let impactRevision = 0
function closeImpact() {
  impactRevision++
  confirmingStart.value = false
  estimating.value = false
  estimate.value = null
}
async function openImpact() {
  const row = detail.value
  if (!row || !model.can('start')) return
  const revision = ++impactRevision
  confirmingStart.value = true
  estimating.value = true
  estimate.value = null
  try {
    const data = await http.get<{ ticketId: number; roomId: number; reservationCount?: number; checkedAt?: string }>(
      `/api/m3/v1/tickets/${row.ticketId}/start-impact`)
    if (revision === impactRevision && detail.value === row && model.can('start')
      && data.ticketId === row.ticketId && data.roomId === row.roomId
      && typeof data.reservationCount === 'number' && Number.isSafeInteger(data.reservationCount)
      && data.reservationCount >= 0 && data.checkedAt && Number.isFinite(Date.parse(data.checkedAt))) {
      estimate.value = data.reservationCount
    }
  } catch {
    // 只读预估失败不会代替开工接口的实际检查。
  } finally { if (revision === impactRevision) estimating.value = false }
}
const roomState = computed(() => {
  const ticket = detail.value
  if (!ticket) return ''
  if (ticket.status === 'ACCEPTED') return ticket.roomBlockActive
    ? '已验收，正在等待解除本工单的维修占用。'
    : '本工单的维修占用已解除；教室仍受其他预约和开放安排限制。'
  if (ticket.status === 'COMPLETED') return ticket.roomBlockActive
    ? '已完工，等待上报人验收；整间教室仍暂停使用。'
    : '已完工，等待上报人验收；暂停使用状态尚未确认，请刷新详情。'
  if (ticket.status === 'IN_REPAIR') return ticket.roomBlockActive
    ? '维修中，整间教室已暂停使用。'
    : '维修中，暂停使用状态尚未确认，请刷新详情。'
  return '本工单尚未造成维修占用。'
})
watch(detail, closeImpact, { flush: 'sync' })
function closeDetail() { if (!busy.value) detail.value = null }
function filterChanged() { page.value = 0; void model.load() }
function move(delta: number) { page.value += delta; void model.load() }
function openQuery() { const id = Number(route?.query.ticketId); if (Number.isSafeInteger(id) && id > 0) void model.open(id) }
onMounted(() => {
  const state = restoreList('ticket')
  if (state) { page.value = state.page; filter.value = state.filter; if (state.queue) queue.value = state.queue }
  void model.load().then(() => restoreScroll('ticket')); openQuery()
})
watch(() => route?.query.ticketId, openQuery)
onBeforeUnmount(() => {
  closeImpact()
  rememberList('ticket', { page: page.value, filter: filter.value, queue: queue.value, scroll: typeof window === 'undefined' ? 0 : window.scrollY })
  model.dispose()
})
defineExpose({ refresh: model.load })
</script>

<template>
  <section class="repair__card tw">
    <header class="tw__head">
      <h2>我的相关工单</h2>
      <button type="button" :disabled="loading || !readAllowed" @click="model.load()">刷新工单</button>
    </header>
    <p v-if="!readAllowed">当前账号没有工单查看权限。<RouterLink to="/student/account">查看身份与权限帮助</RouterLink></p>
    <template v-else>
      <label>状态
        <select v-model="filter" @change="filterChanged">
          <option value="">全部</option>
          <option v-for="(label, value) in statusLabels" :key="value" :value="value">{{ label }}</option>
        </select>
      </label>
      <label>工单范围<select v-model="queue" @change="filterChanged">
        <option value="assigned">派给我的维修</option><option value="reported">我上报的故障</option>
        <option value="related">全部相关工单</option></select></label>
      <p v-if="error" role="alert" class="repair__error">{{ error }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="loading">加载中…</p>
      <p v-else-if="!items.length && !error">{{ filter ? '没有符合该状态的工单。' : '没有相关工单。可在上方上报，或切换工单范围。' }}
        <button v-if="filter" @click="filter = ''; filterChanged()">清除状态筛选</button></p>
      <button v-if="error && !loading" @click="model.load()">重试工单列表</button>
      <ul class="tw__list">
        <li v-for="item in items" :key="item.ticketId">
          <button type="button" @click="model.open(item.ticketId)">{{ item.ticketNo }} · {{ statusLabels[item.status] }}</button>
          <p><RoomLabel :room-id="item.roomId" /> · {{ categoryLabels[item.category] }} · {{ item.description }}</p>
        </li>
      </ul>
      <nav class="tw__head" aria-label="工单分页">
        <button type="button" :disabled="loading || page === 0" @click="move(-1)">上一页</button>
        <span>第 {{ page + 1 }} 页，共 {{ total }} 张</span>
        <button type="button" :disabled="loading || (page + 1) * model.pageSize >= total" @click="move(1)">下一页</button>
      </nav>
      <DetailDialog v-if="detail" :title="detail.ticketNo" @close="closeDetail">
        <BusinessPeople kind="ticket" :record-id="detail.ticketId">
        <header class="tw__head"><h3>{{ detail.ticketNo }}</h3>
          <button type="button" :disabled="busy" @click="model.open(detail.ticketId)">刷新详情</button>
        </header>
        <p>{{ statusLabels[detail.status] }} · <RoomLabel :room-id="detail.roomId" /></p>
        <p>{{ detail.description }}</p>
        <p>上报人：<PersonLabel :person-id="detail.reporterId" /> · 处理人：
          <PersonLabel v-if="detail.assigneeId" :person-id="detail.assigneeId" /><span v-else>等待派单</span></p>
        <p v-if="detail.repairNote">维修说明：{{ detail.repairNote }}</p>
        <div v-if="detail.rating" class="csp-callout">
          <strong>已评价 · {{ detail.rating.score }} 星</strong>
          <p>{{ detail.rating.comment || '未填写文字评价' }}</p>
          <p>{{ new Date(detail.rating.createdAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}</p>
        </div>
        <p role="status">{{ roomState }}</p>
        <p v-if="notice" role="status">{{ notice }}</p>
        <p v-if="error" class="repair__error" role="alert">{{ error }}</p>
        <fieldset :disabled="busy">
          <template v-if="model.can('start')">
            <label>接单备注（可选）<input v-model="note" maxlength="500" /></label>
            <button v-if="!confirmingStart" type="button" @click="openImpact">接单并开工</button>
            <div v-else class="csp-callout" aria-label="开工影响">
              <p>开工会暂停整间教室的座位预约，并取消受影响的有效座位预约，学生不计违约。</p>
              <p role="status" v-if="estimating">正在查询受影响的预约…</p>
              <p role="status" v-else-if="estimate !== null">预计影响 {{ estimate }} 笔预约，以实际开工时为准。</p>
              <p role="status" v-else>暂时无法确认受影响的预约数，以实际开工时为准。</p>
              <p>完工后仍需上报人验收才解除本工单的维修占用。</p>
              <button type="button" @click="model.operate('start')">确认开工</button>
              <button type="button" @click="closeImpact">返回</button>
            </div>
          </template>
          <template v-if="model.can('complete')"><label>维修说明<textarea v-model="repairNote" rows="3" maxlength="2000" /></label>
            <button type="button" @click="model.operate('complete')">提交完工</button></template>
          <template v-if="model.can('accept')"><label>验收备注（可选）<input v-model="note" maxlength="500" /></label>
            <button type="button" @click="model.operate('accept')">验收通过</button>
            <label>退回原因<textarea v-model="reason" rows="3" maxlength="500" /></label>
            <button type="button" @click="model.operate('reject')">退回维修</button></template>
          <template v-if="model.can('cancel')"><label>取消原因（可选）<input v-model="reason" maxlength="500" /></label>
            <button type="button" @click="model.operate('cancel')">取消本人工单</button></template>
          <template v-if="model.can('rating')"><label>评分<select v-model.number="score">
            <option v-for="value in 5" :key="value" :value="value">{{ value }} 星</option></select></label>
            <label>评价（可选）<textarea v-model="comment" rows="3" maxlength="500" /></label>
            <button type="button" @click="model.operate('rating')">提交评价</button></template>
        </fieldset>
        <h3>流转时间线</h3>
        <ol><li v-for="(record, index) in records" :key="index">
          {{ new Date(record.occurredAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }} · {{ actionLabel(record.action) }}
          · <PersonLabel v-if="record.operatorId" :person-id="record.operatorId" /><span v-else>系统</span> {{ record.note }}
        </li></ol>
        </BusinessPeople>
      </DetailDialog>
    </template>
  </section>
</template>

<style scoped>
.tw { margin-top: 1rem; overflow-wrap: anywhere; }
.tw__head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: .5rem; }
.tw__list { padding: 0; list-style: none; }
.tw__list li, .tw__detail { border-top: 1px solid var(--csp-border); padding-top: .7rem; margin-top: .7rem; }
label { display: grid; gap: .35rem; margin: .7rem 0; }
input, textarea, select { box-sizing: border-box; max-width: 100%; width: 100%; padding: .55rem; font: inherit; }
button { max-width: 100%; padding: .55rem .7rem; font: inherit; cursor: pointer; }
button:disabled { cursor: default; opacity: .6; }
fieldset { min-width: 0; border: 0; padding: 0; }
ol { padding-left: 1.2rem; }
</style>
