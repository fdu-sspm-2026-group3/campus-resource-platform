<script setup lang="ts">
import { computed, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, directories, describe, useAction } from './ui'
import DirectoryPanel from './DirectoryPanel.vue'
import type { DirectoryEntry } from './types'
const emit = defineEmits<{ changed: [] }>()
const mode = ref<'roles' | 'permissions'>('roles')
const selected = ref<DirectoryEntry | null>(null), permissions = ref<DirectoryEntry[]>([]), ids = ref<number[]>([])
const loading = ref(false), loadError = ref('')
const action = useAction()
const { busy, error, note } = action
const serviceGrants = new Set(['AUDIT_SUBMIT', 'IDENTITY_AUTHORIZE_ANY', 'SEAT_STATE_HISTORY_READ'])
const choices = computed(() => permissions.value.filter(p => !selected.value?.serviceOwned || serviceGrants.has(p.code)))
async function select(row: DirectoryEntry) {
  if (busy.value) return
  selected.value = row; loading.value = true; loadError.value = ''; action.open()
  try {
    const [catalog, bound] = await Promise.all([directories('permissions'), http.get<{ permissionIds: number[] }>(ROOT + '/admin/roles/' + row.id + '/permissions')])
    permissions.value = catalog; ids.value = bound.permissionIds
  } catch (failure) { loadError.value = describe(failure) }
  finally { loading.value = false }
}
async function save() {
  if (!selected.value) return
  const path = ROOT + '/admin/roles/' + selected.value.id + '/permissions'
  const body = { permissionIds: [...ids.value].sort((a, b) => a - b) }
  if (await action.run({ path, body }, key => http.put(path, body, { idempotencyKey: key })) !== null) emit('changed')
}
</script>
<template>
  <section>
    <div class="identity-toolbar"><button :disabled="busy" :class="{ active: mode === 'roles' }" @click="mode = 'roles'; selected = null">角色</button><button :disabled="busy" :class="{ active: mode === 'permissions' }" @click="mode = 'permissions'; selected = null">权限</button></div>
    <DirectoryPanel :locked="busy" :key="mode" :kind="mode" @select="select" @changed="emit('changed')" />
    <form v-if="selected" class="form" @submit.prevent="save">
      <h3>{{ selected.name }} · 分配权限</h3>
      <p v-if="selected.serviceOwned" class="muted">服务专用角色仅可选择服务调用权限。</p>
      <p v-if="loading">正在加载权限…</p>
      <p v-if="loadError || error" class="error" role="alert">{{ loadError || error }}</p>
      <p v-if="note" class="success" role="status">{{ note }}</p>
      <fieldset :disabled="busy || loading"><div class="checks wide"><label v-for="permission in choices" :key="permission.id" class="check"><input v-model="ids" type="checkbox" :value="permission.id" />{{ permission.name }} <span class="muted">{{ permission.code }}</span></label></div></fieldset>
      <div class="actions"><button class="primary" :disabled="busy || loading || !!loadError">保存权限</button><button type="button" :disabled="busy" @click="selected = null">关闭</button></div>
    </form>
  </section>
</template>
