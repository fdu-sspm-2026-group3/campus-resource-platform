<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { useMyViolations } from './model'
import { campusTime, seatOperationsApi, violationReason, type RestrictionView } from '@/shared/api/seat-operations'
const model = useMyViolations()
const { result, page, loading, error, allowed } = model
const restriction = ref<RestrictionView | null>(null), restrictionFailed = ref(false)
let revision = 0
function clear() { revision++; restriction.value = null; restrictionFailed.value = false }
watch([authGeneration, () => identitySession.profile.value?.id, allowed], clear, { flush: 'sync' })
function refresh() {
  void model.load()
  clear()
  const current = revision, user = identitySession.profile.value?.id
  if (!allowed.value || !user) return
  void seatOperationsApi.restriction().then(result => {
    if (revision !== current) return
    if (result.userId === user) restriction.value = result
    else restrictionFailed.value = true
  }).catch(() => { if (revision === current) restrictionFailed.value = true })
}
onMounted(refresh)
onBeforeUnmount(() => { clear(); model.dispose() })
</script>
<template>
  <section class="my-violations">
    <h2>我的违约记录</h2>
    <p v-if="!allowed">当前账号没有座位预约权限，请联系管理员。</p>
    <template v-else>
      <div class="csp-callout" role="status">
        <strong>预约限制</strong>
        <p v-if="restriction?.restriction">暂不能创建座位预约，限制至 {{ campusTime(restriction.restriction.suspendedUntil) }}（北京时间）。</p>
        <p v-else-if="restriction">当前没有预约限制。</p>
        <p v-else-if="restrictionFailed">暂时无法确认，请刷新记录。</p>
        <p v-else>正在查询…</p>
      </div>
      <button class="csp-btn" :disabled="loading" @click="refresh">刷新记录</button>
      <p v-if="loading" role="status">查询中…</p><p v-if="error" role="alert">{{ error }}</p>
      <template v-if="result">
        <p v-if="!result.items.length">暂无违约记录。</p>
        <article v-for="item in result.items" :key="item.violationId" class="csp-card">
          <h2>{{ item.roomName }} · {{ item.seatNo }}</h2>
          <p>预约 #{{ item.reservationId }} · 违约 #{{ item.violationId }}</p>
          <p>{{ campusTime(item.occurredAt) }}（北京时间）</p><p>{{ violationReason(item.reason) }}</p>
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
