<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { campusTime } from '@/shared/api/seat-operations'
const props = defineProps<{ roomId: string }>()
type Block = { blockId: number; source: string; sourceRef: string; timeFrom: string | null; timeTo: string | null; status: string }
const result = ref<{ items: Block[]; total: number; page: number; size: number } | null>(null)
const error = ref(''), busy = ref(false), page = ref(0)
const allowed = computed(() => identitySession.profile.value?.permissions.includes('SEAT_STATE_HISTORY_READ'))
let alive = true, version = 0
async function load() {
  const run = ++version, actor = identitySession.profile.value?.id, room = props.roomId
  result.value = null; error.value = ''; busy.value = false
  if (!allowed.value || !/^[1-9]\d*$/.test(room)) return
  busy.value = true
  try {
    const data = await http.get<typeof result.value>('/api/m1/v1/room-blocks?' +
      new URLSearchParams({ roomId: room, status: 'ACTIVE', page: String(page.value), size: '20' }))
    if (alive && run === version && actor === identitySession.profile.value?.id && allowed.value) result.value = data
  } catch { if (alive && run === version) error.value = '当前占用来源暂不可读，请重试。' }
  finally { if (alive && run === version) busy.value = false }
}
watch(() => [props.roomId, identitySession.profile.value, allowed.value], () => { page.value = 0; void load() }, { immediate: true, deep: true })
onBeforeUnmount(() => { alive = false; version++ })
const sourceLabel = (source: string) => ({ M2_APPROVAL: '教室审批占用', M3_MAINTENANCE: '维修下架' } as Record<string, string>)[source] ?? source
</script>
<template>
  <section class="csp-card">
    <h3>教室审批与维修占用</h3>
    <p>座位预约见上方日程；这里独立读取两种当前占用。三种来源不会互相覆盖或代替。</p>
    <p v-if="!allowed">查看当前阻断需要状态追溯权限。</p>
    <p v-else-if="!roomId">选择一个教室，查看审批占用和维修下架。</p>
    <p v-if="busy" role="status">正在读取占用来源…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="allowed && roomId" class="csp-btn" :disabled="busy" @click="load">刷新来源</button>
    <template v-if="result">
      <p v-if="!result.items.length">当前没有审批或维修阻断。</p>
      <article v-for="item in result.items" :key="item.blockId">
        <h4>{{ sourceLabel(item.source) }}</h4>
        <p>{{ item.timeFrom ? campusTime(item.timeFrom) : '未指定开始' }} 至 {{ item.timeTo ? campusTime(item.timeTo) : '未指定结束' }}</p>
        <details><summary>来源凭证</summary>{{ item.sourceRef }}</details>
      </article>
      <p>共 {{ result.total }} 条 · 第 {{ result.page + 1 }} 页。生效标记不代表每个时段均冲突，预约仍由服务端重新判断。</p>
      <button :disabled="busy || page === 0" @click="page--; load()">上一页</button>
      <button :disabled="busy || (page + 1) * result.size >= result.total" @click="page++; load()">下一页</button>
    </template>
  </section>
</template>
