<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, directories, describe, permissionName, useAction } from './ui'
import type { DirectoryEntry, ServiceAccount } from './types'
const rows = ref<ServiceAccount[]>([]), catalog = ref<DirectoryEntry[]>([]), loading = ref(false), loadError = ref('')
const form = ref(false), username = ref(''), password = ref(''), service = ref('m2-room')
const grants = ref<string[]>(['AUDIT_SUBMIT']), selected = ref<ServiceAccount | null>(null), removeId = ref<number | null>(null)
const issued = ref<Record<string, unknown> | null>(null)
const allowed = ['AUDIT_SUBMIT', 'IDENTITY_AUTHORIZE_ANY', 'SEAT_STATE_HISTORY_READ']
const action = useAction()
const { busy, error, note } = action
async function load() {
  loading.value = true; loadError.value = ''
  try {
    const [accounts, permissions] = await Promise.all([http.get<{ items: ServiceAccount[] }>(ROOT + '/admin/service-accounts'), directories('permissions')])
    rows.value = accounts.items; catalog.value = permissions
  } catch (failure) { loadError.value = describe(failure) }
  finally { loading.value = false }
}
function open(row?: ServiceAccount) {
  action.open(); selected.value = row ?? null; grants.value = row ? [...row.permissions] : ['AUDIT_SUBMIT']
  username.value = ''; password.value = ''; form.value = true; issued.value = null
}
function generate() { password.value = Array.from(crypto.getRandomValues(new Uint8Array(24)), n => n.toString(16).padStart(2, '0')).join('') }
async function save() {
  const account = selected.value
  const body = account
    ? { permissionIds: catalog.value.filter(p => grants.value.includes(p.code)).map(p => p.id).sort((a, b) => a - b) }
    : { username: username.value, password: password.value, service: service.value, permissions: [...grants.value].sort() }
  const path = ROOT + (account ? '/admin/roles/' + account.roleId + '/permissions' : '/admin/service-accounts')
  const result = await action.run({ path, body }, key => account
    ? http.put(path, body, { idempotencyKey: key })
    : http.post<ServiceAccount>(path, body, { idempotencyKey: key }))
  if (result !== null) {
    if (!account) issued.value = { ...body, id: (result as ServiceAccount).id }
    form.value = false; password.value = ''; await load()
  }
}
function download() {
  if (!issued.value) return
  const link = document.createElement('a')
  const url = URL.createObjectURL(new Blob([JSON.stringify(issued.value, null, 2)], { type: 'application/json' }))
  link.href = url; link.download = String(issued.value.service) + '-credentials.json'; link.click(); URL.revokeObjectURL(url)
}
async function revoke(row: ServiceAccount) {
  const path = ROOT + '/admin/service-accounts/' + row.id
  if (await action.run({ path, revoke: true }, key => http.del(path, { idempotencyKey: key })) !== null) { removeId.value = null; await load() }
}
onMounted(load)
</script>
<template>
  <section><div class="identity-toolbar"><h2>服务账号</h2><button :disabled="busy || loading" @click="open()">发行服务账号</button><button :disabled="busy || loading" @click="load()">刷新</button></div>
    <p class="muted">每个服务只有一个有效账号。权限调整在身份服务立即生效；其他服务依各自凭据刷新规则生效。</p>
    <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p><p v-if="note" class="success" role="status">{{ note }}</p>
    <div v-if="issued" class="form"><p>账号已发行。离开本面板后不会保留原始口令；请下载凭据并作为秘密文件保管。</p><button @click="download">下载本次服务凭据</button><button @click="issued = null">清除本次凭据</button></div>
    <form v-if="form" class="form" @submit.prevent="save"><h3>{{ selected ? selected.username + ' · 调整权限' : '发行服务账号' }}</h3><fieldset :disabled="busy">
      <template v-if="!selected"><label>服务<select v-model="service"><option v-for="s in ['m1-seat','m2-room','m3-ticket','d-space','d-notify']" :key="s">{{ s }}</option></select></label>
        <label>账号<input v-model="username" required pattern="[A-Za-z][A-Za-z0-9._-]{2,63}" maxlength="64" autocomplete="off" /></label>
        <label>服务口令<input v-model="password" type="password" required minlength="12" maxlength="128" autocomplete="new-password" /></label><div class="actions"><button type="button" @click="generate">生成随机口令</button></div></template>
      <div class="checks wide"><label v-for="code in allowed" :key="code" class="check"><input v-model="grants" type="checkbox" :value="code" />{{ permissionName[code] }}</label></div>
    </fieldset><div class="actions"><button class="primary" :disabled="busy">{{ selected ? '保存权限' : '发行账号' }}</button><button type="button" :disabled="busy" @click="form = false; password = ''">取消</button></div></form>
    <p v-if="loading">正在加载服务账号…</p><div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动"><table><thead><tr><th>服务</th><th>账号 / 编号</th><th>当前权限</th><th>操作</th></tr></thead><tbody><tr v-for="row in rows" :key="row.id"><td>{{ row.service }}</td><td>{{ row.username }}<br /><span class="muted">{{ row.id }}</span></td><td>{{ row.permissions.map(code => permissionName[code] || code).join('、') || '无权限' }}</td><td><div class="actions"><button :disabled="busy || !row.roleId" @click="open(row)">调整权限</button><button v-if="removeId !== row.id" class="danger" :disabled="busy" @click="removeId = row.id">撤销</button><template v-else><button class="danger" :disabled="busy" @click="revoke(row)">确认撤销</button><button @click="removeId = null">取消</button></template></div></td></tr><tr v-if="!loading && !rows.length"><td colspan="4">暂无有效服务账号</td></tr></tbody></table></div>
  </section>
</template>
