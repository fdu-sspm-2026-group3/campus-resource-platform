import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { readFile } from 'node:fs/promises'
import { mount, nextTick } from '../operations/test-harness.mjs'
const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
const originalFetch = globalThis.fetch
const originalStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
let server, Page, session
const room = { roomId: 7, name: '校级教室', location: '图书馆', departmentId: null,
  capacity: 60, floor: 1, visibility: 'CAMPUS', active: true }
const seat = { seatId: 9, roomId: 7, seatNo: null, legacySeatNo: 'A01', powerSocketType: 'NONE', active: true }
const json = (body, status = 200) => new Response(status === 204 ? null : JSON.stringify(body), { status })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  Page = (await server.ssrLoadModule('/src/admin/seat/Index.vue')).default
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (originalStorage) Object.defineProperty(globalThis, 'localStorage', originalStorage)
  else delete globalThis.localStorage
})
async function model() {
  session.profile.value = { id: 17, username: 'test', displayName: '管理员', roles: ['CUSTOM'], permissions: ['SPACE_ADMIN'] }
  return (await server.ssrLoadModule('/src/admin/seat/model.ts')).useSpaceManagement()
}
function reads(path) {
  if (path.endsWith('/opening-rules')) return json({ weeklyOpenWindows: [], openWindowExceptions: [] })
  if (path.endsWith('/seats')) return json([seat])
  if (path.endsWith('/rooms')) return json([room])
  return json(room)
}
test('req_d_007_vue_has_real_management_and_role_names_do_not_grant_write', async () => {
  await model()
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('新增教室'))
  assert.ok(html.includes('刷新列表'))
  assert.ok(!html.includes('此页面尚未实现'))
  session.profile.value.permissions = []
  session.profile.value = { ...session.profile.value, roles: ['SYSTEM_ADMIN'] }
  assert.ok((await renderToString(createSSRApp(Page))).includes('没有空间管理权限'))
})
test('req_d_007_management_exposes_room_launch_steps', async () => {
  await model()
  globalThis.fetch = async path => reads(path)
  const view = mount(Page, 'web/src/admin/seat/Index.vue')
  const settle = async () => { await new Promise(resolve => setImmediate(resolve)); await nextTick() }
  const section = name => view.all('button').find(button => button.text === name)
  try {
    await settle()
    assert.match(view.text(), /请选择一间教室/)
    assert.ok(!section('启停与注销'))
    const search = view.all('input').find(input => input.props.type === 'search')
    search.props['onUpdate:modelValue']('不存在'); await nextTick()
    assert.match(view.text(), /没有匹配的教室/)
    search.props['onUpdate:modelValue']('图书馆'); await nextTick()
    await view.all('button').find(button => button.children.some(node => node.text === room.name)).props.onClick()
    await settle()
    assert.match(view.text(), /上线配置清单/)
    assert.ok(section('申请配置'))
    assert.ok(!section('注销教室'))
    section('开放安排').props.onClick(); await nextTick()
    assert.match(view.text(), /日期例外/)
    assert.ok(!section('注销教室'))
    section('启停与注销').props.onClick(); await nextTick()
    assert.ok(section('注销教室').props.disabled)
    assert.ok(!section('登记整批座位'))
    section('新增教室').props.onClick(); await nextTick()
    assert.match(view.text(), /登记新教室/)
    assert.ok(!section('启停与注销'))
  } finally { view.app.unmount() }
})
test('req_d_007_readiness_uses_saved_windows_and_new_room_opens_its_configuration', async () => {
  const state = await model()
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') return json(room, 201)
    return reads(path)
  }
  state.newRoom()
  Object.assign(state.form, { name: '校级教室', location: '图书馆' })
  await state.saveRoom()
  assert.equal(state.selected.value?.roomId, 7)
  assert.equal(state.editing.value, true)
  assert.equal(state.readiness.value.find(item => item.label === '计划开放窗口').done, false)
  state.form.weeklyOpenWindows = [{ dayOfWeek: 1, windows: [{ from: '08:00', to: '22:00' }] }]
  assert.equal(state.readiness.value.find(item => item.label === '计划开放窗口').done, false)
})
test('req_d_007_space_read_response_from_old_actor_does_not_populate_new_actor', async () => {
  const state = await model()
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const pending = state.refresh()
  session.profile.value = { ...session.profile.value, id: 99 }
  release(json([room]))
  await pending
  assert.deepEqual(state.rooms.value, [])
})
test('req_d_007_saved_exception_opening_is_distinct_from_weekly_or_unsaved_rules', async () => {
  const state = await model()
  const exception = { date: '2099-07-10', reason: '临时开放', windows: [{ from: '08:00', to: '22:00' }] }
  const closure = { date: '2099-07-09', reason: '关闭', windows: [] }
  globalThis.fetch = async path => path.endsWith('/opening-rules') ? json({
    weeklyOpenWindows: [], openWindowExceptions: [closure, exception],
  }) : reads(path)
  try {
    await state.openRoom(room)
    assert.equal(state.readiness.value.find(item => item.label === '计划开放窗口').done, true)
    assert.match(state.readiness.value.find(item => item.label === '计划开放窗口').detail, /未设每周开放.*2099-07-10/)
    assert.doesNotMatch(state.readiness.value.find(item => item.label === '计划开放窗口').detail, /2099-07-09/)
    state.form.openWindowExceptions.splice(1, 1)
    assert.equal(state.readiness.value.find(item => item.label === '计划开放窗口').done, true)
    session.profile.value = { ...session.profile.value, id: 99 }
    assert.equal(state.readiness.value.find(item => item.label === '计划开放窗口').done, false)
  } finally { state.dispose() }
})
test('req_d_007_create_and_update_send_real_v2_nullable_department_and_all_rules', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST' || options.method === 'PUT') { writes.push({ path, ...options }); return json(room) }
    return reads(path)
  }
  state.newRoom()
  Object.assign(state.form, { name: '校级教室', location: '图书馆', capacity: 60, departmentId: null, visibility: 'CAMPUS' })
  await state.saveRoom()
  assert.equal(writes[0].path, '/api/d/space/v2/rooms')
  assert.equal(JSON.parse(writes[0].body).departmentId, null)
  assert.deepEqual(JSON.parse(writes[0].body).weeklyOpenWindows, [])
  await state.openRoom(room)
  state.form.name = '修改'
  await state.saveRoom()
  assert.equal(writes[1].method, 'PUT')
  assert.equal(writes[1].path, '/api/d/space/v2/rooms/7')
})
test('req_d_008_seat_registration_uses_global_number_and_validates_whole_batch', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push(JSON.parse(options.body)); return json([{ ...seat, seatNo: 'LIB-A01' }], 201) }
    return reads(path)
  }
  await state.openRoom(room)
  state.batch.value = 'LIB-A01,FIXED\nLIB-A01,NONE'
  await state.registerSeats()
  assert.equal(writes.length, 0)
  assert.ok(state.error.value.includes('重复'))
  state.batch.value = 'LIB-A01,FIXED\nLIB-A02,RAIL'
  await state.registerSeats()
  assert.deepEqual(writes[0], { seats: [{ seatNo: 'LIB-A01', powerSocketType: 'FIXED' }, { seatNo: 'LIB-A02', powerSocketType: 'RAIL' }] })
})
test('req_d_007_unknown_write_result_retries_same_key_then_new_intent_rotates', async () => {
  const state = await model(), keys = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'PUT') {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw new Error('response lost')
      return json(room)
    }
    return reads(path)
  }
  await state.openRoom(room)
  await state.saveRoom()
  assert.ok(state.error.value)
  await state.saveRoom()
  assert.equal(keys[0], keys[1])
  state.form.name = '新名称'
  await state.saveRoom()
  assert.notEqual(keys[2], keys[1])
})
test('req_d_011_revoked_permission_removes_controls_and_blocks_writes', async () => {
  const state = await model()
  globalThis.fetch = async path => reads(path)
  await state.openRoom(room)
  session.profile.value = { ...session.profile.value, permissions: [] }
  let writes = 0
  globalThis.fetch = async () => { writes++; return json(room) }
  await state.saveRoom()
  await state.setActive()
  await state.deleteRoom()
  assert.equal(writes, 0)
  assert.equal(state.canManage.value, false)
})
test('req_d_007_delete_requires_confirmation_and_204_is_followed_by_real_list_refresh', async () => {
  const state = await model(), calls = []
  globalThis.fetch = async (path, options = {}) => {
    calls.push({ path, method: options.method })
    if (options.method === 'DELETE') return json(null, 204)
    return reads(path)
  }
  await state.openRoom(room)
  await state.deleteRoom()
  assert.equal(calls.filter(c => c.method === 'DELETE').length, 0)
  state.deleteConfirmed.value = true
  await state.deleteRoom()
  assert.equal(calls.filter(c => c.method === 'DELETE').length, 1)
  assert.equal(state.selected.value, null)
  assert.equal(calls.at(-1).path, '/api/d/space/v2/rooms')
})
test('req_d_008_seat_update_reads_and_edits_real_global_number', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'PUT') { writes.push({ path, body: JSON.parse(options.body) }); return json({ ...seat, seatNo: 'LIB-A01' }) }
    return reads(path)
  }
  await state.openRoom(room)
  state.editSeat(seat)
  state.seatForm.seatNo = 'LIB-A01'
  state.seatForm.active = false
  await state.saveSeat()
  assert.equal(writes[0].path, '/api/d/space/v2/seats/9')
  assert.deepEqual(writes[0].body, { seatNo: 'LIB-A01', powerSocketType: 'NONE', active: false })
})
test('req_d_007_empty_numeric_inputs_become_null_for_school_and_unknown_floor', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push(JSON.parse(options.body)); return json(room) }
    return reads(path)
  }
  state.newRoom()
  Object.assign(state.form, { name: '校级', location: '测试楼', departmentId: '', floor: '' })
  await state.saveRoom()
  assert.equal(writes.length, 1)
  assert.equal(writes[0].departmentId, null)
  assert.equal(writes[0].floor, null)
})
test('req_d_007_double_click_and_edit_cannot_submit_second_pending_body', async () => {
  const state = await model()
  let release, writes = 0
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes++
      return new Promise(resolve => { release = () => resolve(json(room)) })
    }
    return reads(path)
  }
  state.newRoom()
  Object.assign(state.form, { name: '教室', location: '测试楼' })
  const first = state.saveRoom()
  const second = state.saveRoom()
  state.form.name = '修改中'
  const third = state.saveRoom()
  assert.equal(writes, 1)
  release()
  await Promise.all([first, second, third])
  assert.equal(writes, 1)
})
test('req_d_007_room_type_defaults_and_edit_round_trip_to_v2', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST' || options.method === 'PUT') {
      writes.push(JSON.parse(options.body))
      return json({ ...room, roomType: 'LAB' })
    }
    if (path.endsWith('/opening-rules') || path.endsWith('/seats')) return reads(path)
    return json(path.endsWith('/rooms') ? [{ ...room, roomType: 'LAB' }] : { ...room, roomType: 'LAB' })
  }
  state.newRoom()
  assert.equal(state.form.roomType, 'GENERAL')
  Object.assign(state.form, { name: '实验室', location: '测试楼', roomType: 'LAB' })
  await state.saveRoom()
  assert.equal(writes[0].roomType, 'LAB')
  await state.openRoom(room)
  assert.equal(state.form.roomType, 'LAB')
  state.form.roomType = 'SEMINAR'
  await state.saveRoom()
  assert.equal(writes[1].roomType, 'SEMINAR')
})
test('req_d_007_invalid_room_type_blocks_request_and_forty_chars_are_valid', async () => {
  const state = await model(), writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push(JSON.parse(options.body)); return json(room) }
    return reads(path)
  }
  state.newRoom()
  Object.assign(state.form, { name: '类型测试', location: '测试楼' })
  for (const roomType of ['', ' ', 'lab', 'LAB-ROOM', 'A'.repeat(41)]) {
    state.form.roomType = roomType
    await state.saveRoom()
    assert.equal(writes.length, 0)
    assert.ok(state.error.value.includes('类型'))
  }
  state.form.roomType = 'A'.repeat(40)
  await state.saveRoom()
  assert.equal(writes[0].roomType, 'A'.repeat(40))
})
test('req_d_008_retirement_requires_seat_confirmation_then_calls_delete_without_number_or_body', async () => {
  const state = await model(), calls = []
  let deleted = false
  globalThis.fetch = async (path, options = {}) => {
    calls.push({ path, ...options })
    if (options.method === 'DELETE') { deleted = true; return json(null, 204) }
    if (path.endsWith('/seats')) return json(deleted ? [] : [seat])
    return reads(path)
  }
  await state.openRoom(room)
  state.editSeat(seat)
  await state.deleteSeat()
  assert.equal(calls.filter(c => c.method === 'DELETE').length, 0)
  state.seatDeleteConfirmed.value = true
  await state.deleteSeat()
  const removal = calls.find(c => c.method === 'DELETE')
  assert.equal(removal.path, '/api/d/space/v2/seats/9')
  assert.equal(removal.body, undefined)
  assert.ok(removal.headers['Idempotency-Key'])
  assert.equal(state.seatId.value, null)
  assert.equal(state.seatDeleteConfirmed.value, false)
  assert.deepEqual(state.seats.value, [])
  assert.ok(state.notice.value.includes('注销'))
  const source = await readFile(resolve('web/src/admin/seat/Index.vue'), 'utf8')
  assert.ok(source.includes('@click="state.deleteSeat"'))
  assert.ok(source.includes('v-model="seatDeleteConfirmed"'))
  assert.ok(source.includes('已有预约'))
})
test('req_d_008_retirement_lost_response_keeps_same_intent_and_switching_seat_resets_confirmation', async () => {
  const state = await model(), keys = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'DELETE') {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw new Error('response lost')
      return json(null, 204)
    }
    return reads(path)
  }
  await state.openRoom(room)
  state.editSeat(seat)
  state.seatDeleteConfirmed.value = true
  await state.deleteSeat()
  assert.equal(state.seatId.value, 9)
  assert.ok(state.error.value)
  await state.deleteSeat()
  assert.equal(keys[0], keys[1])
  state.editSeat({ ...seat, seatId: 10 })
  assert.equal(state.seatDeleteConfirmed.value, false)
  state.seatDeleteConfirmed.value = true
  await state.deleteSeat()
  assert.notEqual(keys[2], keys[1])
})
test('req_d_008_parallel_retirement_and_current_permission_revocation_do_not_submit_again', async () => {
  const state = await model()
  let release, writes = 0
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'DELETE') {
      writes++
      return new Promise(resolve => { release = () => resolve(json(null, 204)) })
    }
    return reads(path)
  }
  await state.openRoom(room)
  state.editSeat(seat)
  state.seatDeleteConfirmed.value = true
  const first = state.deleteSeat(), second = state.deleteSeat()
  assert.equal(writes, 1)
  session.profile.value = { ...session.profile.value, permissions: [] }
  release()
  await Promise.all([first, second])
  await state.deleteSeat()
  assert.equal(writes, 1)
  assert.equal(state.canManage.value, false)
  assert.equal(state.seatId.value, null)
  assert.equal(state.seatDeleteConfirmed.value, false)
})
