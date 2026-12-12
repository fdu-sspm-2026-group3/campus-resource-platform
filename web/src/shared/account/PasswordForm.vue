<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ApiError, http } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { createIntent } from '@/admin/identity/intent'
import { passwordError, passwordProgress } from '@/shared/forms/validation'
const router = useRouter(), current = ref(''), next = ref(''), confirmation = ref('')
const visible = ref(false), busy = ref(false), error = ref(''), capsLock = ref(false)
const hint = computed(() => passwordProgress(next.value)), intent = createIntent()
const actor = () => `${authGeneration.value}:${identitySession.profile.value?.id ?? ''}`
let alive = true
const stop = watch(actor, () => {
  current.value = next.value = confirmation.value = ''; error.value = ''; busy.value = false
}, { flush: 'sync' })
onBeforeUnmount(() => { alive = false; stop(); current.value = next.value = confirmation.value = '' })
async function submit() {
  if (busy.value) return
  error.value = !current.value ? '请填写当前密码。' : passwordError(next.value)
    || (next.value !== confirmation.value ? '两次新密码不一致。' : '')
  if (error.value) return
  const owner = actor(), body = { currentPassword: current.value, newPassword: next.value }
  busy.value = true
  try {
    await intent.run(body, key => http.post('/api/d/identity/v1/me/password', body, { idempotencyKey: key }))
    if (!alive || owner !== actor()) return
    current.value = next.value = confirmation.value = ''
    identitySession.clear()
    await router.replace({ path: '/login', query: { passwordChanged: '1' } })
  } catch (failure) { if (!alive || owner !== actor()) return
    error.value = failure instanceof ApiError && failure.status === 401
    ? '当前密码错误或改密凭据已失效，请检查后重试。'
    : failure instanceof ApiError && failure.status === 0 ? '尚未确认修改结果，请保留输入并重试。'
      : failure instanceof ApiError ? failure.message : '修改失败，请重试。' }
  finally { if (alive && owner === actor()) busy.value = false }
}
</script>
<template>
  <section class="csp-card account-page">
    <div><RouterLink to="/student/account">返回个人中心</RouterLink></div>
    <p>修改密码需要当前密码。成功后本页退出，请使用新密码登录。其他已登录会话按原有效期失效。</p>
    <form class="account-form" novalidate @submit.prevent="submit"><fieldset :disabled="busy">
      <label>当前密码<input v-model="current" :type="visible ? 'text' : 'password'" autocomplete="current-password" required /></label>
      <label>新密码<input v-model="next" :type="visible ? 'text' : 'password'" autocomplete="new-password" required
        @keyup="capsLock = $event.getModifierState?.('CapsLock') ?? false" @blur="capsLock = false" /><small aria-live="polite">{{ hint }}</small></label>
      <label>确认新密码<input v-model="confirmation" :type="visible ? 'text' : 'password'" autocomplete="new-password" required /></label>
      <p v-if="capsLock" role="status">大写锁定已开启。</p>
      <button type="button" class="csp-btn" :aria-pressed="visible" @click="visible = !visible">{{ visible ? '隐藏密码' : '显示密码' }}</button>
      <p v-if="error" role="alert">{{ error }}</p>
      <button class="csp-btn csp-btn-primary" :disabled="busy" :aria-busy="busy">{{ busy ? '修改中…' : '修改密码' }}</button>
    </fieldset></form>
  </section>
</template>
