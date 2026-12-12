<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { useSeatOperations } from './model'
import { campusTime, positiveId, violationReason } from '@/shared/api/seat-operations'
import RestrictionPanel from './RestrictionPanel.vue'
import './operations.css'
const model = useSeatOperations()
const { violations, violationPage: page, violationFilter: filter, loading, error, canViolations } = model
const target = ref('')
watch(() => filter.userId, () => { target.value = '' }, { flush: 'sync' })
function search() {
  filter.userId = filter.userId.trim()
  const entered = filter.userId
  try { target.value = entered ? positiveId(entered) : '' } catch { target.value = '' }
  void model.loadViolations(true)
}
function focusUser(userId: number) { filter.userId = String(userId); search() }
onBeforeUnmount(model.dispose)
function turn(delta: number) { page.value += delta; void model.loadViolations() }
</script>
<template>
  <section class="m1-operations">
    <h2>违约记录</h2>
    <p v-if="!canViolations">当前账号没有查询违约的权限。</p>
    <template v-else>
      <p>按用户查询当前预约限制和历史违约，也可留空查询全部历史。</p>
      <form class="m1-filters" @submit.prevent="search">
        <label>用户编号（留空查询全部）<input v-model="filter.userId" inputmode="numeric" /></label>
        <button class="csp-btn" :disabled="loading">查询</button>
      </form>
      <RestrictionPanel v-if="target" :key="target" :user-id="target" />
      <p v-if="error" role="alert" class="m1-error">{{ error }}</p><p v-if="loading" role="status">查询中…</p>
      <template v-if="violations">
        <p v-if="!violations.items.length">暂无违约记录。</p>
        <article v-for="item in violations.items" :key="item.violationId" class="csp-card">
          <h2>{{ item.roomName }} · {{ item.seatNo }}</h2>
          <p>违约 #{{ item.violationId }} · 用户 #{{ item.userId }} · 预约 #{{ item.reservationId }}</p>
          <p>{{ campusTime(item.occurredAt) }}（北京时间） · {{ violationReason(item.reason) }}</p>
          <button v-if="!target" type="button" class="csp-btn" @click="focusUser(item.userId)">查看该用户的预约限制</button>
        </article>
        <div class="m1-filters">
          <button class="csp-btn" :disabled="loading || page === 0" @click="turn(-1)">上一页</button>
          <span>第 {{ page + 1 }} 页 · 共 {{ violations.total }} 条</span>
          <button class="csp-btn" :disabled="loading || (page + 1) * violations.size >= violations.total" @click="turn(1)">下一页</button>
        </div>
      </template>
    </template>
  </section>
</template>
