import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, profile, mount, nextTick, require } from '../../web/src/admin/operations/test-harness.mjs'
let server, session
const originalFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => { await server?.close(); if (storage) Object.defineProperty(globalThis, 'localStorage', storage); else delete globalThis.localStorage })
const settle = async () => { await new Promise(r => setTimeout(r, 5)); await nextTick() }
test('req_m2_003_related_names_use_one_business_query_and_clear_old_actor', async () => {
  session.profile.value = profile(['ROOM_BOOKING_SUBMIT'])
  const Context = (await server.ssrLoadModule('/src/shared/components/BusinessPeople.vue')).default
  const Label = (await server.ssrLoadModule('/src/shared/components/PersonLabel.vue')).default
  const { defineComponent, h } = require('vue'), calls = []
  const Host = defineComponent({ render: () => h(Context, { kind: 'room-booking', recordId: 7 }, {
    default: () => [h(Label, { personId: 8, permission: 'ROOM_BOOKING_APPROVE' }),
      h(Label, { personId: 9, permission: 'ROOM_BOOKING_APPROVE' })],
  }) })
  globalThis.fetch = async path => {
    calls.push(String(path))
    return json({ namesAvailable: true, items: [{ id: 8, displayName: '当前审批老师' }, { id: 9, displayName: '第二级老师' }] })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('当前审批老师'))
    assert.ok(view.text().includes('第二级老师'))
    assert.deepEqual(calls, ['/api/m2/v2/room-bookings/7/participants'])
    let release
    globalThis.fetch = async () => new Promise(resolve => { release = resolve })
    session.profile.value = { ...profile(['ROOM_BOOKING_SUBMIT']), id: 99 }; await settle()
    assert.ok(!view.text().includes('当前审批老师'))
    session.profile.value = null
    release(json({ namesAvailable: true, items: [{ id: 8, displayName: '旧账号姓名' }] }))
    await settle()
    assert.ok(!view.text().includes('旧账号姓名'))
  } finally { view.app.unmount() }
})
test('req_m1_006_checkin_discards_old_actor_booking_choices', async () => {
  session.profile.value = profile(['SEAT_CHECKIN'])
  const Page = (await server.ssrLoadModule('/src/student/checkin/SeatCheckin.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} })); return {}
  }, render: () => h(Page) })
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const view = mount(Host, null)
  try {
    await settle()
    session.profile.value = { ...profile(['SEAT_CHECKIN']), id: 99 }
    release(json({ items: [{ reservationId: 7, roomName: '旧账号签到预约', seatNo: 'A01',
      timeFrom: '2026-11-27T01:00:00Z', timeTo: '2026-11-27T02:00:00Z',
      checkinDeadline: '2026-11-27T01:15:00Z', status: 'RESERVED' }] }))
    await settle()
    assert.ok(!view.text().includes('旧账号签到预约'))
  } finally { view.app.unmount() }
})
test('req_m1_009_booking_history_discards_old_login_response', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const Page = (await server.ssrLoadModule('/src/student/booking/BookingHistory.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} })); return {}
  }, render: () => h(Page) })
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const view = mount(Host, null)
  try {
    await settle()
    session.profile.value = { ...profile(['SEAT_BOOK']), id: 99 }
    release(json({ items: [{ reservationId: 7, roomName: '旧账号私人预约', seatNo: 'A01',
      timeFrom: '2026-11-27T01:00:00Z', timeTo: '2026-11-27T02:00:00Z',
      checkinDeadline: '2026-11-27T01:15:00Z', status: 'RESERVED' }], total: 1, page: 0, size: 20 }))
    await settle()
    assert.ok(!view.text().includes('旧账号私人预约'))
  } finally { view.app.unmount() }
})
test('req_m1_002_seat_search_explains_filtered_empty_results_and_clears_only_socket', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const Page = (await server.ssrLoadModule('/src/student/seat/SeatSearch.vue')).default
  const params = []
  globalThis.fetch = async path => {
    const url = new URL(String(path), 'http://localhost')
    if (url.pathname.includes('/configs/')) return json({ key: url.pathname.split('/').at(-1), version: 1, value: 4 })
    if (url.pathname.endsWith('/reservations:immediate')) return json({ enabled: true })
    if (url.pathname.endsWith('/rooms')) return json([
      { roomId: 7, name: '阅览室', location: '三楼', openWindows: [], availableSeatCount: 4 },
    ])
    if (url.pathname.endsWith('/available-seats')) {
      params.push(url.searchParams)
      return json(url.searchParams.has('powerSocketType') ? [] :
        [{ seatId: 8, roomId: 7, seatNo: 'A08', floor: 3, roomCapacity: 4, powerSocketType: 'FIXED' }])
    }
    return json({ id: session.profile.value.id, preferences: { favoriteRoomIds: [], powerSocketType: '', preferredRoomId: null } })
  }
  const view = mount(Page, resolve('web/src/student/seat/SeatSearch.vue'))
  try {
    await settle()
    view.all('select').find(node => node.children.some(option => option.props.value === 'FIXED')).props['onUpdate:modelValue']('RAIL')
    view.all('input').find(node => node.props.type === 'number' && node.props.placeholder === '不限').props['onUpdate:modelValue'](3)
    await settle()
    assert.match(view.text(), /共 4 个空位.*符合当前筛选 0 个/)
    assert.match(view.text(), /插座：轨道插座/)
    await view.find('button', '取消插座筛选').props.onClick()
    await settle()
    assert.equal(params.at(-1).get('floor'), '3')
    assert.equal(params.at(-1).has('powerSocketType'), false)
    assert.equal(params.at(-1).get('from'), params[0].get('from'))
    assert.match(view.text(), /A08/)
    assert.match(view.text(), /符合当前筛选 1 个/)
  } finally { view.app.unmount() }
})
test('req_m1_005_checkin_explains_wrong_code_keeps_context_and_shows_success', async () => {
  session.profile.value = profile(['SEAT_CHECKIN'])
  const Page = (await server.ssrLoadModule('/src/student/checkin/SeatCheckin.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} })); return {}
  }, render: () => h(Page) })
  const now = Date.now()
  const booking = { reservationId: 7, status: 'RESERVED', roomName: '第三阅览室', seatNo: 'A08',
    timeFrom: new Date(now - 60_000).toISOString(), checkinDeadline: new Date(now + 600_000).toISOString(),
    timeTo: new Date(now + 3600_000).toISOString() }
  const { formatTime } = await server.ssrLoadModule('/src/student/seat/seatApi.ts')
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (path !== '/api/m1/v1/checkins') return json({ items: [booking] })
    writes.push(JSON.parse(options.body))
    return writes.length === 1 ? json({ code: 'CHECKIN_CODE_INVALID', message: '签到请求未满足要求' }, 409)
      : json({ checkedInAt: new Date(now).toISOString() })
  }
  const view = mount(Host, null)
  try {
    await settle()
    const submit = async code => {
      view.find('input').props['onUpdate:modelValue'](code)
      await nextTick()
      await view.find('form').props.onSubmit({ preventDefault() {} })
      await settle()
    }
    await submit('000000000000')
    assert.match(view.text(), /重新读取.*12 位签到码/)
    assert.ok(view.text().includes(`签到截止 ${formatTime(booking.checkinDeadline)}`))
    assert.match(view.text(), /第三阅览室 A08/)
    await submit('000000000001')
    assert.deepEqual(writes.map(write => write.reservationId), [7, 7])
    assert.match(view.text(), /签到成功：第三阅览室 A08/)
    assert.ok(view.text().includes(`预约结束 ${formatTime(booking.timeTo)}`))
    assert.ok(view.text().includes('我的预约'))
  } finally { view.app.unmount() }
})
test('req_m1_009_reuse_is_operable_inside_the_detail_dialog', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const Page = (await server.ssrLoadModule('/src/student/booking/BookingHistory.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} })); return {}
  }, render: () => h(Page) })
  const reservation = { reservationId: 23, roomName: '测试阅览室', seatNo: 'A01',
    timeFrom: '2026-11-27T01:00:00Z', timeTo: '2026-11-27T02:00:00Z',
    checkinDeadline: '2026-11-27T01:15:00Z', status: 'COMPLETED' }
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (String(path).includes('/reservations?')) return json({ items: [reservation], total: 1, page: 0, size: 20 })
    if (path === '/api/m1/v1/reservations/23') return json(reservation)
    if (path === '/api/m1/v1/reservations:reuse' && options.method === 'POST') {
      writes.push(JSON.parse(options.body))
      return writes.length === 1 ? json({ code: 'SEAT_ALREADY_TAKEN', message: '座位冲突' }, 409)
        : json({ ...reservation, reservationId: 24, status: 'RESERVED' }, 201)
    }
    throw new Error(`意外的请求：${path}`)
  }
  const savedDocument = globalThis.document, savedElement = globalThis.HTMLElement
  globalThis.document = { activeElement: null }
  globalThis.HTMLElement = class HTMLElement {}
  const view = mount(Host, null)
  try {
    await settle()
    await view.find('button', '查看详情').props.onClick()
    await settle()
    const dialog = view.find('dialog')
    assert.equal(dialog?.props.open, true)
    view.find('button', '再次预约').props.onClick()
    await settle()
    assert.equal(writes.length, 0, '进入复用操作时不得直接提交')
    const form = view.find('form')
    let container = form?.parent
    while (container && container !== dialog) container = container.parent
    assert.ok(container === dialog, '复用表单必须在打开的详情弹窗内，否则无法操作')
    const day = `${new Date().getUTCFullYear() + 1}-01-02`
    const date = view.all('input').find(node => node.props.type === 'date')
    date.props['onUpdate:modelValue'](day)
    view.find('select').props['onUpdate:modelValue'](9)
    await nextTick()
    await form.props.onSubmit({ preventDefault() {} })
    await settle()
    assert.deepEqual(writes, [{ reservationId: 23, timeFrom: new Date(`${day}T09:00:00+08:00`).toISOString() }])
    assert.ok(view.text().includes('这个座位在所选时段已被预约'))
    assert.equal(view.find('dialog'), dialog, '冲突后应留在原弹窗内调整')
    const alternative = view.all('RouterLink').find(node => node.props.to?.path === '/student/seat')
    assert.deepEqual(alternative?.props.to?.query, {
      from: new Date(`${day}T09:00:00+08:00`).toISOString(),
      to: new Date(`${day}T10:00:00+08:00`).toISOString(),
    }, '换座须保留选中的完整时段')
    view.find('select').props['onUpdate:modelValue'](10)
    await nextTick()
    await form.props.onSubmit({ preventDefault() {} })
    await settle()
    assert.deepEqual(writes[1], { reservationId: 23, timeFrom: new Date(`${day}T10:00:00+08:00`).toISOString() })
    assert.ok(view.text().includes('再次预约成功：测试阅览室 A01'))
    assert.equal(view.find('dialog'), undefined, '成功后关闭详情，显示预约结果')
  } finally {
    view.app.unmount()
    globalThis.document = savedDocument
    globalThis.HTMLElement = savedElement
  }
})
test('req_d_007_department_choice_uses_named_existing_directory_without_raw_id_entry', async () => {
  session.profile.value = profile(['SPACE_ADMIN', 'IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/shared/components/DepartmentPicker.vue')).default
  const { defineComponent, h } = require('vue'), selected = []
  const Host = defineComponent({ render: () => h(Page, { modelValue: null,
    'onUpdate:modelValue': value => selected.push(value) }) })
  globalThis.fetch = async () => json({ items: [{ id: 8, code: 'CS', name: '计算机学院' }], total: 1, page: 0 })
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('计算机学院'))
    view.find('select').props.onChange({ target: { value: '8' } })
    assert.deepEqual(selected, [8])
    assert.equal(view.find('input'), undefined)
  } finally { view.app.unmount() }
})
test('req_m3_005_ticket_start_requires_explicit_confirmation_of_existing_booking_impact', async () => {
  session.profile.value = profile(['TICKET_READ', 'TICKET_REPAIR'])
  const Page = (await server.ssrLoadModule('/src/student/repair/TicketWorkspace.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: { ticketId: '19' } })); return {}
  }, render: () => h(Page) })
  const ticket = { ticketId: 19, ticketNo: 'T19', status: 'DISPATCHED', roomId: 7, reporterId: 3,
    assigneeId: 2, roomBlockActive: false, category: 'LIGHTING', createdAt: '2026-11-25T01:00:00Z' }
  const writes = []
  let status = ticket.status
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push(String(path)); status = 'IN_REPAIR'; return json({}) }
    if (String(path).endsWith('/tickets/19/start-impact')) return json({
      ticketId: 19, roomId: 7, reservationCount: 3, checkedAt: '2026-11-25T01:00:00Z',
    })
    if (String(path).endsWith('/timeline')) return json({ records: [] })
    if (String(path).endsWith('/tickets/19')) return json({ ...ticket, status, roomBlockActive: status === 'IN_REPAIR' })
    return json({ items: [ticket], total: 1 })
  }
  const savedDocument = globalThis.document, savedElement = globalThis.HTMLElement
  globalThis.document = { activeElement: null }; globalThis.HTMLElement = class HTMLElement {}
  const view = mount(Host, null)
  try {
    await settle()
    await view.find('button', '接单并开工').props.onClick()
    await settle()
    assert.deepEqual(writes, [], '必须先说明影响，再由维修人员确认开工')
    assert.match(view.text(), /整间教室.*取消.*不计违约/)
    assert.match(view.text(), /预计影响 3 笔预约/)
    await view.find('button', '确认开工').props.onClick()
    await settle()
    assert.deepEqual(writes, ['/api/m3/v1/tickets/19:start'])
    assert.match(view.text(), /整间教室已暂停使用/)
  } finally {
    view.app.unmount(); globalThis.document = savedDocument; globalThis.HTMLElement = savedElement
  }
})
test('req_m1_013_management_home_exposes_dispatch_and_independent_sync_tasks', async () => {
  session.profile.value = profile(['TICKET_MANAGE', 'IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/shared/workspace/Home.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url'), { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: { view: 'management' } })); return {}
  }, render: () => h(Page) })
  globalThis.fetch = async path => {
    if (String(path).includes('/tickets?')) return json({ total: 3, items: [{ ticketId: 19, ticketNo: 'T19', status: 'REPORTED', description: '等待派单' }] })
    if (String(path).includes('/outbox')) return json({ total: 1, items: [{ outboxId: 1, ticketId: 19, status: 'PENDING' }] })
    return json({ items: [{ id: 2, bookingId: 7, status: 'DEAD' }] })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('待派单'))
    assert.ok(view.text().includes('工单同步'))
    assert.ok(view.text().includes('申请同步'))
  } finally { view.app.unmount() }
})
test('req_m1_010_resource_sources_reads_approval_and_maintenance_independently', async () => {
  session.profile.value = profile(['SEAT_STATE_HISTORY_READ'])
  const Page = (await server.ssrLoadModule('/src/admin/operations/ResourceSources.vue')).default
  const { defineComponent, h } = require('vue')
  const Host = defineComponent({ render: () => h(Page, { roomId: '7' }) })
  globalThis.fetch = async () => json({ items: [
    { blockId: 1, source: 'M2_APPROVAL', sourceRef: 'approval-17', timeFrom: '2026-11-27T01:00:00Z', timeTo: '2026-11-27T02:00:00Z', status: 'ACTIVE' },
    { blockId: 2, source: 'M3_MAINTENANCE', sourceRef: 'ticket-21', timeFrom: null, timeTo: null, status: 'ACTIVE' },
  ], total: 2, page: 0, size: 20 })
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('教室审批占用'))
    assert.ok(view.text().includes('维修下架'))
    assert.ok(view.text().includes('approval-17'))
    assert.ok(view.text().includes('ticket-21'))
    assert.ok(view.text().includes('未指定结束'))
    session.profile.value = profile(['STATISTICS_READ']); await settle()
    assert.ok(!view.text().includes('approval-17'))
  } finally { view.app.unmount() }
})
test('req_m1_013_seat_choice_uses_global_numbers_and_emits_stable_id', async () => {
  session.profile.value = profile(['STATISTICS_READ'])
  const Page = (await server.ssrLoadModule('/src/shared/components/SeatChoice.vue')).default
  const { defineComponent, h } = require('vue'), selected = []
  const Host = defineComponent({ render: () => h(Page, { roomId: '7', modelValue: '',
    'onUpdate:modelValue': value => selected.push(value) }) })
  globalThis.fetch = async () => json([{ seatId: 19, seatNo: 'LIB-A01', active: true }])
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('LIB-A01'))
    view.find('select').props.onChange({ target: { value: '19' } })
    assert.deepEqual(selected, ['19'])
  } finally { view.app.unmount() }
})
test('req_d_007_room_launch_keeps_saved_duration_on_reload_failure_and_retries_flow_key', async () => {
  session.profile.value = profile(['SYSTEM_CONFIG_WRITE', 'IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/admin/seat/RoomLaunchPanel.vue')).default
  const { defineComponent, h } = require('vue')
  const Host = defineComponent({ render: () => h(Page, { room: { roomId: 7, name: '配置教室' } }) })
  let getCount = 0
  const keys = []
  globalThis.fetch = async (path, options = {}) => {
    if (String(path).includes('/people/')) return json({ items: [{ id: 8, displayName: '审批老师' }], total: 1 })
    if (options.method === 'POST') return json({ value: 120, version: 1 })
    if (options.method === 'PUT') {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw new Error('response lost')
      return json({ approverId: 8 })
    }
    getCount++
    return getCount === 1 ? json({ code: 'CONFIG_NOT_FOUND', message: '未初始化' }, 404)
      : json({ code: 'UPSTREAM_UNAVAILABLE', message: '读取暂不可用' }, 503)
  }
  const view = mount(Host, null)
  try {
    await settle()
    const minutes = view.all('input').find(node => node.props.type === 'number')
    minutes.props['onUpdate:modelValue'](120); await settle()
    await view.find('button', '初始化时长').props.onClick(); await settle()
    assert.ok(view.text().includes('时长已配置 · 120 分钟'))
    assert.ok(!view.text().includes('流程已保存'))
    view.find('select').props.onChange({ target: { value: '8' } }); await settle()
    await view.find('button', '保存单级流程').props.onClick()
    await view.find('button', '保存单级流程').props.onClick()
    assert.equal(keys.length, 2)
    assert.equal(keys[0], keys[1])
    assert.ok(view.text().includes('单级流程已保存'))
  } finally { view.app.unmount() }
})
test('req_m1_013_home_queries_overlapping_current_bookings_with_both_bounds', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const Page = (await server.ssrLoadModule('/src/shared/workspace/Home.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url')
  const { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} }))
    return {}
  }, render: () => h(Page) })
  const calls = []
  globalThis.fetch = async path => {
    const url = new URL(String(path), 'http://fixture')
    calls.push(url)
    if (!url.searchParams.get('from') || !url.searchParams.get('to'))
      return json({ code: 'INVALID_ARGUMENT', message: '必须成对提供时段' }, 400)
    return json({ items: [{ reservationId: 7, roomName: '当前阅览室', seatNo: 'A01',
      timeFrom: new Date(Date.now() - 3600000).toISOString(), timeTo: new Date(Date.now() + 3600000).toISOString(),
      checkinDeadline: new Date(Date.now() + 600000).toISOString(), status: 'CHECKED_IN' }], total: 1 })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('当前阅览室'))
    assert.ok(view.text().includes('已签到'))
    assert.ok(!view.text().includes('当前预约暂不可用'))
    assert.ok(Date.parse(calls[0].searchParams.get('from')) < Date.parse(calls[0].searchParams.get('to')))
  } finally { view.app.unmount() }
})
test('req_m2_006_rule_editor_adds_and_edits_real_nodes_without_json_entry', async () => {
  session.profile.value = profile(['IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/admin/room/RuleEditor.vue')).default
  const { defineComponent, h, ref } = require('vue')
  const value = ref('{"rules":[]}')
  const Host = defineComponent({ render: () => h(Page, { modelValue: value.value, disabled: false,
    'onUpdate:modelValue': next => { value.value = next } }) })
  globalThis.fetch = async () => json({ items: [], total: 0 })
  const view = mount(Host, null)
  try {
    view.find('button', '添加审批规则').props.onClick()
    await settle()
    view.find('button', '添加下一级').props.onClick()
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes.length, 2)
    const input = view.all('input').find(node => node.props.max === '525600')
    input.props.onInput({ target: { value: '90' } })
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes[0].timeoutMinutes, 90)
    view.find('button', '移除末级').props.onClick()
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes.length, 1)
  } finally { view.app.unmount() }
})
test('req_m2_006_rule_editor_explains_overlapping_same_priority_before_save', async () => {
  session.profile.value = profile(['IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/admin/room/RuleEditor.vue')).default
  const { defineComponent, h } = require('vue')
  const rule = { roomType: 'ANY', purpose: 'ANY', priority: 1, minMinutes: 60, maxMinutes: 120,
    nodes: [{ approverId: 8, timeoutMinutes: 60 }] }
  const Host = defineComponent({ render: () => h(Page, { disabled: false,
    modelValue: JSON.stringify({ rules: [rule, { ...rule, roomType: 'GENERAL', minMinutes: 120, maxMinutes: 180 }] }) }) })
  globalThis.fetch = async () => json({ items: [], total: 0 })
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('规则 1 与规则 2 在相同优先级下可能同时匹配'))
    assert.ok(view.text().includes('不限教室类型'))
    assert.ok(view.text().includes('不限用途'))
  } finally { view.app.unmount() }
})
test('req_d_006_person_picker_search_keeps_selected_name_and_ignores_other_actor', async () => {
  session.profile.value = profile(['ROOM_BOOKING_APPROVE'])
  const Page = (await server.ssrLoadModule('/src/shared/components/PersonPicker.vue')).default
  const { defineComponent, h } = require('vue')
  const selected = []
  const Host = defineComponent({ render: () => h(Page, { modelValue: 8, permission: 'ROOM_BOOKING_APPROVE',
    'onUpdate:modelValue': id => selected.push(id) }) })
  const calls = []
  globalThis.fetch = async path => {
    calls.push(String(path))
    return json({ items: [{ id: 8, displayName: '张老师', departmentName: '信息学院' }], total: 1 })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('张老师'))
    assert.ok(calls.some(p => p.includes('personId=8')))
    view.find('select').props.onChange({ target: { value: '8' } })
    assert.deepEqual(selected, [8])
    let release
    globalThis.fetch = async () => new Promise(r => { release = r })
    const button = view.find('button', '查找')
    const pending = button.props.onClick()
    session.profile.value = { ...profile(['ROOM_BOOKING_APPROVE']), id: 99 }
    release(json({ items: [{ id: 9, displayName: '旧账号结果' }], total: 1 }))
    await pending; await settle()
    assert.ok(!view.text().includes('旧账号结果'))
  } finally { view.app.unmount() }
})
