import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { readFile } from 'node:fs/promises'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, App, session, policy, routerModule
const profile = permissions => ({ id: 2, username: 'fixture', displayName: '导航验收',
  departmentId: null, roles: ['SYSTEM_ADMIN'], permissions })
before(async () => {
  server = await createServer({ root: resolve('web'),
    server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  App = (await server.ssrLoadModule('/src/App.vue')).default
  routerModule = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  policy = await server.ssrLoadModule('/src/shared/auth/policy.ts')
})
afterEach(() => { session.profile.value = null })
after(async () => { await server?.close() })
async function render(path, permissions) {
  session.profile.value = profile(permissions)
  const router = routerModule.createRouter({ history: routerModule.createMemoryHistory(), routes: [
    { path: '/:pathMatch(.*)*', component: { render: () => null } },
  ] })
  await router.push(path); await router.isReady()
  return renderToString(createSSRApp(App).use(router))
}

test('req_m1_011_operations_routes_require_their_own_current_permissions', () => {
  const operations = [
    ['/admin/operations/statistics', 'STATISTICS_READ'],
    ['/admin/operations/violations', 'SEAT_VIOLATION_READ_ALL'],
    ['/admin/operations/history', 'SEAT_STATE_HISTORY_READ'],
    ['/admin/operations/reservations', 'STATISTICS_READ'],
  ]
  for (const [path, permission] of operations) {
    assert.equal(policy.mayVisit(profile([permission]), path), true, path)
    assert.equal(policy.mayVisit(profile(['SPACE_ADMIN']), path), false, path)
    assert.equal(policy.mayVisit(profile([]), path), false, path)
  }
})
test('req_m1_008_self_violation_page_requires_current_booking_permission', () => {
  assert.equal(policy.mayVisit(profile(['SEAT_BOOK']), '/student/violations'), true)
  assert.equal(policy.mayVisit(profile(['SEAT_VIOLATION_READ_ALL']), '/student/violations'), false)
})
test('req_d_002_shell_hides_unavailable_admin_entries_and_exposes_permitted_operations', async () => {
  const html = await render('/student/seat', ['SEAT_BOOK', 'STATISTICS_READ'])
  assert.ok(html.includes('href="/admin/operations/statistics"'))
  assert.ok(html.includes('href="/admin/operations/reservations"'))
  assert.ok(html.includes('href="/student/violations"'))
  assert.ok(!html.includes('href="/admin/identity"'))
  assert.ok(!html.includes('href="/admin/room"'))
  assert.ok(!html.includes('href="/admin/operations/violations"'))
  const denied = await render('/student/seat', ['SPACE_ADMIN'])
  assert.ok(!denied.includes('href="/admin/operations/reservations"'))
})
test('req_m1_005_device_shell_and_guard_do_not_refresh_or_display_user_identity', async () => {
  let loads = 0
  const guard = policy.createNavigationGuard(async () => { loads++; throw new Error('identity unavailable') })
  assert.equal(await guard({ path: '/device/checkin', fullPath: '/device/checkin' }), true)
  assert.equal(loads, 0)
  const html = await render('/device/checkin', ['IDENTITY_MANAGE'])
  assert.ok(!html.includes('导航验收'))
  assert.ok(!html.includes('href="/login"'))
  assert.ok(!html.includes('href="/admin/identity"'))
})
test('req_m1_013_operations_and_device_components_are_registered_in_the_application_router', async () => {
  const source = await readFile(resolve('web/src/router/index.ts'), 'utf8')
  for (const path of ['/admin/operations/statistics', '/admin/operations/violations',
    '/admin/operations/history', '/admin/operations/reservations', '/student/violations', '/device/checkin'])
    assert.ok(source.includes(`path: '${path}'`), path + ' lacks a route')
})
test('req_d_016_self_notifications_are_registered_and_visible_without_admin_permission', async () => {
  const source = await readFile(resolve('web/src/router/index.ts'), 'utf8')
  const html = await render('/student/seat', ['SEAT_BOOK'])
  assert.ok(source.includes("path: '/student/notifications'"))
  assert.ok(html.includes('href="/student/notifications"'))
  assert.ok(!html.includes('href="/admin/notify"'))
})
test('req_d_001_landing_and_student_navigation_follow_current_capabilities', () => {
  assert.equal(policy.safeNext(null, profile(['TICKET_READ', 'TICKET_REPAIR'])), '/student/home?view=repair')
  assert.equal(policy.safeNext(null, profile(['ROOM_BOOKING_APPROVE'])), '/student/home?view=approval')
  assert.equal(policy.safeNext(null, profile(['SPACE_ADMIN'])), '/student/home?view=management')
  assert.equal(policy.safeNext(null, profile(['SEAT_BOOK'])), '/student/home')
  assert.equal(policy.mayVisit(profile(['TICKET_REPAIR']), '/student/seat'), false)
  assert.equal(policy.mayVisit(profile(['SEAT_BOOK']), '/student/repair'), false)
  assert.equal(policy.safeNext('/admin/identity', profile(['SEAT_BOOK'])), '/student/home')
})
test('req_m1_013_repair_shell_exposes_workspace_and_no_student_label', async () => {
  const html = await render('/student/home?view=repair', ['TICKET_READ', 'TICKET_REPAIR'])
  assert.ok(html.includes('维修工作台'))
  assert.ok(html.includes('href="/student/home?view=repair"'))
  assert.ok(!html.includes('学生端'))
  assert.ok(!html.includes('href="/student/seat"'))
  assert.ok(html.includes('href="/student/account"'))
})
