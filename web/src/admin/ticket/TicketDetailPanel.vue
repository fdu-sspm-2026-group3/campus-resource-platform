<script setup lang="ts">
/**
 * 工单详情面板（G3-33 的一部分）
 *
 * Owner: G3（P5）
 * 后端：`GET /tickets/{id}`、`GET /tickets/{id}/timeline`、`POST /tickets/{id}:dispatch`
 *
 * 从列表页拆出来单独成组件，两个理由：
 *   1. 详情与派单是"针对一张单"的操作，列表是"针对一个集合"的浏览，
 *      写在一个文件里会让列表页在 500 行以后无法审查（R-23 / C-02）；
 *   2. 详情面板的加载版本控制与列表的互不干扰，合在一起时很容易
 *      用错那一份 `version`，表现为"点 A 显示 B 的详情"。
 *
 * 不做开工/完工/验收：那是维修人员与上报人的动作，管理员代点会让
 * "谁验收的"这条审计失去意义（REQ-M3-009 要求时间线能还原操作人）。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import CandidatePanel from './CandidatePanel.vue'
import PersonPicker from '@/shared/components/PersonPicker.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import PersonLabel from '@/shared/components/PersonLabel.vue'
import BusinessPeople from '@/shared/components/BusinessPeople.vue'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import { actionLabel } from '@/shared/workspace/labels'
import { resourceTracePath, ticketDeliveryPath } from '@/admin/operations/trace-links'
import {
  categoryLabels,
  describe,
  dispatchTicket,
  formatTime,
  getTicket,
  getTimeline,
  requestKey,
  statusLabels,
  type TicketDetail,
  type TicketTimeline,
} from './ticketAdminApi'

const props = defineProps<{ ticketId: number }>()
const emit = defineEmits<{ (e: 'close'): void; (e: 'changed'): void }>()

const detail = ref<TicketDetail | null>(null)
const timeline = ref<TicketTimeline | null>(null)
const loading = ref(false)
const error = ref('')

/** 版本号：快速连点两张单时，丢掉先返回的慢响应。 */
let version = 0
let alive = true
onBeforeUnmount(() => { alive = false; version++ })

async function load() {
  const current = ++version, actor = identitySession.profile.value?.id
  detail.value = null; timeline.value = null
  loading.value = true
  error.value = ''
  try {
    const [row, records] = await Promise.all([getTicket(props.ticketId), getTimeline(props.ticketId)])
    if (!alive || current !== version || actor !== identitySession.profile.value?.id) {
      return
    }
    detail.value = row
    timeline.value = records
    assignee.value = row.assigneeId ?? ''
    note.value = ''
    dispatchKey = ''
    dispatchError.value = ''
    dispatchDone.value = ''
  } catch (e) {
    if (!alive || current !== version || actor !== identitySession.profile.value?.id) {
      return
    }
    detail.value = null
    timeline.value = null
    error.value = describe(e)
  } finally {
    if (alive && current === version && actor === identitySession.profile.value?.id) {
      loading.value = false
    }
  }
}

watch(() => [props.ticketId, identitySession.profile.value?.id], load, { immediate: true })

// ---------------------------------------------------------------- 派单 / 改派

const assignee = ref<number | ''>('')
const note = ref('')
const dispatching = ref(false)
const dispatchError = ref('')
const dispatchDone = ref('')

/**
 * 幂等键：一个用户意图一个键（docs/02 §1.3）。
 *
 * 改了处理人或备注即视为新的意图，丢弃旧键；双击或网络重试仍用同一个键，
 * 服务端只会记一次派单（契约 `POST /tickets/{id}:dispatch`）。
 */
let dispatchKey = ''
watch([assignee, note], () => {
  dispatchKey = ''
}, { flush: 'sync' })

const canDispatch = computed(() => {
  const status = detail.value?.status
  return (identitySession.profile.value?.permissions.includes('TICKET_DISPATCH') ?? false)
    && (status === 'REPORTED' || status === 'DISPATCHED')
})

const isReassign = computed(() => detail.value?.status === 'DISPATCHED')

const canClose = computed(() => detail.value?.status === 'ACCEPTED' || detail.value?.status === 'CANCELLED')

async function submit() {
  const row = detail.value
  const assigneeId = Number(assignee.value)
  if (!row || dispatching.value || !canDispatch.value) {
    return
  }
  if (!Number.isInteger(assigneeId) || assigneeId <= 0) {
    dispatchError.value = '请选择当前合格维修人员'
    return
  }
  dispatching.value = true
  dispatchError.value = ''
  dispatchDone.value = ''
  if (!dispatchKey) {
    dispatchKey = requestKey()
  }
  try {
    await dispatchTicket(
      row.ticketId,
      { assigneeId, note: note.value.trim() || undefined, reassign: isReassign.value },
      dispatchKey,
    )
    dispatchDone.value = isReassign.value ? '已改派' : '已派单'
    dispatchKey = ''
    await load()
    emit('changed')
  } catch (e) {
    dispatchError.value = describe(e)
    // 失败保留原键；载荷编辑的 watcher 会为新意图换键。
  } finally {
    dispatching.value = false
  }
}
</script>

