<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { sessionGeneration } from '@/student/seat/seatApi'
import { campusTime, describe, root } from '@/student/room-booking/types'

type Rule = { roomType: string; purpose: string; minMinutes: number; maxMinutes: number; priority: number;
  nodes: { approverId: number; timeoutMinutes: number }[] }
type Entry = { version: number; active: boolean; savedAt: string; actorId?: number }
type Snapshot = Entry & { rules: Rule[] }
const props = defineProps<{ activeVersion: number | null; savedRules?: string }>()
const opened = ref(false), page = ref(1), size = 10, total = ref(0), items = ref<Entry[]>([])
const selected = ref<Snapshot | null>(null), error = ref(''), busy = ref(false)
const url = `${root}/approval-rules/versions`
let request = 0
const brief = (rule: Rule) => `${rule.roomType} / ${rule.purpose} / ${rule.minMinutes}–${rule.maxMinutes} 分钟 / 优先级 ${rule.priority} / ${
  rule.nodes.map(node => `审批人 #${node.approverId}（${node.timeoutMinutes} 分钟）`).join(' → ')}`
const comparison = computed(() => {
  if (!selected.value || props.savedRules === undefined) return null
  const active: Rule[] = JSON.parse(props.savedRules).rules
  const historical = selected.value.rules
  return Array.from({ length: Math.max(active.length, historical.length) }, (_, index) => {
    const previous = historical[index], current = active[index]
    const before = previous && brief(previous), after = current && brief(current)
    return before === after ? null : { index, before, after }
  }).filter(change => change !== null)
})

async function load(next: number) {
  const run = ++request
  selected.value = null; busy.value = true; error.value = ''
  try {
    const data = await http.get<{ items: Entry[]; total: number }>(`${url}?page=${next}&pageSize=${size}`)
    if (run === request) {
      page.value = next; total.value = data.total; items.value = data.items
    }
  } catch (failure) { if (run === request) error.value = describe(failure) }
  finally { if (run === request) busy.value = false }
}
async function select(version: number) {
  const run = ++request
  selected.value = null; busy.value = true; error.value = ''
  try {
    const data = await http.get<Snapshot>(`${url}/${version}`)
    if (run === request && data.version === version) selected.value = data
  } catch (failure) { if (run === request) error.value = describe(failure) }
  finally { if (run === request) busy.value = false }
}
function toggle(event: Event) {
  opened.value = (event.currentTarget as HTMLDetailsElement).open
  if (opened.value) void load(1)
}
watch(() => [props.activeVersion, props.savedRules], () => { if (opened.value) void load(1) })
watch(sessionGeneration, () => {
  request++; items.value = []; selected.value = null; total.value = 0; page.value = 1; busy.value = false; error.value = ''
}, { flush: 'sync' })
</script>

<template>
  <details class="csp-callout" @toggle="toggle">
    <summary>查看已保存的历史版本</summary>
    <p>可核对保存人、保存时间，以及与当前已保存规则的差异。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="busy" role="status">读取版本中…</p>
    <p v-else-if="!items.length && !error">暂无保存记录。</p>
    <ul><li v-for="item in items" :key="item.version">
      <button type="button" class="csp-btn" :disabled="busy" @click="select(item.version)">查看版本 #{{ item.version }}</button>
      · {{ campusTime(item.savedAt) }}（北京时间） · {{ item.actorId ? `保存人 #${item.actorId}` : '历史保存人未记录' }}
      <span v-if="item.active"> · 当前生效</span>
    </li></ul>
    <div class="m2-actions">
      <button type="button" class="csp-btn" :disabled="busy || page <= 1" @click="load(page - 1)">上一页</button>
      <button type="button" class="csp-btn" :disabled="busy || page * size >= total" @click="load(page + 1)">下一页</button>
      <button type="button" class="csp-btn" :disabled="busy" @click="load(1)">刷新历史</button>
    </div>
    <section v-if="selected">
      <h3>版本 #{{ selected.version }}</h3>
      <p v-if="!selected.rules.length">此版本保存为空，使用教室的单级流程。</p>
      <ol v-else><li v-for="(rule, index) in selected.rules" :key="index">{{ brief(rule) }}</li></ol>
      <template v-if="comparison">
        <h4>与当前已保存规则的差异</h4>
        <p v-if="!comparison.length">规则内容一致。</p>
        <ul v-else><li v-for="change in comparison" :key="change.index">
          规则 {{ change.index + 1 }}：历史为 {{ change.before || '无' }}；当前为 {{ change.after || '无' }}。
        </li></ul>
      </template>
    </section>
  </details>
</template>
