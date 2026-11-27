<script setup lang="ts">
import { computed } from 'vue'
import PersonPicker from '@/shared/components/PersonPicker.vue'
const props = defineProps<{ modelValue: string; disabled: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [string] }>()
type Rule = { roomType: string; purpose: string; priority: number; minMinutes: number; maxMinutes: number;
  nodes: { approverId: number; timeoutMinutes: number }[] }
const rules = computed<Rule[]>(() => { try { return JSON.parse(props.modelValue).rules ?? [] } catch { return [] } })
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
    <p v-if="!rules.length">暂无多级规则；已有教室可继续使用已配置的单级流程。</p>
    <article v-for="(rule, i) in rules" :key="i" class="csp-card">
      <h3>规则 {{ i + 1 }} <button type="button" @click="remove(i)">移除规则</button></h3>
      <div class="m2-rule-fields">
        <label>教室类型<input :value="rule.roomType" placeholder="ANY / GENERAL"
          @input="edit(i, 'roomType', ($event.target as HTMLInputElement).value)" /></label>
        <label>用途<input :value="rule.purpose" placeholder="ANY 为不限"
          @input="edit(i, 'purpose', ($event.target as HTMLInputElement).value)" /></label>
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
