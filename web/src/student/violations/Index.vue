<script setup lang="ts">
import { onMounted, onBeforeUnmount } from 'vue'
import { useMyViolations } from './model'
import { campusTime } from '@/shared/api/seat-operations'
const model = useMyViolations()
const { result, page, loading, error, allowed } = model
onMounted(() => { void model.load() })
onBeforeUnmount(model.dispose)
</script>
<template>
  <section class="my-violations">
    <h1>我的违约记录</h1>
    <p v-if="!allowed">当前账号缺少 SEAT_BOOK 权限，请联系管理员。</p>
    <template v-else>
      <p>这里只查询本人记录，按发生时间倒序。历史记录包含封禁期间的违约，不能据此列表推算当前解禁时间。</p>
      <button class="csp-btn" :disabled="loading" @click="model.load">刷新记录</button>
      <p v-if="loading" role="status">查询中…</p><p v-if="error" role="alert">{{ error }}</p>
      <template v-if="result">
        <p v-if="!result.items.length">暂无违约记录。</p>
        <article v-for="item in result.items" :key="item.violationId" class="csp-card">
          <h2>{{ item.roomName }} · {{ item.seatNo }}</h2>
          <p>预约 #{{ item.reservationId }} · 违约 #{{ item.violationId }}</p>
          <p>{{ campusTime(item.occurredAt) }}（上海）</p><p>{{ item.reason }}</p>
        </article>
        <div class="my-pager">
          <button class="csp-btn" :disabled="loading || page === 0" @click="model.turn(-1)">上一页</button>
          <span>第 {{ page + 1 }} 页 · 共 {{ result.total }} 条</span>
          <button class="csp-btn" :disabled="loading || (page + 1) * result.size >= result.total" @click="model.turn(1)">下一页</button>
        </div>
      </template>
    </template>
  </section>
</template>
<style scoped>
.my-violations { max-width: 800px; margin: auto; overflow-wrap: anywhere; }
article { margin: 1rem 0; }
.my-pager { display: flex; flex-wrap: wrap; gap: .6rem; align-items: center; margin: 1rem 0; }
[role="alert"] { color: var(--csp-danger); }
</style>
