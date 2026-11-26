<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, describe, query, useAction } from './ui'
import { useConfigInitialize } from './config-initialize'
import type { ConfigEntry } from './types'
const props = withDefaults(defineProps<{ permissions?: readonly string[] }>(), { permissions: () => [] })
const initialization = useConfigInitialize(() => props.permissions)
const { roomId, minutes, allowed, busy: initializeBusy, error: initializeError, note: initializeNote } = initialization
const rows = ref<ConfigEntry[]>([]), prefix = ref(''), loading = ref(false), loadError = ref('')
const selected = ref<ConfigEntry | null>(null), value = ref('')
const action = useAction()
const { busy, error, note } = action
const writing = computed(() => busy.value || initializeBusy.value)
async function load() {
  loading.value = true; loadError.value = ''
  try { rows.value = (await http.get<{ items: ConfigEntry[] }>(ROOT + '/configs' + query({ prefix: prefix.value }))).items }
  catch (failure) { loadError.value = describe(failure) }
  finally { loading.value = false }
}
function edit(row: ConfigEntry) {
  if (!allowed.value || writing.value) return
  action.open(); selected.value = row; value.value = JSON.stringify(row.value, null, 2)
}
async function save() {
  if (!allowed.value) { error.value = '当前账号没有系统配置修改权限，请刷新当前权限。'; note.value = ''; return }
  if (!selected.value || writing.value) return
  let body: { value: unknown }
  try { body = { value: JSON.parse(value.value) } } catch { error.value = '请输入合法的 JSON 值，例如 60、true 或带双引号的文字。'; return }
  const path = ROOT + '/configs/' + encodeURIComponent(selected.value.key)
  if (await action.run({ path, body }, key => {
    if (!allowed.value) throw new Error('当前账号没有系统配置修改权限，请刷新当前权限。')
    return http.put(path, body, { idempotencyKey: key })
  }) !== null) {
    selected.value = null; await load()
  }
}
async function initializeRoom() {
  if (writing.value) return
  if (await initialization.submit() !== null) await load()
}
onMounted(load)
</script>
<template>
  <section>
    <h2>系统配置</h2><form class="identity-toolbar" @submit.prevent="load"><label>配置键前缀<input v-model="prefix" maxlength="128" placeholder="例如 m2.room." /></label><button :disabled="loading || writing">查询</button></form>
    <p v-if="!allowed" role="status">当前账号没有系统配置修改权限，请刷新当前权限。</p>
    <form v-if="allowed" class="form" @submit.prevent="initializeRoom">
      <h3>为新教室启用预约</h3>
      <fieldset :disabled="writing">
        <label>教室 ID<input v-model="roomId" type="text" inputmode="numeric" maxlength="19" pattern="[1-9][0-9]*" required placeholder="从空间管理取得实际教室 ID" /></label>
        <label>最长预约时间（分钟）<input v-model="minutes" type="text" inputmode="numeric" maxlength="10" pattern="[0-9]+" required /></label>
      </fieldset>
      <p class="muted">请输入实际教室 ID 和 60 至 2147483647 的整数分钟。已有配置不会覆盖；初始化时长后，还需确认审批链和开放时间。</p>
      <p v-if="initializeError" class="error" role="alert">{{ initializeError }}</p>
      <p v-if="initializeNote" class="success" role="status">{{ initializeNote }}</p>
      <div class="actions"><button class="primary" :disabled="writing">{{ initializeBusy ? '正在初始化…' : '初始化预约时长' }}</button></div>
    </form>
    <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p><p v-if="note" class="success" role="status">{{ note }}</p>
    <form v-if="selected && allowed" class="form" @submit.prevent="save"><h3>{{ selected.key }} · 当前版本 {{ selected.version }}</h3><fieldset :disabled="writing"><label class="wide">新配置值（JSON）<textarea v-model="value" required spellcheck="false" /></label></fieldset>
      <p class="muted">教室最长预约时间使用整数分钟，范围为60至2147483647；此表单只修改已存在的配置。</p>
      <div class="actions"><button class="primary" :disabled="writing">保存配置</button><button type="button" :disabled="writing" @click="selected = null">取消</button></div></form>
    <p v-if="loading">正在加载配置…</p>
    <div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动"><table><thead><tr><th>配置键</th><th>当前值</th><th>版本 / 更新时间</th><th>操作</th></tr></thead><tbody><tr v-for="row in rows" :key="row.key"><td>{{ row.key }}</td><td><pre>{{ JSON.stringify(row.value, null, 2) }}</pre></td><td>{{ row.version }}<br /><span class="muted">{{ row.updatedAt }}</span></td><td><button :disabled="writing || !allowed" @click="edit(row)">修改</button></td></tr><tr v-if="!loading && !rows.length"><td colspan="4">没有匹配的配置</td></tr></tbody></table></div>
  </section>
</template>
