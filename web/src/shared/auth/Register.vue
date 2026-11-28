<script setup lang="ts">
import { ref } from 'vue'
import AuthLayout from './AuthLayout.vue'
import { useRegistration, type RegistrationResult } from './registration'
import './auth.css'
const state = useRegistration()
const { form, busy, error } = state
const registered = ref<RegistrationResult | null>(null)
const showPassword = ref(false)
async function submit() { registered.value = await state.submit() }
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
    <form v-else class="auth-form" @submit.prevent="submit">
      <p v-if="error" class="auth-error" role="alert">{{ error }}</p>
      <fieldset :disabled="busy">
        <label>显示名称<input v-model="form.displayName" autocomplete="nickname" required maxlength="128" placeholder="希望我们怎么称呼你" /></label>
        <label>账号<input v-model="form.username" autocomplete="username" required minlength="3" maxlength="64" pattern="[A-Za-z0-9][A-Za-z0-9_-]{2,63}" placeholder="设置一个容易记住的账号" /><small>3–64位字母、数字、下划线或连字符</small></label>
        <label>密码<input v-model="form.password" :type="showPassword ? 'text' : 'password'" autocomplete="new-password" required minlength="12" maxlength="72" placeholder="至少12个字符" /><small>至少12个字符，UTF-8长度不超过72字节；中文等字符可能占多个字节。</small></label>
        <label>确认密码<input v-model="form.confirmPassword" :type="showPassword ? 'text' : 'password'" autocomplete="new-password" required minlength="12" maxlength="72" placeholder="再次输入密码" /></label>
        <button type="button" class="auth-secondary" :aria-pressed="showPassword" @click="showPassword = !showPassword">{{ showPassword ? '隐藏密码' : '显示密码' }}</button>
      </fieldset>
      <button class="auth-submit" :disabled="busy">{{ busy ? '正在创建…' : '创建账号 →' }}</button>
      <p class="auth-note">注册后开通普通学生功能。院系和其他身份由管理员核实后设置；当前不要求填写手机号或邮箱。</p>
    </form>
  </AuthLayout>
</template>
