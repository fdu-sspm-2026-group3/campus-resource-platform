<script setup lang="ts">
import type { OpeningRules } from '@/shared/api/space-admin'
const props = defineProps<{ rules: OpeningRules; disabled: boolean }>()
function addDay() {
  const day = [1, 2, 3, 4, 5, 6, 7].find(value => !props.rules.weeklyOpenWindows.some(rule => rule.dayOfWeek === value))
  if (day) props.rules.weeklyOpenWindows.push({ dayOfWeek: day, windows: [] })
}
</script>
<template>
  <fieldset :disabled="disabled" class="rules">
    <legend>开放时间规则</legend>
    <p>空时段表示关闭；日期例外覆盖当天周规则。结束时间可填写 24:00。</p>
    <h3>每周开放</h3>
    <div v-for="(day, index) in rules.weeklyOpenWindows" :key="index" class="rule">
      <label>星期 <select v-model.number="day.dayOfWeek"><option v-for="(label, index) in ['周一','周二','周三','周四','周五','周六','周日']" :key="index" :value="index + 1">{{ label }}</option></select></label>
      <button type="button" @click="rules.weeklyOpenWindows.splice(index, 1)">删除星期</button>
      <div v-for="(window, position) in day.windows" :key="position" class="window">
        <label>开始 <input v-model="window.from" placeholder="08:00" aria-label="周规则开始" /></label>
        <label>结束 <input v-model="window.to" placeholder="22:00" aria-label="周规则结束" /></label>
        <button type="button" @click="day.windows.splice(position, 1)">删除时段</button>
      </div>
      <button type="button" @click="day.windows.push({ from: '08:00', to: '22:00' })">添加时段</button>
    </div>
    <button type="button" :disabled="rules.weeklyOpenWindows.length >= 7" @click="addDay">添加星期</button>
    <button type="button" @click="rules.weeklyOpenWindows.splice(0)">清空周规则</button>
    <h3>日期例外</h3>
    <div v-for="(day, index) in rules.openWindowExceptions" :key="index" class="rule">
      <label>日期 <input v-model="day.date" type="date" /></label>
      <label>原因 <input v-model="day.reason" placeholder="考试、节假日等" /></label>
      <button type="button" @click="rules.openWindowExceptions.splice(index, 1)">删除例外</button>
      <div v-for="(window, position) in day.windows" :key="position" class="window">
        <label>开始 <input v-model="window.from" placeholder="08:00" /></label>
        <label>结束 <input v-model="window.to" placeholder="24:00" /></label>
        <button type="button" @click="day.windows.splice(position, 1)">删除时段</button>
      </div>
      <button type="button" @click="day.windows.push({ from: '08:00', to: '22:00' })">添加例外时段</button>
    </div>
    <button type="button" @click="rules.openWindowExceptions.push({ date: '', reason: '', windows: [] })">添加日期例外</button>
    <button type="button" @click="rules.openWindowExceptions.splice(0)">清空日期例外</button>
  </fieldset>
</template>
<style scoped>
.rules { min-width: 0; border: 1px solid #cbd5e1; border-radius: 8px; margin: 1rem 0; }
.rules p { color: #475569; }
.rule { border-top: 1px solid #e2e8f0; padding: .75rem 0; }
.window { display: flex; flex-wrap: wrap; gap: .5rem; margin: .5rem 0; }
label { display: inline-flex; flex-wrap: wrap; align-items: center; gap: .4rem; margin: .3rem; }
input { max-width: 100%; min-width: 0; width: 10rem; }
button { margin: .25rem; }
</style>
