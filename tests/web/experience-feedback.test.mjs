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
test('req_d_013_approval_inbox_distinguishes_node_pass_sync_and_confirmed_resource', async () => {
  session.profile.value = { id: 2, permissions: ['ROOM_BOOKING_SUBMIT'], roles: [] }
  const make = (id, action, status, level) => ({
    messageId: `ntf_${id}`, subject: '【教室预约】申请 19 状态更新',
    body: `申请 19，教室 7。事件：${action}，状态：${status}，当前级别：${level}。预约时间：2026-12-12T01:00:00Z 至 2026-12-12T02:00:00Z。请在教室预约页面查看详情。`,
    channel: 'LOG', status: 'SENT', createdAt: '2026-12-11T01:00:00Z',
    businessTarget: { kind: 'room-booking', id: 19 },
  })
  globalThis.fetch = async path => String(path).endsWith('/consumer/rooms/7')
    ? json({ roomId: 7, name: '图书馆讨论室', location: '三楼' })
    : String(path).includes('/channels') ? json([])
      : String(path).includes('/preferences') ? json({ channels: [] })
        : String(path).includes('/delivery-address') ? json({ email: null })
          : json({ items: [make(1, 'APPROVED', 'PENDING_L2', 2), make(2, 'APPROVED', 'APPROVAL_PENDING_SYNC', 0),
            make(3, 'SYNC_CONFIRMED', 'APPROVED', 0)], total: 3, unreadCount: 3 })
  const Page = (await server.ssrLoadModule('/src/student/notifications/Index.vue')).default
  const view = mount(Page, resolve('web/src/student/notifications/Index.vue'))
  try {
    await new Promise(resolve => setTimeout(resolve, 10)); await nextTick()
    assert.match(view.text(), /第 1 级已通过，等待第 2 级审批/)
    assert.match(view.text(), /终审通过，正在确认教室/)
    assert.equal(view.all('h2').filter(node => node.text.includes('教室已为你预留')).length, 1)
    assert.match(view.text(), /图书馆讨论室/)
    assert.ok(view.text().includes('09:00') && view.text().includes('10:00'))
    assert.doesNotMatch(view.text(), /PENDING_L2|2026-12-12T01:00:00Z/)
  } finally { view.app.unmount() }
})
test('req_d_013_ticket_inbox_separates_acceptance_result_from_rating_receipt', async () => {
  session.profile.value = { id: 2, permissions: ['TICKET_READ'], roles: [] }
  const ticket = 'T20261211001'
  const outcome = { messageId: 'ntf_1', subject: `【报修】工单 ${ticket} 验收结果`,
    body: `您上报的工单 ${ticket} 验收结果：验收通过。说明：无。`,
    channel: 'LOG', status: 'SENT', createdAt: '2026-12-11T01:00:00Z',
    businessTarget: { kind: 'ticket', id: 19 } }
  const receipt = { ...outcome, messageId: 'ntf_2', subject: `【报修】工单 ${ticket} 已验收`,
    body: `工单 ${ticket} 已验收通过，感谢您的评价（5 星）。` }
  const custom = { ...receipt, messageId: 'ntf_3', body: '管理员设置的通知正文' }
  globalThis.fetch = async path => path.includes('/inbox') ? json({ items: [outcome, receipt, custom], total: 3, unreadCount: 3 })
    : path.includes('/channels') ? json([]) : json({ channels: [], email: null })
  const Page = (await server.ssrLoadModule('/src/student/notifications/Index.vue')).default
  const v = mount(Page, resolve('web/src/student/notifications/Index.vue'))
  try {
    await new Promise(resolve => setImmediate(resolve)); await nextTick()
    const titles = v.all('h2').map(node => node.text)
    assert.ok(titles.includes('报修验收通过'))
    assert.ok(titles.includes('维修评价已记录（5 星）'))
    assert.ok(titles.includes(custom.subject))
    assert.ok(v.text().includes(custom.body))
  } finally { v.app.unmount() }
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
