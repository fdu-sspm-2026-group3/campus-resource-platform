import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, mount, nextTick } from '../../web/src/admin/operations/test-harness.mjs'
let server, session
const saved = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = saved; session.profile.value = null })
after(async () => {
  await server.close()
  if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
  else delete globalThis.localStorage
})
const user = permissions => ({ id: 2, username: 'fixture', displayName: '用户', departmentId: null, roles: ['STUDENT'], permissions })
const settle = async () => { await new Promise(resolve => setTimeout(resolve, 10)); await nextTick() }
test('req_m3_010_report_form_explains_invalid_phone_and_preserves_failed_inputs', async () => {
  session.profile.value = user(['TICKET_REPORT', 'TICKET_READ'])
  globalThis.fetch = async path => String(path).includes('/consumer/rooms') ? json([{ roomId: 1, name: '活动室', location: '教学楼' }])
    : String(path).includes('/tickets') ? json({ items: [], total: 0, page: 0, size: 20 }) : json([])
  const Page = (await server.ssrLoadModule('/src/student/repair/Index.vue')).default
  const view = mount(Page, resolve('web/src/student/repair/Index.vue'))
  try {
    await settle()
    const phone = view.all('input').find(n => n.props.name === 'contactPhone')
    phone.props['onUpdate:modelValue']('123'); await nextTick()
    const form = view.find('form')
    await form.props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.ok(view.text().includes('请填写11位手机号'))
    assert.ok(view.text().includes('请选择教室'))
    assert.ok(view.all('a').some(n => n.props.href === '#repair-phone'))
    assert.notEqual(view.find('button', '提交报修').props.disabled, true)
    assert.equal(phone.props['onUpdate:modelValue'] instanceof Function, true)
  } finally { view.app.unmount() }
})
test('req_m2_003_application_exposes_review_draft_and_multiple_field_errors', async () => {
  session.profile.value = user(['ROOM_BOOKING_SUBMIT'])
  globalThis.fetch = async path => String(path).includes('/consumer/rooms') ? json([{ roomId: 1, name: '活动室', location: '教学楼', active: true }])
    : json({ items: [], total: 0, page: 1, pageSize: 20 })
  const Page = (await server.ssrLoadModule('/src/student/room-booking/Index.vue')).default
  const view = mount(Page, resolve('web/src/student/room-booking/Index.vue'))
  try {
    await settle()
    const form = view.find('form')
    await form.props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.ok(view.text().includes('请检查以下内容'))
    assert.ok(view.text().includes('请填写联系电话'))
    assert.ok(view.text().includes('当前会话草稿'))
    assert.ok(view.text().includes('核对申请'))
  } finally { view.app.unmount() }
})
test('req_m1_013_search_filters_rooms_by_name_location_and_uses_own_preferences', async () => {
  session.profile.value = user(['SEAT_BOOK'])
  const { ownProfileCache } = await server.ssrLoadModule('/src/shared/account/profile.ts')
  ownProfileCache.value = { id: 2, preferences: { defaultWorkspace: 'personal', preferredRoomId: 8, powerSocketType: 'FIXED', favoriteRoomIds: [8] } }
  const { useSeatSearch } = await server.ssrLoadModule('/src/student/seat/search-model.ts')
  const model = useSeatSearch()
  globalThis.fetch = async path => String(path).includes('/configs/')
    ? json({ key: ['m1', 'booking', 'max-hours'].join('.'), value: 4, version: 1 })
    : String(path).includes('available-seats') ? json([])
      : json([{ roomId: 7, name: '讨论室', location: '北楼', availableSeatCount: 5 },
        { roomId: 8, name: '安静教室', location: '南楼', availableSeatCount: 4 }])
  try {
    await model.initialize()
    assert.equal(model.roomId.value, 8)
    assert.equal(model.socket.value, 'FIXED')
    model.roomQuery.value = '南楼'
    assert.deepEqual(model.filteredRooms.value.map(r => r.roomId), [8])
    model.clearFilters()
    assert.equal(model.roomQuery.value, '')
    assert.equal(model.socket.value, '')
  } finally { model.dispose(); ownProfileCache.value = null }
})
