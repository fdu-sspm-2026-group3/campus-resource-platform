import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, mount, nextTick, require } from '../../web/src/admin/operations/test-harness.mjs'
let server, session
const originalFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server.close()
  if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
  else delete globalThis.localStorage
})
test('req_d_013_notification_read_does_not_imply_business_done_and_empty_filter_has_action', async () => {
  session.profile.value = { id: 2, permissions: ['SEAT_BOOK'], roles: [] }
  globalThis.fetch = async path => String(path).includes('/channels') ? json([])
    : String(path).includes('/preferences') ? json({ channels: [] })
      : json({ items: [], total: 0, unreadCount: 0, page: 0, size: 20 })
  const Page = (await server.ssrLoadModule('/src/student/notifications/Index.vue')).default
  const view = mount(Page, resolve('web/src/student/notifications/Index.vue'))
  try {
    await new Promise(resolve => setTimeout(resolve, 10)); await nextTick()
    assert.ok(view.text().includes('已读不代表审批、签到或维修已完成'))
    const checkbox = view.all('input').find(n => n.props.type === 'checkbox')
    checkbox.props['onUpdate:modelValue'](true)
    await checkbox.props.onChange(); await nextTick()
    assert.ok(view.text().includes('没有未读通知'))
    assert.ok(view.all('button').some(n => n.text.includes('查看全部通知')))
  } finally { view.app.unmount() }
})
test('req_m1_013_returning_to_booking_history_restores_only_current_actor_page', async () => {
  const { rememberList, restoreList } = await server.ssrLoadModule('/src/shared/navigation/list-state.ts')
  session.profile.value = { id: 2 }
  rememberList('booking', { page: 3, filter: '', scroll: 240 })
  assert.equal(restoreList('booking').page, 3)
  session.profile.value = { id: 99 }
  assert.equal(restoreList('booking'), null)
})
test('req_m2_003_deadline_shows_absolute_time_and_remaining_time', async () => {
  const { deadlineLabel } = await server.ssrLoadModule('/src/shared/workspace/deadline.ts')
  const now = Date.parse('2026-11-29T01:00:00Z')
  assert.match(deadlineLabel('2026-11-29T01:04:00Z', now), /剩余4分钟/)
  assert.match(deadlineLabel('2026-11-29T00:59:00Z', now), /已到截止时间/)
  assert.match(deadlineLabel('invalid', now), /以详情为准/)
})
