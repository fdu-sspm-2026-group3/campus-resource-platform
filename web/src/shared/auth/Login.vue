<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/shared/api/http'
import { identitySession } from './session'
import { safeNext } from './policy'
import { useAction } from '@/admin/identity/ui'
import '@/admin/identity/identity.css'
const route = useRoute(), router = useRouter()
const username = ref(''), password = ref('')
const action = useAction()
const { busy, error } = action
async function submit() {
  let expiredAttempt = false
  const result = await action.run({ username: username.value, password: password.value }, key =>
    identitySession.login(username.value, password.value, key).catch(failure => {
      expiredAttempt = failure instanceof ApiError && failure.code === 'UNAUTHENTICATED'
      throw failure
    }))
  if (result) { password.value = ''; await router.replace(safeNext(route.query.next, result)) }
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
  <section class="identity csp-card" style="max-width: 460px; margin: 2rem auto">
    <h1>登录校园资源平台</h1><p class="muted">使用平台账号登录，系统会按当前权限开放功能。</p>
    <p v-if="route.query.unavailable" class="error" role="alert">暂时无法确认登录状态。请重试，或使用账号重新登录。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <form @submit.prevent="submit"><fieldset :disabled="busy">
      <label class="wide">账号<input v-model="username" required autocomplete="username" maxlength="128" /></label>
      <label class="wide">密码<input v-model="password" type="password" required autocomplete="current-password" maxlength="128" /></label>
    </fieldset><div class="actions"><button class="primary" :disabled="busy">{{ busy ? '正在登录…' : '登录' }}</button><button v-if="route.query.unavailable" type="button" :disabled="busy" @click="retrySession">重试当前登录状态</button></div></form>
  </section>
</template>
