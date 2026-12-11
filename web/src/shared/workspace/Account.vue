<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { identitySession } from '@/shared/auth/session'
import { workspaces } from '@/shared/auth/policy'
import { useOwnProfile } from '@/shared/account/profile'
import AvatarEditor from '@/shared/account/AvatarEditor.vue'
import FormErrors from '@/shared/components/FormErrors.vue'
import { beforeUnload } from '@/shared/forms/drafts'
import { http } from '@/shared/api/http'
const profile = identitySession.profile
const state = useOwnProfile()
const { current, form, busy, loading, error, notice, dirty } = state
const submitted = ref(false), rooms = ref<{ roomId: number; name: string; location: string }[]>([])
const options = computed(() => profile.value ? workspaces(profile.value) : [])
const issues = computed(() => {
  if (!submitted.value) return []
  const values = []
  if (!form.displayName.trim() || [...form.displayName].length > 128) values.push({ id: 'account-name', label: '显示名称', message: '请填写1–128个字符。' })
  if (form.phone && !/^1[3-9]\d{9}$/.test(form.phone)) values.push({ id: 'account-phone', label: '手机号', message: '请填写11位手机号，或留空。' })
  if (form.email && !/^[^\s@]+@[^\s@.]+(?:\.[^\s@.]+)+$/.test(form.email)) values.push({ id: 'account-email', label: '邮箱', message: '请填写有效邮箱，或留空。' })
  return values
})
async function save() { submitted.value = true; if (!issues.value.length) await state.save() }
const stopUnload = beforeUnload(dirty)
onBeforeRouteLeave(() => !dirty.value || window.confirm('个人资料尚未保存。离开将放弃这些修改，确认离开？'))
onMounted(() => {
  void state.load()
  void http.get<typeof rooms.value>('/api/d/space/v2/consumer/rooms?active=true').then(value => { rooms.value = value }).catch(() => {})
})
onBeforeUnmount(() => { state.dispose(); stopUnload() })
</script>
<template>
  <div v-if="profile" class="account-page">
    <section class="csp-card">
      <h2>个人资料</h2><p>登录账号 {{ profile.username }} · 可选资料不影响日常使用。</p>
      <p v-if="loading" role="status">正在读取个人资料…</p>
      <p v-if="error" role="alert">{{ error }} <button type="button" class="csp-btn" :disabled="busy" @click="state.load">重新载入</button></p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <form v-if="current" class="account-form" novalidate @submit.prevent="save">
        <FormErrors :issues="issues" />
        <fieldset :disabled="busy">
          <label>显示名称<input id="account-name" v-model="form.displayName" autocomplete="nickname" required maxlength="128" /><small>用于当前展示，不代表已核验真实姓名。</small></label>
          <label>手机号（可选）<input id="account-phone" v-model="form.phone" type="tel" autocomplete="tel" inputmode="tel" /><small>未验证，仅本人资料可见；报修时可主动填入。</small></label>
          <label>邮箱（可选）<input id="account-email" v-model="form.email" type="email" autocomplete="email" /><small>未验证，不能用于找回密码。</small></label>
          <AvatarEditor v-model="form.avatar" />
          <h3>使用偏好</h3>
          <label>默认工作台<select v-model="form.preferences.defaultWorkspace"><option v-for="view in options" :key="view.key" :value="view.key">{{ view.label }}</option></select></label>
          <label>常用教室<select v-model="form.preferences.preferredRoomId"><option :value="null">不指定</option><option v-for="room in rooms" :key="room.roomId" :value="room.roomId">{{ room.name }} · {{ room.location }}</option></select><small>仅辅助选择，实际开放与可用状态以查询为准。</small></label>
          <label>插座偏好<select v-model="form.preferences.powerSocketType"><option value="">不限</option><option value="FIXED">固定插座</option><option value="RAIL">轨道插座</option><option value="NONE">无需插座</option></select></label>
          <div class="account-actions"><button class="csp-btn csp-btn-primary" :aria-busy="busy">{{ busy ? '保存中…' : '保存资料' }}</button>
            <button type="button" class="csp-btn" @click="state.cancel">取消修改</button><span v-if="dirty">有未保存修改</span></div>
        </fieldset>
      </form>
    </section>
    <section class="csp-card">
      <h2>账号安全</h2>
      <RouterLink class="csp-btn" to="/student/account/password">修改密码</RouterLink>
    </section>
    <section class="csp-card"><h2>校园身份与通知</h2>
      <p>院系：{{ current?.departmentName || '待管理员登记' }} · {{ current?.departmentStatus === 'ASSIGNED' ? '院系已登记' : '尚未登记院系' }}</p>
      <p>院系与教师、审批、维修权限由管理员核验后配置。请提供账号和院系证明；本页不能自行授予身份。</p>
      <RouterLink to="/student/notifications" class="csp-btn">通知与通知偏好</RouterLink>
      <details><summary>账号与身份帮助</summary><p>忘记密码或校园身份有误，请联系项目管理员核验处理。当前未接入学校统一认证与自助找回。</p></details>
    </section>
  </div>
</template>
