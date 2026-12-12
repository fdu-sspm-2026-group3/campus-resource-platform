import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { identitySession } from '@/shared/auth/session'
import { createNavigationGuard } from '@/shared/auth/policy'

/**
 * 路由表
 *
 * ★ 本文件属全组共同维护（docs/03 B-05），变更需三组中任意 2 人 approve。
 *
 * 学生端与管理端同属一个应用，按路径前缀分区（ADR-0006）：
 *   /student/*  owner 见下方注释
 *   /admin/*    owner 见下方注释
 */
const routes: RouteRecordRaw[] = [
  { path: '/', redirect: '/student/home' },
  { path: '/student/home', component: () => import('@/shared/workspace/Home.vue') },
  { path: '/student/account', component: () => import('@/shared/workspace/Account.vue') },
  { path: '/student/account/password', component: () => import('@/shared/account/PasswordForm.vue') },
  { path: '/login', component: () => import('@/shared/auth/Login.vue') },
  { path: '/register', component: () => import('@/shared/auth/Register.vue') },
  { path: '/forbidden', component: () => import('@/shared/auth/Forbidden.vue') },
  {
    path: '/device/checkin',
    name: 'device-checkin',
    component: () => import('@/device/CheckinScreen.vue'),
  },

  // ---- 学生端 /student/* -----------------------------------------------------
  {
    path: '/student/notifications',
    name: 'student-notifications',
    component: () => import('@/student/notifications/Index.vue'),
  },
  {
    path: '/student/violations',
    name: 'student-violations',
    component: () => import('@/student/violations/Index.vue'),
  },
  {
    path: '/student/seat',
    name: 'student-seat',
    component: () => import('@/student/seat/Index.vue'),          // owner: G1 (P1)
  },
  {
    path: '/student/booking',
    name: 'student-booking',
    component: () => import('@/student/booking/Index.vue'),       // owner: G1 (P1)
  },
  {
    path: '/student/checkin',
    name: 'student-checkin',
    component: () => import('@/student/checkin/Index.vue'),       // owner: G1 (P1)
  },
  {
    path: '/student/room-booking',
    name: 'student-room-booking',
    component: () => import('@/student/room-booking/Index.vue'),  // owner: G2 (P3)
  },
  {
    path: '/student/repair',
    name: 'student-repair',
    component: () => import('@/student/repair/Index.vue'),        // owner: G3 (P6)
  },

  // ---- 管理端 /admin/* -------------------------------------------------------
  {
    path: '/admin/operations/reservations',
    name: 'admin-operations-reservations',
    component: () => import('@/admin/operations/Reservations.vue'),
  },
  {
    path: '/admin/operations/statistics',
    name: 'admin-operations-statistics',
    component: () => import('@/admin/operations/Statistics.vue'),
  },
  {
    path: '/admin/operations/violations',
    name: 'admin-operations-violations',
    component: () => import('@/admin/operations/Violations.vue'),
  },
  {
    path: '/admin/operations/history',
    name: 'admin-operations-history',
    component: () => import('@/admin/operations/StateHistory.vue'),
  },
  {
    path: '/admin/seat',
    name: 'admin-seat',
    component: () => import('@/admin/seat/Index.vue'),            // owner: G1 (P2)
  },
  {
    path: '/admin/room',
    name: 'admin-room',
    component: () => import('@/admin/room/Index.vue'),            // owner: G2 (P3)
  },
  {
    path: '/admin/identity',
    name: 'admin-identity',
    component: () => import('@/admin/identity/Index.vue'),
    props: () => ({ profile: identitySession.profile.value }),        // owner: G2 (P4)
  },
  {
    path: '/admin/ticket',
    name: 'admin-ticket',
    component: () => import('@/admin/ticket/Index.vue'),          // owner: G3 (P5)
  },
  {
    path: '/admin/notify',
    name: 'admin-notify',
    component: () => import('@/admin/notify/Index.vue'),          // owner: G3 (P6)
  },

  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/shared/NotFound.vue'),
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

router.beforeEach(createNavigationGuard(() => identitySession.refresh(), () => identitySession.profile.value))

export default router
