<script setup lang="ts">
import { onBeforeUnmount } from 'vue'
import { useSeatOperations } from './model'
import { campusTime } from '@/shared/api/seat-operations'
import './operations.css'
const model = useSeatOperations()
const { violations, violationPage: page, violationFilter: filter, loading, error, canViolations } = model
onBeforeUnmount(model.dispose)
function turn(delta: number) { page.value += delta; void model.loadViolations() }
</script>
<template>
  <section class="m1-operations">
    <h2>违约记录</h2>
    <p v-if="!canViolations">当前账号缺少 SEAT_VIOLATION_READ_ALL 权限。</p>
    <template v-else>
      <p>按发生时间、违约编号倒序。保留封禁期间的历史记录；本列表不推导当前封禁。</p>
      <form class="m1-filters" @submit.prevent="model.loadViolations(true)">
        <label>用户编号（留空查询全部）<input v-model="filter.userId" inputmode="numeric" /></label>
        <button class="csp-btn" :disabled="loading">查询违约</button>
      </form>
      <p v-if="error" role="alert" class="m1-error">{{ error }}</p><p v-if="loading" role="status">查询中…</p>
      <template v-if="violations">
        <p v-if="!violations.items.length">暂无违约记录。</p>
        <article v-for="item in violations.items" :key="item.violationId" class="csp-card">
          <h2>{{ item.roomName }} · {{ item.seatNo }}</h2>
          <p>违约 #{{ item.violationId }} · 用户 #{{ item.userId }} · 预约 #{{ item.reservationId }}</p>
          <p>{{ campusTime(item.occurredAt) }}（上海） · {{ item.reason }}</p>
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
