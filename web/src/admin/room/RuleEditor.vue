<script setup lang="ts">
import { computed, reactive } from 'vue'
import PersonPicker from '@/shared/components/PersonPicker.vue'
const props = defineProps<{ modelValue: string; disabled: boolean; savedValue?: string }>()
const emit = defineEmits<{ 'update:modelValue': [string] }>()
type Rule = { roomType: string; purpose: string; priority: number; minMinutes: number; maxMinutes: number;
  nodes: { approverId: number; timeoutMinutes: number }[] }
const roomTypes = [['GENERAL', '通用教室'], ['CLASSROOM', '教学教室'], ['LAB', '实验室'], ['MEETING', '会议室']]
function readRules(value: string): Rule[] {
  try { const rows = JSON.parse(value).rules; return Array.isArray(rows) ? rows : [] } catch { return [] }
}
const rules = computed(() => readRules(props.modelValue))
const saved = computed(() => readRules(props.savedValue ?? props.modelValue))
const sample = reactive({ roomType: 'GENERAL', purpose: '', minutes: 60 })
const sampleResult = computed(() => {
  const type = sample.roomType.trim(), purpose = sample.purpose.trim()
  if (!type || !purpose || !Number.isInteger(sample.minutes) || sample.minutes < 1) return ''
  if (!saved.value.length) return '没有保存多级规则，按该教室的单级流程处理。'
  const matches = saved.value.map((rule, index) => ({ rule, index })).filter(({ rule }) =>
    (rule.roomType === 'ANY' || rule.roomType === type)
    && (rule.purpose === 'ANY' || rule.purpose === purpose)
    && rule.minMinutes <= sample.minutes && sample.minutes <= rule.maxMinutes)
    .sort((a, b) => b.rule.priority - a.rule.priority)
  const first = matches[0]
  if (!first) return '此样例没有匹配已保存的规则。'
  if (matches[1]?.rule.priority === first.rule.priority) return '最高优先级有多条匹配，无法确定审批流程。'
  return `命中已保存规则 ${first.index + 1} · 优先级 ${first.rule.priority} · 共 ${first.rule.nodes.length} 级审批`
})
const changes = computed(() => Array.from({ length: Math.max(saved.value.length, rules.value.length) }, (_, i) => {
  const before = saved.value[i], after = rules.value[i]
  return JSON.stringify(before) === JSON.stringify(after) ? null : { position: i + 1, before, after }
}).filter(item => item !== null))
const brief = (rule: Rule) => `${rule.roomType === 'ANY' ? '不限类型' : rule.roomType} / ${rule.purpose === 'ANY' ? '不限用途' : rule.purpose} / ${rule.minMinutes}–${rule.maxMinutes} 分钟 / 优先级 ${rule.priority} / ${rule.nodes.map(n => `${n.timeoutMinutes} 分钟（审批人 #${n.approverId}）`).join(' → ')}`
const warnings = computed(() => {
  const issues: string[] = []
  const matches = (a: string, b: string) => a === 'ANY' || b === 'ANY' || a === b
  for (let i = 0; i < rules.value.length; i++) for (let j = i + 1; j < rules.value.length; j++) {
    const a = rules.value[i], b = rules.value[j]
    if (a.priority === b.priority && matches(a.roomType, b.roomType) && matches(a.purpose, b.purpose)
      && Math.max(a.minMinutes, b.minMinutes) <= Math.min(a.maxMinutes, b.maxMinutes))
      issues.push(`规则 ${i + 1} 与规则 ${j + 1} 在相同优先级下可能同时匹配，请调整范围或优先级。`)
  }
  return issues
})
function edit(index: number, field: string, value: unknown, node?: number) {
  const next = JSON.parse(JSON.stringify(rules.value))
  if (node === undefined) next[index][field] = value
  else next[index].nodes[node][field] = value
  emit('update:modelValue', JSON.stringify({ rules: next }))
}
function addRule() {
  emit('update:modelValue', JSON.stringify({ rules: [...rules.value, {
    roomType: 'ANY', purpose: 'ANY', priority: 1, minMinutes: 60, maxMinutes: 120,
    nodes: [{ approverId: 0, timeoutMinutes: 60 }],
  }] }))
}
function remove(index: number) { emit('update:modelValue', JSON.stringify({ rules: rules.value.filter((_, i) => i !== index) })) }
function nodes(index: number, add: boolean) {
  const next = JSON.parse(JSON.stringify(rules.value))
  if (add && next[index].nodes.length < 8) next[index].nodes.push({ approverId: 0, timeoutMinutes: 60 })
  else if (!add && next[index].nodes.length > 1) next[index].nodes.pop()
  emit('update:modelValue', JSON.stringify({ rules: next }))
}
</script>
<template>
  <fieldset :disabled="disabled" class="rule-editor">
    <p>按类型、用途和时长匹配，优先级越大越优先。同一最高优先级不能有重叠规则。保存前由服务端再次校验人员资格。</p>
    <p v-for="warning in warnings" :key="warning" role="alert" class="m2-error">{{ warning }}</p>
    <p v-if="!rules.length">暂无多级规则；已有教室可继续使用已配置的单级流程。</p>
    <details v-if="savedValue !== undefined" class="csp-callout">
      <summary>用样例核对已保存规则</summary>
      <div class="m2-rule-fields">
        <label>样例教室类型<input v-model="sample.roomType" maxlength="40" /></label>
        <label>样例用途<input v-model="sample.purpose" maxlength="200" /></label>
        <label>样例时长（分钟）<input v-model.number="sample.minutes" type="number" min="1" step="1" /></label>
      </div>
      <p role="status">{{ sampleResult || '填写类型、用途和时长后查看预计匹配。' }}</p>
      <p>这里只比对规则。实际开放、人员资格与座位冲突以提交时校验为准。</p>
    </details>
    <details v-if="changes.length" class="csp-callout">
      <summary>查看未保存的修改（{{ changes.length }} 处）</summary>
      <ul><li v-for="change in changes" :key="change.position">
        规则 {{ change.position }}：<span v-if="change.before">原为 {{ brief(change.before) }}；</span>
        {{ change.after ? `拟改为 ${brief(change.after)}` : '拟移除' }}
      </li></ul>
    </details>
    <article v-for="(rule, i) in rules" :key="i" class="csp-card">
      <h3>规则 {{ i + 1 }} <button type="button" @click="remove(i)">移除规则</button></h3>
      <div class="m2-rule-fields">
        <label>教室类型
          <select :value="rule.roomType === 'ANY' ? 'ANY' : 'SPECIFIC'" @change="edit(i, 'roomType', ($event.target as HTMLSelectElement).value === 'ANY' ? 'ANY' : 'GENERAL')">
            <option value="ANY">不限教室类型</option><option value="SPECIFIC">指定教室类型</option>
          </select>
          <input v-if="rule.roomType !== 'ANY'" :value="rule.roomType" list="rule-room-types"
            @input="edit(i, 'roomType', ($event.target as HTMLInputElement).value)" />
        </label>
        <label>用途
          <select :value="rule.purpose === 'ANY' ? 'ANY' : 'SPECIFIC'" @change="edit(i, 'purpose', ($event.target as HTMLSelectElement).value === 'ANY' ? 'ANY' : '课程讨论')">
            <option value="ANY">不限用途</option><option value="SPECIFIC">指定用途</option>
          </select>
          <input v-if="rule.purpose !== 'ANY'" :value="rule.purpose" placeholder="与申请用途精确匹配"
            @input="edit(i, 'purpose', ($event.target as HTMLInputElement).value)" />
        </label>
        <label>优先级<input type="number" :value="rule.priority" @input="edit(i, 'priority', Number(($event.target as HTMLInputElement).value))" /></label>
        <label>最短分钟<input type="number" min="1" :value="rule.minMinutes" @input="edit(i, 'minMinutes', Number(($event.target as HTMLInputElement).value))" /></label>
        <label>最长分钟<input type="number" :min="rule.minMinutes" :value="rule.maxMinutes" @input="edit(i, 'maxMinutes', Number(($event.target as HTMLInputElement).value))" /></label>
      </div>
      <ol class="rule-nodes"><li v-for="(node, n) in rule.nodes" :key="n">
        <strong>第 {{ n + 1 }} 级审批</strong>
        <PersonPicker :model-value="node.approverId" permission="ROOM_BOOKING_APPROVE" @update:model-value="edit(i, 'approverId', $event, n)" />
        <label>处理期限（分钟）<input type="number" min="1" max="525600" :value="node.timeoutMinutes"
          @input="edit(i, 'timeoutMinutes', Number(($event.target as HTMLInputElement).value), n)" /></label>
      </li></ol>
      <button type="button" :disabled="rule.nodes.length >= 8" @click="nodes(i, true)">添加下一级</button>
      <button type="button" :disabled="rule.nodes.length <= 1" @click="nodes(i, false)">移除末级</button>
    </article>
    <button type="button" :disabled="rules.length >= 100" @click="addRule">添加审批规则</button>
    <datalist id="rule-room-types"><option v-for="[value, label] in roomTypes" :key="value" :value="value">{{ label }}</option></datalist>
  </fieldset>
</template>
<style scoped>
.rule-editor { min-width: 0; padding: 0; border: 0; }
.rule-editor article { margin: 1rem 0; }
.m2-rule-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr)); gap: .7rem; }
.rule-nodes { padding-left: 1.3rem; }
.rule-nodes li { padding: .5rem 0; }
label { display: grid; gap: .35rem; }
input { width: 100%; min-width: 0; padding: .55rem; border: 1px solid var(--csp-border); border-radius: 8px; }
</style>