<template>
  <DetailDialog title="工单详情与派单" @close="emit('close')">
    <div class="ta__panel-head">
      <h2>工单详情</h2>
      <button class="ta__button" type="button" @click="emit('close')">关闭</button>
    </div>

    <p v-if="error" class="ta__error">{{ error }}</p>
    <p v-else-if="loading" class="ta__hint">加载中…</p>

    <template v-else-if="detail">
      <BusinessPeople kind="ticket" :record-id="detail.ticketId">
      <dl class="ta__grid">
        <div><dt>工单号</dt><dd class="ta__mono">{{ detail.ticketNo }}</dd></div>
        <div><dt>状态</dt><dd>{{ statusLabels[detail.status] }}</dd></div>
        <div><dt>类别</dt><dd>{{ categoryLabels[detail.category] }}</dd></div>
        <div>
          <dt>位置</dt>
          <dd>
            <RoomLabel :room-id="detail.roomId" /><template v-if="detail.seatId"> / 座位 {{ detail.seatId }}</template>
          </dd>
        </div>
        <div><dt>上报人</dt><dd><PersonLabel :person-id="detail.reporterId" /></dd></div>
        <div><dt>联系方式</dt><dd class="ta__mono">{{ detail.contactPhoneMasked }}</dd></div>
        <div><dt>处理人</dt><dd><PersonLabel v-if="detail.assigneeId" :person-id="detail.assigneeId" permission="TICKET_REPAIR" /><span v-else>未派单</span></dd></div>
        <div>
          <dt>座位阻断</dt>
          <dd>{{ detail.roomBlockActive ? '生效中（维修下架）' : '无' }}</dd>
        </div>
        <div><dt>上报时间</dt><dd class="ta__mono">{{ formatTime(detail.createdAt) }}</dd></div>
        <div><dt>派单时间</dt><dd class="ta__mono">{{ formatTime(detail.dispatchedAt) }}</dd></div>
        <div><dt>开工时间</dt><dd class="ta__mono">{{ formatTime(detail.startedAt) }}</dd></div>
        <div><dt>完工时间</dt><dd class="ta__mono">{{ formatTime(detail.completedAt) }}</dd></div>
      </dl>

      <p class="ta__desc">{{ detail.description }}</p>
      <p v-if="detail.repairNote" class="ta__note">维修说明：{{ detail.repairNote }}</p>
      <RouterLink v-if="resourceTracePath(detail.roomId, detail.seatId)" :to="resourceTracePath(detail.roomId, detail.seatId)!">查看关联资源状态</RouterLink>
      <p v-if="detail.dispatchedAt && ticketDeliveryPath(detail.ticketId, 'dispatched')">
        <RouterLink :to="ticketDeliveryPath(detail.ticketId, 'dispatched')!">查看上报人派单通知</RouterLink>
      </p>
      <p v-if="detail.rating && ticketDeliveryPath(detail.ticketId, 'accepted')">
        <RouterLink :to="ticketDeliveryPath(detail.ticketId, 'accepted')!">查看评价回执</RouterLink>
      </p>

      <div class="ta__dispatch">
        <h3>{{ isReassign ? '改派' : '派单' }}</h3>
        <p v-if="!canDispatch" class="ta__hint">
          <template v-if="canClose">工单已结束，无需派单。</template>
          <template v-else>
            只有「已上报」「已派单」可以派单或改派，当前状态：{{ statusLabels[detail.status] }}
          </template>
        </p>
        <template v-else>
          <CandidatePanel :ticket-id="detail.ticketId" :reassign="isReassign" @changed="load(); emit('changed')" />
          <div class="ta__form">
            <label>
              维修人员
              <PersonPicker v-model="assignee" permission="TICKET_REPAIR" />
            </label>
            <label class="ta__form-wide">
              备注（可选，≤500 字）
              <input v-model="note" type="text" maxlength="500" />
            </label>
            <button
              class="ta__button ta__button--primary"
              type="button"
              :disabled="dispatching"
              @click="submit"
            >
              {{ dispatching ? '提交中…' : isReassign ? '确认改派' : '确认派单' }}
            </button>
          </div>
          <p v-if="dispatchError" class="ta__error">{{ dispatchError }}</p>
          <p v-if="dispatchDone" class="ta__ok">{{ dispatchDone }}</p>
        </template>
      </div>

      <div class="ta__timeline">
        <h3>流转时间线</h3>
        <ol>
          <li v-for="(record, index) in timeline?.records ?? []" :key="index">
            <span class="ta__mono">{{ formatTime(record.occurredAt) }}</span>
            <span class="ta__badge" :class="{ 'ta__badge--system': record.source === 'SYSTEM' }">
              {{ record.source === 'SYSTEM' ? '系统' : '人工' }}
            </span>
            <span>{{ actionLabel(record.action) }}</span>
            <span class="ta__hint">
              {{ record.fromStatus ? statusLabels[record.fromStatus] : '—' }}
              →
              {{ statusLabels[record.toStatus] }}
            </span>
            <span v-if="record.note" class="ta__hint">（{{ record.note }}）</span>
          </li>
          <li v-if="!(timeline?.records ?? []).length" class="ta__hint">暂无记录</li>
        </ol>
      </div>
      </BusinessPeople>
    </template>
  </DetailDialog>
</template>
