<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { identitySession } from '@/shared/auth/session'
import { authGeneration } from '@/shared/auth/token'
import { mayVisit, workspaces } from '@/shared/auth/policy'
import AppIcon from '@/shared/components/AppIcon.vue'
import { useUnreadNotifications } from '@/shared/notifications/unread'
import '@/shared/styles/shell.css'
import { ownProfileCache } from '@/shared/account/profile'
import { loadOwnPreferences } from '@/shared/account/preferences'
const route = useRoute(), router = useRouter()
const profile = identitySession.profile
watch(() => profile.value?.id, value => { if (value) void loadOwnPreferences() }, { immediate: true })
const unread = useUnreadNotifications()
const { count: unreadCount, unavailable: unreadUnavailable } = unread
let unreadTimer: ReturnType<typeof setInterval>
watch(() => route.fullPath, () => { if (!isDevice.value && !isAuth.value) void unread.refresh() })
onMounted(() => { if (!isDevice.value && !isAuth.value) void unread.refresh()
  unreadTimer = setInterval(() => { if (!isDevice.value && !isAuth.value && document.visibilityState === 'visible') void unread.refresh() }, 60000) })
onBeforeUnmount(() => { clearInterval(unreadTimer); unread.dispose() })
const mobileOpen = ref(false)
const isDevice = computed(() => route.path.startsWith('/device/'))
const isAuth = computed(() => ['/login', '/register'].includes(route.path))
const isAdmin = computed(() => route.path.startsWith('/admin'))
const views = computed(() => profile.value ? workspaces(profile.value) : [])
const workspace = computed(() => views.value.find(v => v.key === route.query.view)
  ?? (isAdmin.value ? views.value.find(v => v.key === 'management') ?? views.value.find(v => v.key === 'approval') : views.value[0]))
const destinations = [
  { path: '/student/home', label: '工作台', icon: 'grid', description: '查看你的下一项任务，安排校园日常。' },
  { path: '/student/account', label: '个人中心', icon: 'user', description: '维护个人资料、账号安全与使用偏好。' },
  { path: '/student/seat', label: '座位预约', icon: 'grid', description: '给专注留一个好位置，按时段找到适合你的自习座位。' },
  { path: '/student/booking', label: '我的预约', icon: 'calendar', description: '查看预约安排、历史记录，管理下一次自习。' },
  { path: '/student/room-booking', label: '教室申请', icon: 'room', description: '从活动到小组讨论，为你的计划申请一间教室。' },
  { path: '/student/repair', label: '报修与工单', icon: 'tool', description: '记录校园设施问题，跟进维修与验收进度。' },
  { path: '/student/violations', label: '我的违约', icon: 'shield', description: '查看预约违约记录，共同维护校园资源秩序。' },
  { path: '/student/notifications', label: '我的通知', icon: 'bell', description: '预约提醒、审批结果和工单进度，一处查看。' },
  { path: '/admin/seat', label: '空间管理', icon: 'room', description: '维护教室、座位与开放时间，让每一处空间有效运转。' },
  { path: '/admin/room', label: '教室审批', icon: 'calendar', description: '处理教室申请，管理审批规则与待同步事项。' },
  { path: '/admin/ticket', label: '工单管理', icon: 'tool', description: '协调维修人员，跟进校园设施维护进度。' },
  { path: '/admin/operations/statistics', label: '运营统计', icon: 'chart', description: '了解空间使用与周转情况，为资源安排提供依据。' },
  { path: '/admin/operations/reservations', label: '预约日程', icon: 'calendar', description: '按资源与时段查看预约安排。' },
  { path: '/admin/operations/violations', label: '违约管理', icon: 'shield', description: '查看违约记录与预约限制情况。' },
  { path: '/admin/operations/history', label: '状态追溯', icon: 'history', description: '追溯资源状态变化与对应来源。' },
  { path: '/admin/notify', label: '通知管理', icon: 'bell', description: '维护通知模板，查看发送记录与渠道状态。' },
  { path: '/admin/identity', label: '身份与权限', icon: 'user', description: '维护校园用户、院系、角色与系统配置。' },
]
const navigation = computed(() => profile.value
  ? destinations.filter(item => mayVisit(profile.value!, item.path))
  : destinations.filter(item => item.path === '/student/seat'))
