<script setup lang="ts">
import { ref, watch } from 'vue'
import { http } from '@/shared/api/http'
import { errorMessage, requestKey, sessionGeneration, setStudentToken, signedIn } from './seatApi'
import './student-seat.css'

const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')
let key = ''
watch([username, password], () => { key = '' })

async function login() {
  if (busy.value) return
  key ||= requestKey()
  busy.value = true
  error.value = ''
  try {
    const result = await http.post<{ accessToken: string; user: { permissions: string[] } }>(
      '/api/d/identity/v1/auth/login',
      { username: username.value.trim(), password: password.value, channel: 'WEB' },
      { idempotencyKey: key },
    )
    if (!result.accessToken || !result.user.permissions.includes('SEAT_BOOK')) {
      error.value = '该账号没有座位预约权限。'
      return
    }
    password.value = ''
    setStudentToken(result.accessToken)
  } catch (failure) {
    error.value = errorMessage(failure)
  } finally {
    busy.value = false
  }
}

function logout() {
  setStudentToken(null)
  error.value = ''
  password.value = ''
  username.value = ''
  key = ''
}
</script>

<template>
  <section class="m1-student">
    <header class="m1-heading">
      <div>
        <p class="m1-kicker">FOCUS · LEARN · GROW</p>
        <h2>把下一段时间，留给专注</h2>
        <p class="m1-heading-note">选择你的自习时段，找到一处安静的好位置。</p>
      </div>
      <div class="m1-heading-end"><span class="m1-heading-decoration" aria-hidden="true">✦</span><button v-if="signedIn" class="m1-button m1-secondary" @click="logout">退出登录</button></div>
    </header>
    <nav class="m1-tabs" aria-label="座位预约功能">
      <RouterLink to="/student/seat">搜索与预约</RouterLink>
      <RouterLink to="/student/booking">预约历史</RouterLink>
      <RouterLink to="/student/checkin">签到</RouterLink>
    </nav>
    <div v-if="signedIn" :key="sessionGeneration">
      <slot />
    </div>
    <section v-else class="m1-panel m1-login">
      <h2>学生登录</h2>
      <p class="m1-muted">登录后查询教室、预约座位和签到。</p>
      <form class="m1-form" @submit.prevent="login">
        <fieldset :disabled="busy">
          <label>账号<input v-model="username" name="username" autocomplete="username" required /></label>
          <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required /></label>
          <button class="m1-button" type="submit">{{ busy ? '登录中…' : '登录' }}</button>
        </fieldset>
        <p v-if="error" class="m1-error" role="alert">{{ error }}</p>
      </form>
      <RouterLink to="/register" class="m1-muted">没有账号？创建校园账号 →</RouterLink>
    </section>
  </section>
</template>
