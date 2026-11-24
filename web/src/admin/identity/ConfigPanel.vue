<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, describe, query, useAction } from './ui'
import type { ConfigEntry } from './types'
const rows = ref<ConfigEntry[]>([]), prefix = ref(''), loading = ref(false), loadError = ref('')
const selected = ref<ConfigEntry | null>(null), value = ref('')
const action = useAction()
const { busy, error, note } = action
async function load() {
  loading.value = true; loadError.value = ''
  try { rows.value = (await http.get<{ items: ConfigEntry[] }>(ROOT + '/configs' + query({ prefix: prefix.value }))).items }
  catch (failure) { loadError.value = describe(failure) }
  finally { loading.value = false }
}
function edit(row: ConfigEntry) { action.open(); selected.value = row; value.value = JSON.stringify(row.value, null, 2) }
async function save() {
  if (!selected.value) return
  let body: { value: unknown }
  try { body = { value: JSON.parse(value.value) } } catch { error.value = '请输入合法的 JSON 值，例如 60、true 或带双引号的文字。'; return }
  const path = ROOT + '/configs/' + encodeURIComponent(selected.value.key)
  if (await action.run({ path, body }, key => http.put(path, body, { idempotencyKey: key })) !== null) {
    selected.value = null; await load()
  }
}
onMounted(load)
</script>
<template>
  <section>
    <h2>系统配置</h2><form class="identity-toolbar" @submit.prevent="load"><label>配置键前缀<input v-model="prefix" maxlength="128" placeholder="例如 m2.room." /></label><button :disabled="loading || busy">查询</button></form>
    <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p><p v-if="note" class="success" role="status">{{ note }}</p>
    <form v-if="selected" class="form" @submit.prevent="save"><h3>{{ selected.key }} · 当前版本 {{ selected.version }}</h3><fieldset :disabled="busy"><label class="wide">新配置值（JSON）<textarea v-model="value" required spellcheck="false" /></label></fieldset>
      <p class="muted">教室最长预约时间使用整数分钟，范围为60至2147483647；本页只修改已存在的配置。</p>
      <div class="actions"><button class="primary" :disabled="busy">保存配置</button><button type="button" :disabled="busy" @click="selected = null">取消</button></div></form>
    <p v-if="loading">正在加载配置…</p>
    <div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动"><table><thead><tr><th>配置键</th><th>当前值</th><th>版本 / 更新时间</th><th>操作</th></tr></thead><tbody><tr v-for="row in rows" :key="row.key"><td>{{ row.key }}</td><td><pre>{{ JSON.stringify(row.value, null, 2) }}</pre></td><td>{{ row.version }}<br /><span class="muted">{{ row.updatedAt }}</span></td><td><button :disabled="busy" @click="edit(row)">修改</button></td></tr><tr v-if="!loading && !rows.length"><td colspan="4">没有匹配的配置</td></tr></tbody></table></div>
  </section>
</template>