const studentLinks = computed(() => navigation.value.filter(item => item.path.startsWith('/student/')))
const adminLinks = computed(() => navigation.value.filter(item => item.path.startsWith('/admin/')))
const current = computed(() => route.path === '/student/account/password'
  ? { label: '修改密码', description: '修改后请使用新密码重新登录。' }
  : destinations.find(item => item.path === route.path)
  ?? { label: route.path === '/student/checkin' ? '预约签到' : '校园资源', description: '安排你的校园日常。' })
const viewKey = computed(() => isAuth.value ? route.path : route.path + ':' + authGeneration.value)
watch(() => route.fullPath, () => { mobileOpen.value = false })
function logout() { identitySession.clear(); void router.push('/login') }
</script>
<template>
  <div v-if="isAuth || isDevice" :class="isAuth ? 'auth-root' : 'device-root'"><RouterView :key="viewKey" /></div>
  <div v-else class="app-shell" :class="{ 'app-shell--admin': isAdmin, 'mobile-nav-open': mobileOpen }">
    <button v-if="mobileOpen" class="shell-scrim" aria-label="关闭导航" @click="mobileOpen = false"></button>
    <aside class="shell-sidebar">
      <RouterLink to="/" class="shell-brand"><span class="shell-brand-mark">C</span><span>校园资源<span class="shell-brand-sub">CAMPUS SPACE</span></span></RouterLink>
      <nav class="shell-navigation" aria-label="主导航">
        <template v-for="group in [{ label: '校园生活', links: studentLinks }, { label: '管理工作台', links: adminLinks }]" :key="group.label">
          <p v-if="group.links.length" class="shell-nav-label">{{ group.label }}</p>
          <RouterLink v-for="item in group.links" :key="item.path" :to="item.path"><AppIcon :name="item.icon" /><span>{{ item.label }}</span><span class="shell-nav-dot"></span></RouterLink>
        </template>
      </nav>
      <div class="shell-sidebar-note"><span class="shell-note-mark">✦</span><strong>每一处空间，都有可能</strong><p>学习、协作、校园日常。</p></div>
    </aside>
    <div class="shell-content">
      <header class="shell-topbar">
        <button class="shell-menu" aria-label="打开导航" :aria-expanded="mobileOpen" @click="mobileOpen = !mobileOpen"><AppIcon name="menu" /></button>
        <span class="shell-breadcrumb">{{ workspace?.label ?? '校园资源' }} <span>/</span> {{ current.label }}</span>
        <nav class="shell-workspaces" aria-label="切换工作台">
          <RouterLink v-for="view in views" :key="view.key" :to="view.path">{{ view.label }}</RouterLink>
        </nav>
        <RouterLink v-if="profile" to="/student/notifications" class="shell-notifications" :title="unreadUnavailable ? '通知暂不可读，显示最近结果' : '查看我的通知'">
          <AppIcon name="bell" /><span>{{ unreadCount === null ? '通知' : `通知 ${unreadCount}` }}</span></RouterLink>
        <div class="shell-account" v-if="profile"><RouterLink to="/student/account" aria-label="打开个人中心" class="shell-profile-link"><img v-if="ownProfileCache?.id === profile.id && ownProfileCache.avatar" :src="ownProfileCache.avatar" class="shell-avatar" alt="" /><span v-else class="shell-avatar">{{ profile.displayName.slice(0, 1) }}</span><span>{{ profile.displayName }}</span></RouterLink><button @click="logout">退出</button></div>
        <RouterLink v-else to="/login" class="shell-login">登录 / 注册</RouterLink>
      </header>
      <main class="app-main">
        <div class="shell-page-heading"><div><span class="shell-eyebrow">CAMPUS WORKSPACE</span><h1>{{ current.label }}</h1><p>{{ current.description }}</p></div><span class="shell-page-badge">{{ workspace?.label ?? '校园资源' }}</span></div>
        <RouterView :key="viewKey" />
      </main>
      <footer class="app-footer">校园资源服务平台<span>复旦大学 · 课程实践项目</span></footer>
    </div>
  </div>
</template>
