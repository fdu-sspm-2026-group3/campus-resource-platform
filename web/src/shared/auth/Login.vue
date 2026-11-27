<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/shared/api/http'
import { identitySession } from './session'
import { safeNext } from './policy'
import { useAction } from '@/admin/identity/ui'
import AuthLayout from './AuthLayout.vue'
import './auth.css'
import { loadOwnPreferences } from '@/shared/account/preferences'
const route = useRoute(), router = useRouter()
const username = ref(typeof route.query.username === 'string' ? route.query.username : ''), password = ref('')
const showPassword = ref(false)
const action = useAction()
const { busy, error } = action
async function submit() {
  let expiredAttempt = false
  const result = await action.run({ username: username.value, password: password.value }, key =>
    identitySession.login(username.value, password.value, key).catch(failure => {
      expiredAttempt = failure instanceof ApiError && failure.code === 'UNAUTHENTICATED'
      throw failure
    }))
  if (result) {
    password.value = ''
    const own = await loadOwnPreferences()
    const preferred = own?.preferences.defaultWorkspace
    const { workspaces } = await import('./policy')
    await router.replace(safeNext(route.query.next ?? workspaces(result).find(v => v.key === preferred)?.path, result))
  }
  else if (expiredAttempt) { const message = error.value; action.open(); error.value = message }
}
async function retrySession() {
  try {
    const profile = await identitySession.refresh()
    if (profile) await router.replace(safeNext(route.query.next, profile))
    else error.value = '请使用有效账号登录。'
  } catch { error.value = '暂时无法连接身份服务，请稍后重试。' }
}
</script>
<template>
  <AuthLayout>
    <span class="auth-label">WELCOME BACK</span>
    <h2>登录校园资源平台</h2><p class="auth-description">欢迎回来。你的座位、申请与工单，都在这里。</p>
    <p v-if="route.query.unavailable" class="auth-error" role="alert">暂时无法确认登录状态。请重试，或使用账号重新登录。</p>
    <p v-if="error" class="auth-error" role="alert">{{ error }}</p>
    <p v-if="route.query.passwordChanged" role="status">密码已修改，请使用新密码登录。</p>
    <form class="auth-form" @submit.prevent="submit"><fieldset :disabled="busy">
      <label>账号<input v-model="username" required autocomplete="username" maxlength="128" placeholder="输入你的校园账号" /></label>
      <label>密码<input v-model="password" :type="showPassword ? 'text' : 'password'" required autocomplete="current-password" maxlength="128" placeholder="输入密码" /></label>
      <button type="button" class="auth-secondary" :aria-pressed="showPassword" @click="showPassword = !showPassword">{{ showPassword ? '隐藏密码' : '显示密码' }}</button>
    </fieldset><button class="auth-submit" :disabled="busy">{{ busy ? '正在登录…' : '登录 →' }}</button>
      <button v-if="route.query.unavailable" class="auth-secondary" type="button" :disabled="busy" @click="retrySession">重试当前登录状态</button>
      <p class="auth-note">首次使用？点击右上角“创建账号”。教师、审批和维修身份由管理员开通。</p>
      <details class="auth-note"><summary>忘记密码？</summary><p>请联系项目管理员核验账号后重置。当前未接入学校统一认证与自助找回。</p></details>
    </form>
  </AuthLayout>
</template>
