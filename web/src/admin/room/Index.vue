<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useRoomApproval } from './model'
import { campusTime, PAGE_SIZE, pending, statuses, statusLabel, syncLabels } from '@/student/room-booking/types'
import Detail from '@/student/room-booking/Detail.vue'
import RuleEditor from './RuleEditor.vue'
import PersonPicker from '@/shared/components/PersonPicker.vue'
import DetailDialog from '@/shared/components/DetailDialog.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import { approvalDeliveryPath, resourceTracePath } from '@/admin/operations/trace-links'
import { actionLabel } from '@/shared/workspace/labels'
import '@/student/room-booking/booking.css'
const model = useRoomApproval()
const { items, total, page, filter, pendingForMe, detail, records, reason, opinion, error, notice, busy, loading, allowed,
  manager, targetApprover, transferReason, ruleDraft, ruleVersion, savedRules, compensations, managementBusy } = model
const lookupId = ref(0)
const route = useRoute()
function openQuery() { const id = Number(route?.query.bookingId); if (Number.isSafeInteger(id) && id > 0) void model.open(id) }
onMounted(() => { void model.load(); void model.loadManagement(); openQuery() })
watch(() => route?.query.bookingId, openQuery)
onBeforeUnmount(model.dispose)
function changePage(delta: number) { page.value += delta; void model.load() }
function changeFilter() { page.value = 1; void model.load() }
</script>
<template>
  <section class="m2-page">
    <h2>教室申请审批</h2>
    <p v-if="!allowed && !manager">当前账号没有教室审批权限。</p>
    <template v-if="allowed || manager">
      <p>列表仅包含当前账号可见的申请。打开详情后，当前指定审批人可通过或驳回。</p>
      <p v-if="error" class="m2-error" role="alert">{{ error }}</p>
      <p v-if="notice" class="m2-notice" role="status">{{ notice }}</p>
      <section v-if="allowed" class="m2-panel">
        <div class="m2-actions">
          <label><input v-model="pendingForMe" type="checkbox" @change="changeFilter" />只看待我审批</label>
          <label>状态<select v-model="filter" @change="changeFilter"><option value="">全部</option>
            <option v-for="status in statuses" :key="status" :value="status">{{ statusLabel(status) }}</option></select></label>
          <button class="csp-btn" :disabled="loading" @click="model.load">刷新列表</button>
        </div>
        <p v-if="loading" role="status">加载中…</p><p v-else-if="!items.length">暂无可见申请。</p>
        <ul class="m2-list"><li v-for="booking in items" :key="booking.bookingId">
          <strong><RoomLabel :room-id="booking.roomId" /> · {{ statusLabel(booking.status) }}</strong>
          <p>申请人 #{{ booking.applicantId }} · {{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }}</p>
          <p>{{ booking.purpose }} · {{ syncLabels[booking.syncStatus] }}</p>
          <button class="csp-btn" :disabled="busy" @click="model.open(booking.bookingId)">查看申请</button>
        </li></ul>
        <div class="m2-actions"><button class="csp-btn" :disabled="loading || page === 1" @click="changePage(-1)">上一页</button>
          <span>第 {{ page }} 页 · 共 {{ total }} 条</span><button class="csp-btn" :disabled="loading || page * PAGE_SIZE >= total" @click="changePage(1)">下一页</button></div>
      </section>
      <details v-if="manager" class="m2-panel">
        <summary>流程配置与异常处理</summary>
        <h2>审批规则 <span v-if="ruleVersion">版本 #{{ ruleVersion }}</span></h2>
        <RuleEditor v-model="ruleDraft" :saved-value="savedRules" :disabled="managementBusy" />
        <div class="m2-actions"><button class="csp-btn" :disabled="managementBusy" @click="model.saveRules">保存规则</button>
          <button class="csp-btn" :disabled="managementBusy" @click="model.loadManagement">刷新规则与队列</button></div>
        <h2>待补偿</h2>
        <p v-if="!compensations.length">暂无待补偿事项。</p>
        <ul class="m2-list"><li v-for="item in compensations" :key="item.kind + item.id">
          申请 #{{ item.bookingId }} · {{ item.kind }} #{{ item.id }} · {{ item.action }} · {{ item.status }} · 尝试 {{ item.attempts ?? 0 }} 次
          <p v-if="item.lastError">{{ item.lastError }}</p>
          <button v-if="item.status === 'DEAD'" class="csp-btn" :disabled="managementBusy" @click="model.retryCompensation(item)">重校验并重试</button>
        </li></ul>
        <label>接管申请 ID<input v-model.number="lookupId" type="number" min="1" /></label>
        <button class="csp-btn" :disabled="lookupId < 1 || busy" @click="model.open(lookupId)">查询申请</button>
      </details>
      <DetailDialog v-if="detail" title="处理教室申请" @close="detail = null">
      <Detail :booking="detail" :records="records" @refresh="model.open(detail.bookingId)" />
      <RouterLink v-if="resourceTracePath(detail.roomId)" :to="resourceTracePath(detail.roomId)!">查看教室占用来源</RouterLink>
      <details v-if="records.some(record => approvalDeliveryPath(record.id, detail!.applicantId))">
        <summary>申请人通知发送记录</summary>
        <ul>
          <li v-for="record in records" :key="record.id">
            <RouterLink v-if="approvalDeliveryPath(record.id, detail.applicantId)" :to="approvalDeliveryPath(record.id, detail.applicantId)!">
              {{ campusTime(record.occurredAt) }} · {{ actionLabel(record.action) }}通知
            </RouterLink>
          </li>
        </ul>
      </details>
      <section v-if="detail && model.canOperate(detail)" class="m2-panel m2-form">
        <h2>处理申请 #{{ detail.bookingId }}</h2>
        <fieldset :disabled="busy">
          <label class="m2-wide">审批意见（可选）<textarea v-model="opinion" /></label>
          <button class="csp-btn m2-wide" @click="model.operate(detail, 'approve')">{{ busy ? '处理中…' : '通过申请' }}</button>
          <label class="m2-wide">驳回理由（至少五个字符）<textarea v-model="reason" /></label>
          <button class="csp-btn m2-wide" @click="model.operate(detail, 'reject')">驳回申请</button>
        </fieldset>
      </section>
      <section v-if="detail && pending(detail) && (model.canOperate(detail) || manager)" class="m2-panel m2-form">
        <h2>转交当前节点</h2>
        <fieldset :disabled="busy">
          <label>目标审批人<PersonPicker v-model="targetApprover" permission="ROOM_BOOKING_APPROVE" /></label>
          <label>理由（至少五字）<textarea v-model="transferReason" /></label>
          <button v-if="model.canOperate(detail)" class="csp-btn" @click="model.transfer(detail, false)">转交</button>
          <button v-if="manager" class="csp-btn" @click="model.transfer(detail, true)">管理员接管指派</button>
        </fieldset>
      </section>
      </DetailDialog>
    </template>
  </section>
</template>
