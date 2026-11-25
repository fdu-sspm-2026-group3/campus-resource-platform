<script setup lang="ts">
import { onMounted, onBeforeUnmount } from 'vue'
import { useCheckinScreen } from './model'
const model = useCheckinScreen()
const { room, bearerInput, code, loading, error, active } = model
function visible() { if (document.visibilityState === 'visible') model.wake() }
onMounted(() => {
  document.addEventListener('visibilitychange', visible)
  window.addEventListener('pageshow', model.wake)
  window.addEventListener('pagehide', model.disconnect)
})
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', visible)
  window.removeEventListener('pageshow', model.wake)
  window.removeEventListener('pagehide', model.disconnect)
  model.dispose()
})
</script>
<template>
  <main class="checkin-screen">
    <h1>签到日码屏幕</h1>
    <p>由管理员在受控设备手动输入一次凭证；页面刷新后需重新输入。</p>
    <form autocomplete="off" @submit.prevent="model.connect">
      <label>教室编号<input v-model="room" inputmode="numeric" required /></label>
      <label>设备凭证<input v-model="bearerInput" type="password" autocomplete="off" :disabled="active"
        spellcheck="false" autocapitalize="off" :required="!active" /></label>
      <button v-if="!active" class="csp-btn" :disabled="loading">启用屏幕</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p><p v-if="loading" role="status">正在获取当前日码…</p>
    <section v-if="code" aria-live="polite" class="daily-code">
      <h2>教室 #{{ code.roomId }}</h2>
      <p>{{ code.date }}（上海日期）</p>
      <strong>{{ code.code }}</strong>
      <p>次日上海时间 00:00 过期并轮换</p>
    </section>
    <p v-else-if="active">当前没有可显示的有效日码。</p>
    <div v-if="active" class="screen-actions">
      <button class="csp-btn" :disabled="loading" @click="model.refresh">刷新日码</button>
      <button class="csp-btn" @click="model.disconnect">关闭并清除凭证</button>
    </div>
  </main>
</template>
<style scoped>
.checkin-screen { max-width: 800px; margin: auto; padding: 1rem; text-align: center; overflow-wrap: anywhere; }
form { display: grid; gap: 1rem; text-align: left; }
label { display: grid; gap: .4rem; }
input { width: 100%; min-width: 0; padding: .6rem; }
.daily-code { padding: 2rem 0; }
.daily-code strong { font: bold clamp(1.7rem, 6vw, 3.6rem) monospace; letter-spacing: .08em; }
.screen-actions { display: flex; flex-wrap: wrap; justify-content: center; gap: 1rem; }
[role="alert"] { color: var(--csp-danger); }
</style>
