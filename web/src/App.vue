<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { mayVisit } from '@/shared/auth/policy'

const route = useRoute()
const router = useRouter()
const profile = identitySession.profile
const isDevice = computed(() => route.path.startsWith('/device/'))
const destinations = [
  { path: '/student/seat', label: '座位预约' },
  { path: '/student/booking', label: '我的预约' },
  { path: '/student/room-booking', label: '教室申请' },
  { path: '/student/repair', label: '报修与工单' },
  { path: '/student/violations', label: '我的违约' },
  { path: '/student/notifications', label: '我的通知' },
  { path: '/admin/seat', label: '空间管理' },
  { path: '/admin/room', label: '教室审批' },
  { path: '/admin/ticket', label: '工单管理' },
  { path: '/admin/operations/statistics', label: '运营统计' },
  { path: '/admin/operations/reservations', label: '预约日程' },
  { path: '/admin/operations/violations', label: '违约管理' },
  { path: '/admin/operations/history', label: '状态追溯' },
  { path: '/admin/notify', label: '通知管理' },
  { path: '/admin/identity', label: '身份与权限' },
]
const navigation = computed(() => profile.value
  ? destinations.filter(item => mayVisit(profile.value!, item.path))
  : destinations.filter(item => item.path === '/student/seat'))
const viewKey = computed(() => route.path === '/login' ? route.path : route.path + ':' + authGeneration.value)
function logout() { identitySession.clear(); void router.push('/login') }

// 按路由前缀判断当前是学生端还是管理端，用于切换外层布局
const isAdmin = computed(() => route.path.startsWith('/admin'))
</script>

<template>
  <div class="app-shell" :class="isAdmin ? 'app-shell--admin' : 'app-shell--student'">
    <header v-if="!isDevice" class="app-header">
      <router-link to="/" class="app-header__brand">校园资源服务平台</router-link>
      <nav class="app-header__nav">
        <router-link v-for="item in navigation" :key="item.path" :to="item.path">{{ item.label }}</router-link>
      </nav>
      <span v-if="profile" class="app-header__account">{{ profile.displayName }} <button @click="logout">退出</button></span>
      <router-link v-else to="/login">登录</router-link>
      <span class="app-header__badge">{{ isAdmin ? '管理端' : '学生端' }}</span>
    </header>

    <main class="app-main">
      <router-view :key="viewKey" />
    </main>

    <footer class="app-footer">
      <span>复旦大学《软件过程管理与工程伦理》课程实践项目</span>
    </footer>
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
}

.app-header {
  display: flex;
  align-items: center;
  gap: 1.5rem;
  padding: 0 1.25rem;
  min-height: 56px;
  flex-wrap: wrap;
  padding-top: .5rem;
  padding-bottom: .5rem;
  border-bottom: 1px solid var(--csp-border);
  background: var(--csp-surface);
}

.app-header__brand {
  font-weight: 500;
  color: var(--csp-text);
  text-decoration: none;
}

.app-header__nav {
  display: flex;
  flex: 1 1 100%;
  flex-wrap: wrap;
  min-width: 0;
  gap: 1rem;
  font-size: 14px;
}

.app-header__nav a {
  color: var(--csp-text-muted);
  text-decoration: none;
}

.app-header__nav a.router-link-active {
  color: var(--csp-accent);
}

.app-header__badge {
  margin-left: auto;
  padding: 2px 8px;
  border-radius: 10px;
  font-size: 12px;
  background: var(--csp-accent-weak);
  color: var(--csp-accent);
}

.app-main {
  flex: 1;
  padding: 1.25rem;
}

.app-footer {
  padding: 0.75rem 1.25rem;
  font-size: 12px;
  color: var(--csp-text-muted);
  border-top: 1px solid var(--csp-border);
}
</style>


<style scoped>
.app-header__account { margin-left: auto; font-size: .85rem; }
.app-header__account button { margin-left: .5rem; border: 0; background: transparent; color: var(--csp-accent); cursor: pointer; }
@media (max-width: 640px) { .app-header { gap: .6rem; } .app-header__brand { flex-basis: 100%; } .app-header__badge { display: none; } .app-main { padding: .7rem; } }
</style>
