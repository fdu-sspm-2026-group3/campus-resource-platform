<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, describe } from './ui'
import { identitySession } from '@/shared/auth/session'
import UsersPanel from './UsersPanel.vue'
import DirectoryPanel from './DirectoryPanel.vue'
import RolePanel from './RolePanel.vue'
import ConfigPanel from './ConfigPanel.vue'
import RecordsPanel from './RecordsPanel.vue'
import ServicesPanel from './ServicesPanel.vue'
import type { IdentityProfile } from './types'
import './identity.css'
const props = withDefaults(defineProps<{ profile?: IdentityProfile | null }>(), { profile: null })
const current = ref<IdentityProfile | null>(props.profile), active = ref(''), error = ref('')
watch(() => props.profile, value => { current.value = value })
const tabs = computed(() => [
  { key: 'users', label: '用户管理', permission: 'IDENTITY_MANAGE' },
  { key: 'departments', label: '院系管理', permission: 'IDENTITY_MANAGE' },
  { key: 'roles', label: '角色与权限', permission: 'IDENTITY_MANAGE' },
  { key: 'services', label: '服务账号', permission: 'IDENTITY_MANAGE' },
  { key: 'config', label: '系统配置', permission: 'SYSTEM_CONFIG_WRITE' },
  { key: 'audit', label: '操作审计', permission: 'AUDIT_READ' },
  { key: 'changes', label: '变更记录', permission: 'IDENTITY_MANAGE' },
].filter(tab => current.value?.permissions.includes(tab.permission)))
watch(tabs, value => { if (!value.some(tab => tab.key === active.value)) active.value = value[0]?.key ?? '' }, { immediate: true })
async function refreshProfile() {
  error.value = ''
  try { current.value = await http.get<IdentityProfile>(ROOT + '/me'); identitySession.profile.value = current.value }
  catch (failure) { error.value = describe(failure); current.value = null }
}
onMounted(() => { if (!props.profile) void refreshProfile() })
</script>
<template>
  <section class="identity csp-card">
    <div class="identity-head"><div><h2>身份与权限</h2><span v-if="current" class="muted">{{ current.displayName }} · {{ current.username }}</span></div><button @click="refreshProfile">刷新当前权限</button></div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="!tabs.length" role="status">当前账号没有身份管理权限。<router-link to="/login">切换登录账号</router-link></p>
    <template v-else>
      <nav class="identity-tabs" aria-label="身份管理功能"><button v-for="tab in tabs" :key="tab.key" :class="{ active: active === tab.key }" :aria-pressed="active === tab.key" @click="active = tab.key">{{ tab.label }}</button></nav>
      <UsersPanel v-if="active === 'users'" @changed="refreshProfile" />
      <DirectoryPanel v-else-if="active === 'departments'" kind="departments" @changed="refreshProfile" />
      <RolePanel v-else-if="active === 'roles'" @changed="refreshProfile" />
      <ServicesPanel v-else-if="active === 'services'" />
      <ConfigPanel v-else-if="active === 'config'" :permissions="current?.permissions ?? []" />
      <RecordsPanel v-else-if="active === 'audit' || active === 'changes'" :key="active" :mode="active === 'audit' ? 'audit' : 'changes'" />
    </template>
  </section>
</template>
