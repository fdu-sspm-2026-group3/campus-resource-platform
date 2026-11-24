<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, describe, useAction } from './ui'
import Pager from './Pager.vue'
import type { DirectoryEntry, Page } from './types'
const props = defineProps<{ kind: 'departments' | 'roles' | 'permissions'; locked?: boolean }>()
const emit = defineEmits<{ changed: []; select: [row: DirectoryEntry] }>()
const titles = { departments: '院系管理', roles: '角色目录', permissions: '权限目录' }
const rows = ref<DirectoryEntry[]>([]), total = ref(0), page = ref(0), loading = ref(false), loadError = ref('')
const form = ref(false), editing = ref<number | null>(null), removeId = ref<number | null>(null)
const code = ref(''), name = ref(''), description = ref('')
const action = useAction()
const { busy, error, note } = action
async function load(next = page.value) {
  page.value = next; loading.value = true; loadError.value = ''
  try {
    const result = await http.get<Page<DirectoryEntry>>(ROOT + '/admin/' + props.kind + '?page=' + next)
    rows.value = result.items; total.value = result.total
    if (!rows.value.length && next > 0) await load(next - 1)
  } catch (failure) { loadError.value = describe(failure) }
  finally { loading.value = false }
}
function open(row?: DirectoryEntry) {
  if (props.locked) return
  action.open(); form.value = true; editing.value = row?.id ?? null
  code.value = row?.code ?? ''; name.value = row?.name ?? ''; description.value = row?.description ?? ''
}
async function save() {
  const body = { name: name.value, description: description.value || null }
  const path = ROOT + '/admin/' + props.kind + (editing.value ? '/' + editing.value : '')
  const payload = editing.value ? body : { code: code.value, ...body }
  const result = await action.run({ path, payload }, key => editing.value
    ? http.put<DirectoryEntry>(path, payload, { idempotencyKey: key })
    : http.post<DirectoryEntry>(path, payload, { idempotencyKey: key }))
  if (result !== null) { form.value = false; await load(); emit('changed') }
}
async function remove(row: DirectoryEntry) {
  const path = ROOT + '/admin/' + props.kind + '/' + row.id
  if (await action.run({ path, delete: true }, key => http.del(path, { idempotencyKey: key })) !== null) {
    removeId.value = null; await load(); emit('changed')
  }
}
onMounted(() => load())
</script>
<template>
  <section>
    <div class="identity-toolbar"><h2>{{ titles[kind] }}</h2><button :disabled="busy || locked" @click="open()">新增</button><button :disabled="loading || busy || locked" @click="load()">刷新</button></div>
    <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p>
    <p v-if="note" class="success" role="status">{{ note }}</p>
    <form v-if="form" class="form" @submit.prevent="save">
      <fieldset :disabled="busy || locked">
        <label>编码<input v-model="code" required pattern="[A-Z][A-Z0-9_-]{0,63}" maxlength="64" :disabled="editing !== null" /></label>
        <label>名称<input v-model="name" required maxlength="128" /></label>
        <label class="wide">描述<textarea v-model="description" maxlength="512" /></label>
      </fieldset>
      <div class="actions"><button class="primary" :disabled="busy || locked">{{ busy ? '保存中…' : '保存' }}</button><button type="button" :disabled="busy || locked" @click="form = false">取消</button></div>
    </form>
    <p v-if="loading" role="status">正在加载…</p>
    <div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动">
      <table><thead><tr><th>编码</th><th>名称</th><th>描述</th><th>操作</th></tr></thead>
        <tbody><tr v-for="row in rows" :key="row.id"><td>{{ row.code }} <span v-if="row.builtIn" class="badge">内置</span><span v-if="row.serviceOwned" class="badge">服务专用</span></td><td>{{ row.name }}</td><td>{{ row.description || '—' }}</td><td><div class="actions">
          <button :disabled="busy || locked" @click="open(row)">编辑</button>
          <button v-if="kind === 'roles'" :disabled="busy || locked" @click="emit('select', row)">分配权限</button>
          <template v-if="!row.builtIn && !row.serviceOwned"><button v-if="removeId !== row.id" class="danger" :disabled="busy || locked" @click="removeId = row.id">删除</button><template v-else><button class="danger" :disabled="busy || locked" @click="remove(row)">确认删除</button><button @click="removeId = null">取消</button></template></template>
        </div></td></tr><tr v-if="!loading && !rows.length"><td colspan="4">暂无记录</td></tr></tbody>
      </table>
    </div>
    <Pager :page="page" :total="total" :busy="loading || busy" @change="load" />
  </section>
</template>
