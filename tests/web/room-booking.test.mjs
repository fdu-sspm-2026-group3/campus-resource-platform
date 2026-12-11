import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, Page, session
const originalFetch = globalThis.fetch
const storageDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const booking = { bookingId: 19, roomId: 7, applicantId: 2, date: '2026-11-26',
  timeFrom: '2026-11-26T01:00:00Z', timeTo: '2026-11-26T02:00:00Z',
  purpose: '课程小组讨论', expectedAttendees: 8, status: 'PENDING_L1', currentLevel: 1,
  approvalChain: [{ level: 1, approverId: 3, status: 'PENDING' }], syncStatus: 'NOT_REQUIRED' }
const json = (body, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { 'Content-Type': 'application/json' },
})
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: () => null, setItem() {}, removeItem() {},
  } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  Page = (await server.ssrLoadModule('/src/student/room-booking/Index.vue')).default
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (storageDescriptor) Object.defineProperty(globalThis, 'localStorage', storageDescriptor)
  else delete globalThis.localStorage
})
const profile = permissions => ({ id: 2, username: 'test.student', displayName: '学生',
  departmentId: null, roles: [], permissions })
const state = async () => {
  session.profile.value = profile(['ROOM_BOOKING_SUBMIT'])
  const { useRoomBooking } = await server.ssrLoadModule('/src/student/room-booking/model.ts')
  return useRoomBooking()
}
const fill = model => Object.assign(model.form, {
  roomId: 7, date: '2026-11-26', fromHour: '09', toHour: '10',
  purpose: '课程小组讨论', expectedAttendees: 8, contactPhone: '00000000000',
})
test('req_m2_002_application_room_choices_include_campus_consumer_resources', async () => {
  const model = await state(), paths = []
  globalThis.fetch = async path => {
    paths.push(String(path))
    return String(path).includes('/v2/consumer/rooms')
      ? json([{ roomId: 7, name: '全校活动室', location: '公共楼', capacity: 40, active: true, departmentId: null, type: 'GENERAL' }])
      : json([])
  }
  try {
    await model.loadRooms()
    assert.equal(model.rooms.value[0]?.name, '全校活动室')
    assert.equal(paths[0], '/api/d/space/v2/consumer/rooms?active=true')
  } finally { model.dispose() }
})
test('req_m2_006_open_window_read_discards_old_room_and_date_response', async () => {
  const model = await state()
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  model.form.roomId = 7
  const pending = model.loadWindows()
  model.form.roomId = 8
  release(json({ roomId: 7, date: model.form.date, available: true, windows: [{ from: '08:00', to: '22:00' }] }))
  await pending
  assert.equal(model.opening.value, null)
  model.dispose()
})

