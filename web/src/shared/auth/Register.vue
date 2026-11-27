<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import FormErrors from '@/shared/components/FormErrors.vue'
import AuthLayout from './AuthLayout.vue'
import { useRegistration, type RegistrationResult } from './registration'
import './auth.css'
const state = useRegistration()
const { form, busy, error, fieldErrors, passwordHint, touched } = state
const registered = ref<RegistrationResult | null>(null)
const showPassword = ref(false)
const capsLock = ref(false)
const labels: Record<string, string> = { displayName: '显示名称', username: '账号', password: '密码', confirmPassword: '确认密码' }
const issues = computed(() => Object.entries(fieldErrors.value).map(([field, message]) =>
  ({ id: `register-${field}`, label: labels[field]!, message })))
async function submit() {
  registered.value = await state.submit()
  if (!registered.value && issues.value.length) {
    await nextTick()
    if (typeof document !== 'undefined') document.getElementById(issues.value[0]!.id)?.focus()
  }
}
</script>
<template>
  <AuthLayout registering>
    <span class="auth-label">WELCOME TO CAMPUS</span>
    <h2>创建校园账号</h2>
    <p class="auth-description">从一个账号开始，安排你的校园日常。</p>
    <div v-if="registered" class="auth-success" role="status">
      <strong>账号创建成功</strong><p>{{ registered.displayName }}，现在可以使用 {{ registered.username }} 登录。</p>
      <RouterLink :to="{ path: '/login', query: { username: registered.username } }">前往登录 →</RouterLink>
    </div>
    <form v-else class="auth-form" novalidate @submit.prevent="submit">
      <FormErrors :issues="issues" />
      <p v-if="error && !issues.length" class="auth-error" role="alert">{{ error }}</p>
      <fieldset :disabled="busy">
        <label>显示名称<input id="register-displayName" v-model="form.displayName" autocomplete="nickname" required maxlength="128" placeholder="希望我们怎么称呼你" :aria-invalid="!!fieldErrors.displayName" aria-describedby="register-displayName-error" @blur="touched.displayName = true" /><small id="register-displayName-error">{{ fieldErrors.displayName || '这是展示昵称，可在个人中心修改。' }}</small></label>
        <label>账号<input id="register-username" v-model="form.username" autocomplete="username" required placeholder="例如 zhang_san01" :aria-invalid="!!fieldErrors.username" aria-describedby="register-username-help" @blur="touched.username = true" /><small id="register-username-help">{{ fieldErrors.username || '3–64位字母、数字、下划线或连字符；首位为字母或数字。' }}</small></label>
        <label>密码<input id="register-password" v-model="form.password" :type="showPassword ? 'text' : 'password'" autocomplete="new-password" required placeholder="至少12个字符" :aria-invalid="!!fieldErrors.password" aria-describedby="register-password-help" @blur="touched.password = true; capsLock = false" @keyup="capsLock = $event.getModifierState?.('CapsLock') ?? false" /><small id="register-password-help" aria-live="polite">{{ fieldErrors.password || passwordHint }}</small><small>UTF-8不超过72字节；中文等字符可能占多个字节，粘贴不会被静默截断。</small></label>
        <label>确认密码<input id="register-confirmPassword" v-model="form.confirmPassword" :type="showPassword ? 'text' : 'password'" autocomplete="new-password" required placeholder="再次输入密码" :aria-invalid="!!fieldErrors.confirmPassword" aria-describedby="register-confirmPassword-error" @blur="touched.confirmPassword = true" /><small id="register-confirmPassword-error">{{ fieldErrors.confirmPassword || '再次输入相同密码。' }}</small></label>
        <p v-if="capsLock" role="status">大写锁定已开启，请确认密码大小写。</p>
        <button type="button" class="auth-secondary" :aria-pressed="showPassword" @click="showPassword = !showPassword">{{ showPassword ? '隐藏密码' : '显示密码' }}</button>
      </fieldset>
      <button class="auth-submit" :disabled="busy">{{ busy ? '正在创建…' : '创建账号 →' }}</button>
      <p class="auth-note">注册后开通普通学生功能。院系和其他身份由管理员核实后设置；当前不要求填写手机号或邮箱。</p>
    </form>
  </AuthLayout>
</template>
