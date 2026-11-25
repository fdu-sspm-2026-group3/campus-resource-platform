<script setup lang="ts">
import { onMounted, onBeforeUnmount } from 'vue'
import { useRoomApproval } from './model'
import { campusTime, PAGE_SIZE, statusLabel, syncLabels } from '@/student/room-booking/types'
import Detail from '@/student/room-booking/Detail.vue'
import '@/student/room-booking/booking.css'
const model = useRoomApproval()
const { items, total, page, filter, detail, records, reason, opinion, error, notice, busy, loading, allowed } = model
onMounted(() => { void model.load() })
onBeforeUnmount(model.dispose)
function changePage(delta: number) { page.value += delta; void model.load() }
function changeFilter() { page.value = 1; void model.load() }
</script>
<template>
  <section class="m2-page">
    <h1>教室申请审批</h1>
    <p v-if="!allowed">当前账号没有教室审批权限。</p>
    <template v-else>
      <p>列表仅包含当前账号可见的申请。打开详情后，当前指定审批人可通过或驳回。</p>
      <p v-if="error" class="m2-error" role="alert">{{ error }}</p>
      <p v-if="notice" class="m2-notice" role="status">{{ notice }}</p>
      <section class="m2-panel">
        <div class="m2-actions">
          <label>状态<select v-model="filter" @change="changeFilter"><option value="">全部</option>
            <option v-for="status in ['PENDING_L1', 'APPROVED', 'REJECTED', 'CANCELLED', 'EXPIRED']" :key="status" :value="status">{{ statusLabel(status) }}</option></select></label>
          <button class="csp-btn" :disabled="loading" @click="model.load">刷新列表</button>
        </div>
        <p v-if="loading" role="status">加载中…</p><p v-else-if="!items.length">暂无可见申请。</p>
        <ul class="m2-list"><li v-for="booking in items" :key="booking.bookingId">
          <strong>#{{ booking.bookingId }} · 教室 #{{ booking.roomId }} · {{ statusLabel(booking.status) }}</strong>
          <p>申请人 #{{ booking.applicantId }} · {{ campusTime(booking.timeFrom) }} — {{ campusTime(booking.timeTo) }}</p>
          <p>{{ booking.purpose }} · {{ syncLabels[booking.syncStatus] }}</p>
          <button class="csp-btn" :disabled="busy" @click="model.open(booking.bookingId)">查看申请</button>
        </li></ul>
        <div class="m2-actions"><button class="csp-btn" :disabled="loading || page === 1" @click="changePage(-1)">上一页</button>
          <span>第 {{ page }} 页 · 共 {{ total }} 条</span><button class="csp-btn" :disabled="loading || page * PAGE_SIZE >= total" @click="changePage(1)">下一页</button></div>
      </section>
      <Detail v-if="detail" :booking="detail" :records="records" @refresh="model.open(detail.bookingId)" />
      <section v-if="detail && model.canOperate(detail)" class="m2-panel m2-form">
        <h2>处理申请 #{{ detail.bookingId }}</h2>
        <fieldset :disabled="busy">
          <label class="m2-wide">审批意见（可选）<textarea v-model="opinion" /></label>
          <button class="csp-btn m2-wide" @click="model.operate(detail, 'approve')">{{ busy ? '处理中…' : '通过申请' }}</button>
          <label class="m2-wide">驳回理由（至少五个字符）<textarea v-model="reason" /></label>
          <button class="csp-btn m2-wide" @click="model.operate(detail, 'reject')">驳回申请</button>
        </fieldset>
      </section>
    </template>
  </section>
</template>