test('req_m2_002_real_vue_exposes_application_form_and_history', async () => {
  session.profile.value = profile(['ROOM_BOOKING_SUBMIT'])
  const html = await renderToString(createSSRApp(Page))
  for (const label of ['教室', '日期', '开始时间', '结束时间', '用途', '预计人数', '联系电话', '我的申请'])
    assert.ok(html.includes(label), '缺少申请功能：' + label)
  assert.ok(!html.includes('此页面尚未实现'))
})
test('req_m2_001_permissionless_student_can_read_history_without_submission', async () => {
  session.profile.value = profile([])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('我的申请'))
  assert.ok(html.includes('没有整教室申请权限'))
  assert.ok(!html.includes('<form'))
})
test('req_m2_002_double_submit_and_network_retry_share_intent_then_edit_changes_key', async () => {
  const model = await state(); fill(model)
  const writes = []
  let release
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes.push({ path, body: JSON.parse(options.body), key: options.headers['Idempotency-Key'] })
      if (writes.length === 1) return new Promise(resolve => { release = resolve })
      return json(booking, 201)
    }
    return json({ items: [booking], total: 1, page: 1, pageSize: 20 })
  }
  const first = model.submit(), duplicate = model.submit()
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(writes.length, 1)
  release(Promise.reject(new Error('response lost')))
  await Promise.all([first, duplicate])
  assert.ok(model.error.value.includes('网络'))
  assert.equal(model.form.contactPhone, '00000000000')
  await model.submit()
  assert.equal(writes[1].key, writes[0].key)
  assert.equal(writes[1].body.timeFrom, '2026-11-26T09:00:00+08:00')
  assert.equal(model.form.contactPhone, '')
  fill(model); model.form.purpose = '修改后的用途'
  await model.submit()
  assert.notEqual(writes[2].key, writes[1].key)
})
test('req_m2_007_student_history_is_scoped_and_finalized_cancellation_never_sent', async () => {
  const model = await state()
  const requests = []
  globalThis.fetch = async (path, options = {}) => {
    requests.push({ path, method: options.method })
    return json({ items: [booking], total: 1, page: 1, pageSize: 20 })
  }
  await model.load()
  assert.ok(requests[0].path.includes('applicantId=2'))
  await model.cancel({ ...booking, status: 'CANCELLED' })
  assert.equal(requests.filter(row => row.method === 'POST').length, 0)
  assert.ok(model.error.value.includes('待审批'))
})
test('req_m2_007_detail_failure_clears_previous_record_instead_of_showing_another_application', async () => {
  const model = await state()
  globalThis.fetch = async path => path.includes('/timeline')
    ? json({ bookingId: 19, records: [{ id: 1, action: 'SUBMITTED', occurredAt: booking.timeFrom }] })
    : json(booking)
  await model.open(19)
  assert.equal(model.detail.value.bookingId, 19)
  globalThis.fetch = async () => json({ code: 'FORBIDDEN_MISSING_PERMISSION', message: '无权查看' }, 403)
  await model.open(20)
  assert.equal(model.detail.value, null)
  assert.deepEqual(model.records.value, [])
  assert.ok(model.error.value.includes('无权查看'))
})
test('req_m2_007_cancel202_keeps_saved_result_and_refreshes_actual_progress', async () => {
  const model = await state()
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes.push(options.headers['Idempotency-Key'])
      return json({ code: 'DOWNSTREAM_SYNC_PENDING', message: '释放待确认',
        details: { bookingId: 19, status: 'CANCELLED', syncStatus: 'PENDING' } }, 202)
    }
    return json({ items: [{ ...booking, status: 'CANCELLED', syncStatus: 'PENDING' }],
      total: 1, page: 1, pageSize: 20 })
  }
  await model.cancel(booking)
  assert.equal(model.error.value, '')
  assert.match(model.notice.value, /已保存.*同步/)
  assert.equal(model.items.value[0].syncStatus, 'PENDING')
  assert.equal(writes.length, 1)
})
test('req_m2_006_preview_uses_selected_interval_without_write_or_contact', async () => {
  const model = await state(); fill(model)
  const calls = []
  globalThis.fetch = async (path, options = {}) => {
    calls.push({ path: String(path), method: options.method })
    return json({ roomId: 7, maxMinutes: 120, bookable: true,
      approvalChain: [{ level: 1, approverId: 3, timeoutMinutes: 60 }] })
  }
  await model.checkPreview()
  const url = new URL(calls[0].path, 'http://test')
  assert.equal(url.pathname, '/api/m2/v2/room-booking-preview')
  assert.equal(url.searchParams.get('roomId'), '7')
  assert.equal(url.searchParams.get('contactPhone'), null)
  assert.equal(model.preview.value.maxMinutes, 120)
  assert.ok(calls.every(c => c.method !== 'POST'))
  model.dispose()
})
test('req_m2_002_final_hour_uses_next_day_midnight_for_preview_and_submission', async () => {
  const model = await state(); fill(model)
  const html = await renderToString(createSSRApp(Page))
  const preview = [], writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (path.includes('/room-booking-preview?')) {
      const query = new URL(path, 'http://test').searchParams
      preview.push([query.get('from'), query.get('to')])
      return json({ roomId: 7, maxMinutes: 120, bookable: true, approvalChain: [] })
    }
    if (options.method === 'POST') { writes.push(JSON.parse(options.body)); return json(booking, 201) }
    return json({ ...booking, records: [], items: [], total: 0 })
  }
  try {
    Object.assign(model.form, { date: '2028-02-29', fromHour: '23', toHour: '24' })
    await model.checkPreview()
    await model.submit()
    assert.deepEqual(preview, [['2028-02-29T23:00:00+08:00', '2028-03-01T00:00:00+08:00']])
    assert.equal(writes[0].date, '2028-02-29')
    assert.deepEqual([writes[0].timeFrom, writes[0].timeTo], preview[0])
    assert.equal((html.match(/value="24"/g) ?? []).length, 1)
    assert.match(html, /次日 00:00/)
    Object.assign(model.form, { fromHour: '23', toHour: '22' })
    await model.checkPreview()
    assert.equal(preview.length, 1)
    assert.match(model.previewError.value, /结束时间须晚于开始时间/)
  } finally { model.dispose() }
})
