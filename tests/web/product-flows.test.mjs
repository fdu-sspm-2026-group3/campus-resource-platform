import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server
const originalFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const json = body => new Response(JSON.stringify(body), { status: 200 })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
})
afterEach(() => { globalThis.fetch = originalFetch })
after(async () => {
  await server?.close()
  if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
  else delete globalThis.localStorage
})
test('req_d_002_seat_frame_has_one_global_session_without_duplicate_navigation', async () => {
  const Page = (await server.ssrLoadModule('/src/student/seat/StudentFrame.vue')).default
  const html = await renderToString(createSSRApp(Page))
  assert.ok(!html.includes('退出登录'))
  assert.ok(!html.includes('学生登录'))
  assert.ok(!html.includes('座位预约功能'))
})
test('req_m1_006_checkin_uses_original_deadline_and_half_open_window', async () => {
  const { checkinState } = await server.ssrLoadModule('/src/student/seat/seatApi.ts')
  const booking = { status: 'RESERVED', timeFrom: '2026-11-27T01:00:00Z', checkinDeadline: '2026-11-27T01:20:00Z' }
  assert.equal(checkinState(booking, Date.parse('2026-11-27T00:59:59Z')), 'before')
  assert.equal(checkinState(booking, Date.parse(booking.timeFrom)), 'open')
  assert.equal(checkinState(booking, Date.parse(booking.checkinDeadline)), 'expired')
  assert.equal(checkinState({ ...booking, status: 'CHECKED_IN' }, Date.parse(booking.timeFrom)), 'done')
})
test('req_m1_002_search_loads_config_and_seats_without_second_query_and_keeps_filters', async () => {
  const { useSeatSearch } = await server.ssrLoadModule('/src/student/seat/search-model.ts')
  const model = useSeatSearch()
  const calls = []
  globalThis.fetch = async path => {
    calls.push(String(path))
    if (String(path).includes('/configs/')) return json({ key: ['m1', 'booking', 'max-hours'].join('.'), value: 3, version: 1 })
    if (String(path).includes('/available-seats')) return json([{ seatId: 10, seatNo: 'A01', powerSocketType: 'FIXED' }])
    return json([{ roomId: 7, name: '阅览室', location: '一楼', availableSeatCount: 1, openWindows: [] }])
  }
  model.socket.value = 'FIXED'
  await model.initialize()
  assert.equal(model.maxHours.value, 3)
  assert.ok(Date.parse(model.range.value.from) > Date.now())
  assert.equal(model.seats.value[0].seatId, 10)
  assert.ok(calls.some(path => path.includes('powerSocketType=FIXED')))
  await model.findRooms()
  assert.equal(model.socket.value, 'FIXED')
  model.dispose()
})
test('req_m1_003_search_rejects_configured_duration_before_business_read', async () => {
  const { useSeatSearch } = await server.ssrLoadModule('/src/student/seat/search-model.ts')
  const model = useSeatSearch()
  let requests = 0
  globalThis.fetch = async () => { requests++; return json([]) }
  model.maxHours.value = 3; model.duration.value = 4
  await model.findRooms()
  assert.equal(requests, 0)
  assert.match(model.error.value, /3/)
  model.dispose()
})
test('req_m1_013_repair_uses_one_session_and_accessible_detail_dialog', async () => {
  const session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  session.profile.value = { id: 3, displayName: '测试', roles: [], permissions: ['TICKET_READ','TICKET_REPAIR'] }
  const Page = (await server.ssrLoadModule('/src/student/repair/Index.vue')).default
  const html = await renderToString(createSSRApp(Page))
  assert.ok(!html.includes('退出登录'))
  assert.ok(!html.includes('学生登录'))
  const Dialog = (await server.ssrLoadModule('/src/shared/components/DetailDialog.vue')).default
  const rendered = await renderToString(createSSRApp(Dialog, { title: '申请详情' }))
  assert.match(rendered, /<dialog/)
  assert.match(rendered, /aria-label="申请详情"/)
  assert.match(rendered, /关闭详情/)
})
test('req_d_013_global_unread_ignores_old_actor_and_preserves_unknown_failure', async () => {
  const session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  session.profile.value = { id: 3, permissions: [] }
  const { useUnreadNotifications } = await server.ssrLoadModule('/src/shared/notifications/unread.ts')
  const model = useUnreadNotifications()
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const pending = model.refresh()
  session.profile.value = { id: 4, permissions: [] }
  release(json({ unreadCount: 9 }))
  await pending
  assert.equal(model.count.value, null)
  globalThis.fetch = async () => json({ unreadCount: 2 })
  await model.refresh()
  assert.equal(model.count.value, 2)
  globalThis.fetch = async () => { throw new Error('offline') }
  await model.refresh()
  assert.equal(model.count.value, 2)
  assert.equal(model.unavailable.value, true)
  model.dispose()
})
test('req_m1_002_saved_search_restores_all_filters_and_rejects_wrong_config_key', async () => {
  const saved = globalThis.localStorage
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: () => JSON.stringify({ socket: 'RAIL', floor: 3, capacity: 20 }), setItem() {},
  } })
  const { useSeatSearch } = await server.ssrLoadModule('/src/student/seat/search-model.ts')
  const model = useSeatSearch()
  globalThis.fetch = async () => json({ key: 'wrong', value: 3, version: 1 })
  try {
    await model.initialize()
    assert.equal(model.floor.value, 3)
    assert.equal(model.capacity.value, 20)
    assert.equal(model.maxHours.value, null)
    assert.ok(model.error.value)
  } finally { model.dispose(); Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: saved }) }
})
test('req_m1_002_search_discards_rooms_returned_after_actor_change', { timeout: 3000 }, async () => {
  const session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  session.profile.value = { id: 3, permissions: ['SEAT_BOOK'] }
  const { useSeatSearch } = await server.ssrLoadModule('/src/student/seat/search-model.ts')
  const model = useSeatSearch()
  model.maxHours.value = 3
  let release
  let requests = 0
  globalThis.fetch = async () => ++requests === 1
    ? new Promise(resolve => { release = resolve }) : json([])
  const pending = model.findRooms()
  session.profile.value = { id: 4, permissions: ['SEAT_BOOK'] }
  release(json([{ roomId: 7, name: '旧账号查询', availableSeatCount: 1 }]))
  await pending
  assert.equal(model.rooms.value, null)
  assert.equal(model.loading.value, false)
  model.dispose()
})
test('req_m1_006_write_discards_old_session_result_and_preserves_new_attempt', { timeout: 3000 }, async () => {
  const { useSeatWrite, setStudentToken } = await server.ssrLoadModule('/src/student/seat/seatApi.ts')
  setStudentToken('first-synthetic-token')
  const model = useSeatWrite()
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const pending = model.run('/checkins', { reservationId: 7, code: 'abcdef123456' })
  setStudentToken('second-synthetic-token')
  release(json({ checkedInAt: '2026-11-27T01:00:00Z' }))
  assert.equal(await pending, undefined)
  assert.equal(model.pending.value, false)
  assert.equal(model.error.value, '')
  model.dispose()
})
test('req_d_017_notification_targets_follow_current_work_capabilities', async () => {
  const { notificationPath } = await server.ssrLoadModule('/src/shared/api/notifications.ts')
  assert.equal(notificationPath({ kind: 'room-booking', id: 7 }, ['ROOM_BOOKING_APPROVE']), '/admin/room?bookingId=7')
  assert.equal(notificationPath({ kind: 'room-booking', id: 7 }, ['ROOM_BOOKING_SUBMIT']), '/student/room-booking?bookingId=7')
  assert.equal(notificationPath({ kind: 'ticket', id: 8 }, ['TICKET_MANAGE']), '/admin/ticket?ticketId=8')
  assert.equal(notificationPath({ kind: 'ticket', id: 8 }, ['TICKET_REPAIR']), '/student/repair?ticketId=8')
})
