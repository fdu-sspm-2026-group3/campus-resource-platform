<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { ROOT, directories, describe, useAction } from './ui'
import Pager from './Pager.vue'
import type { AdminUser, DirectoryEntry, Page } from './types'
const emit = defineEmits<{ changed: [] }>()
const rows = ref<AdminUser[]>([]), roles = ref<DirectoryEntry[]>([]), departments = ref<DirectoryEntry[]>([])
const page = ref(0), total = ref(0), loading = ref(false), loadError = ref('')
const form = ref(false), editing = ref<number | null>(null), removeId = ref<number | null>(null)
const username = ref(''), displayName = ref(''), password = ref(''), departmentId = ref<number | null>(null)
const enabled = ref(true), roleIds = ref<number[]>([])
const action = useAction()
const { busy, error, note } = action
const filters = reactive({ text: '', department: '', status: '' })
let applied = { ...filters }
const matches = ref<AdminUser[] | null>(null)
const shown = computed(() => matches.value ? matches.value.slice(page.value * 20, (page.value + 1) * 20) : rows.value)
let sequence = 0
onBeforeUnmount(() => { sequence++ })
async function load(next = page.value) {
  const run = ++sequence, actor = identitySession.profile.value?.id
  const current = () => run === sequence && actor === identitySession.profile.value?.id
  page.value = next; loading.value = true; loadError.value = ''
  rows.value = []; matches.value = null; total.value = 0
  try {
    const filter = applied
    const searching = Boolean(filter.text || filter.department || filter.status)
    const [result, catalog, units] = await Promise.all([
      http.get<Page<AdminUser>>(ROOT + '/admin/users?page=' + (searching ? '0&size=100' : next)),
      directories('roles'), directories('departments'),
    ])
    if (!current()) return
    roles.value = catalog.filter(row => !row.serviceOwned); departments.value = units
    if (!searching) {
      rows.value = result.items; total.value = result.total
      if (!rows.value.length && next > 0) await load(Math.min(next - 1, Math.max(0, Math.ceil(result.total / 20) - 1)))
      return
    }
    // 现有接口只支持分页。小规模目录内取齐再筛选，避免把当前页误当全集。
    if (result.total > 2000) throw new Error('用户超过当前网页可检索范围，请使用列表分页。')
    const found = new Map(result.items.map(row => [row.id, row]))
    for (let index = 1; index * 100 < result.total; index++) {
      const part = await http.get<Page<AdminUser>>(ROOT + `/admin/users?page=${index}&size=100`)
      if (!current()) return
      if (part.total !== result.total) throw new Error('用户列表在查询期间发生变化，请重新查询。')
      part.items.forEach(row => found.set(row.id, row))
    }
    if (found.size !== result.total) throw new Error('用户列表在查询期间发生变化，请重新查询。')
    const text = filter.text.toLowerCase()
    matches.value = [...found.values()].filter(row =>
      (!text || row.username.toLowerCase().includes(text) || row.displayName.toLowerCase().includes(text))
      && (!filter.department || (filter.department === 'unassigned' ? row.departmentId === null : String(row.departmentId) === filter.department))
      && (!filter.status || row.enabled === (filter.status === 'enabled')))
    total.value = matches.value.length
    page.value = Math.min(next, Math.max(0, Math.ceil(total.value / 20) - 1))
  } catch (failure) { if (current()) loadError.value = describe(failure) }
  finally { if (current()) loading.value = false }
}
function search() {
  applied = { ...filters, text: filters.text.trim() }
  return load(0)
}
function clearSearch() {
  Object.assign(filters, { text: '', department: '', status: '' })
  return search()
}
function changePage(next: number) {
  if (matches.value) page.value = next
  else void load(next)
}
function open(row?: AdminUser) {
  action.open(); editing.value = row?.id ?? null; username.value = row?.username ?? ''
  displayName.value = row?.displayName ?? ''; departmentId.value = row?.departmentId ?? null
  enabled.value = row?.enabled ?? true; roleIds.value = [...(row?.roleIds ?? [])]; password.value = ''; form.value = true
}
async function save() {
  const sortedRoles = [...roleIds.value].sort((a, b) => a - b)
  const body: Record<string, unknown> = { displayName: displayName.value, departmentId: departmentId.value, enabled: enabled.value }
  if (password.value) body.password = password.value
  const id = editing.value
  const payload = id ? body : { ...body, username: username.value, password: password.value, roleIds: sortedRoles }
  const result = await action.run({ id, payload, roleIds: sortedRoles }, async key => {
    if (!id) return http.post<AdminUser>(ROOT + '/admin/users', payload, { idempotencyKey: key })
    await http.put<AdminUser>(ROOT + '/admin/users/' + id, body, { idempotencyKey: key + ':profile' })
    try {
      return await http.put<AdminUser>(ROOT + '/admin/users/' + id + '/roles', { roleIds: sortedRoles }, { idempotencyKey: key + ':roles' })
    } catch (failure) { throw new Error('资料已保存，角色保存失败。可保留表单重试：' + describe(failure)) }
  })
  if (result !== null) { form.value = false; password.value = ''; await load(); emit('changed') }
}
async function remove(row: AdminUser) {
  const path = ROOT + '/admin/users/' + row.id
  if (await action.run({ delete: row.id }, key => http.del(path, { idempotencyKey: key })) !== null) {
    removeId.value = null; await load(); emit('changed')
  }
}
onMounted(() => load())
</script>
<template>
  <section>
    <div class="identity-toolbar"><h2>用户管理</h2><button :disabled="busy || loading" @click="open()">新增用户</button><button :disabled="busy || loading" @click="load()">刷新</button></div>
    <form class="form" @submit.prevent="search">
      <fieldset :disabled="busy || loading">
        <label>账号或姓名<input v-model="filters.text" type="search" maxlength="128" /></label>
        <label>筛选院系<select v-model="filters.department">
          <option value="">全部院系</option><option value="unassigned">未分配院系</option>
          <option v-for="unit in departments" :key="unit.id" :value="String(unit.id)">{{ unit.name }}</option>
        </select></label>
        <label>筛选状态<select v-model="filters.status">
          <option value="">全部状态</option><option value="enabled">启用</option><option value="disabled">停用</option>
        </select></label>
        <div class="actions"><button type="submit">查询用户</button><button type="button" @click="clearSearch">清除筛选</button></div>
      </fieldset>
    </form>
    <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p><p v-if="note" class="success" role="status">{{ note }}</p>
    <form v-if="form" class="form" @submit.prevent="save"><h3>{{ editing ? '编辑用户' : '新增用户' }}</h3>
      <fieldset :disabled="busy">
        <label>账号<input v-model="username" required pattern="[A-Za-z0-9][A-Za-z0-9._-]{2,63}" maxlength="64" :disabled="editing !== null" autocomplete="off" /></label>
        <label>姓名<input v-model="displayName" required maxlength="128" /></label>
        <label>所属院系<select v-model="departmentId"><option :value="null">未分配院系</option><option v-for="unit in departments" :key="unit.id" :value="unit.id">{{ unit.name }}</option></select></label>
        <label>{{ editing ? '新密码（留空保留原密码）' : '初始密码' }}<input v-model="password" type="password" :required="!editing" minlength="12" maxlength="72" autocomplete="new-password" /><span class="muted">至少12个字符，中文等字符合计不超过72字节。</span></label>
        <label class="check"><input v-model="enabled" type="checkbox" />启用账号</label>
        <label class="wide">角色（可多选）<select v-model="roleIds" multiple size="6"><option v-for="role in roles" :key="role.id" :value="role.id">{{ role.name }} · {{ role.code }}</option></select></label>
      </fieldset>
      <div class="actions"><button class="primary" :disabled="busy">{{ busy ? '保存中…' : '保存用户' }}</button><button type="button" :disabled="busy" @click="form = false; password = ''">取消</button></div>
    </form>
    <p v-if="loading" role="status">正在加载用户…</p>
    <div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动"><table><thead><tr><th>账号 / 姓名</th><th>院系</th><th>角色</th><th>状态</th><th>操作</th></tr></thead><tbody>
      <tr v-for="row in shown" :key="row.id"><td>{{ row.username }}<br /><span class="muted">{{ row.displayName }}</span></td><td>{{ departments.find(unit => unit.id === row.departmentId)?.name || '未分配' }}</td><td>{{ row.roleIds.map(id => roles.find(role => role.id === id)?.name || id).join('、') || '无角色' }}</td><td>{{ row.enabled ? '启用' : '停用' }}</td><td><div class="actions"><button :disabled="busy" @click="open(row)">编辑</button><button v-if="removeId !== row.id" class="danger" :disabled="busy" @click="removeId = row.id">删除</button><template v-else><button class="danger" :disabled="busy" @click="remove(row)">确认删除</button><button @click="removeId = null">取消</button></template></div></td></tr>
      <tr v-if="!loading && !loadError && !shown.length"><td colspan="5">{{ matches ? '没有符合筛选的用户' : '暂无用户' }}</td></tr></tbody></table></div>
    <Pager :page="page" :total="total" :busy="busy || loading" @change="changePage" />
  </section>
</template>
