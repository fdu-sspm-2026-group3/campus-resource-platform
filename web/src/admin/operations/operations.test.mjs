import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { dirname, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'
import { createServer, createSSRApp, renderToString, json, profile, mount, nextTick, require } from './test-harness.mjs'
let server, session
const fetchBefore = globalThis.fetch, storageBefore = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = fetchBefore; session.profile.value = null })
after(async () => { await server?.close(); if (storageBefore) Object.defineProperty(globalThis, 'localStorage', storageBefore); else delete globalThis.localStorage })
const getModel = async () => (await server.ssrLoadModule('/src/admin/operations/model.ts')).useSeatOperations()
const report = { version: 'v1', timezone: 'Asia/Shanghai', from: '2026-11-25', to: '2026-11-26',
  rooms: [{ roomId: 7, openSeatHours: 0, reservedSeatHours: 0, utilizationRate: null,
    completedReservations: 4, activeSeatCount: 0, turnoverRate: null, violationCount: 6, peakHours: [] }] }
test('req_m1_011_statistics_today_shortcut_uses_one_campus_day', async () => {
  session.profile.value = profile(['STATISTICS_READ'])
  const Page = (await server.ssrLoadModule('/src/admin/operations/Statistics.vue')).default
  const calls = []
  globalThis.fetch = async path => {
    if (path.includes('/consumer/rooms')) return json([])
    calls.push(path); return json(report)
  }
  const view = mount(Page, 'web/src/admin/operations/Statistics.vue')
  try {
    const button = view.find('button', '今日')
    assert.ok(button, '需要可直接使用的今日范围')
    button.props.onClick(); await nextTick()
    await view.find('form').props.onSubmit({ preventDefault() {} })
    const query = new URL(calls[0], 'http://fixture')
    const dates = [query.searchParams.get('from'), query.searchParams.get('to')]
    assert.equal((Date.parse(dates[1]) - Date.parse(dates[0])) / 86400000, 1)
  } finally { view.app.unmount() }
})
test('req_m1_011_statistics_defaults_to_seven_campus_days', async () => {
  session.profile.value = profile(['STATISTICS_READ'])
  const model = await getModel()
  assert.match(model.statisticsFilter.from, /^\d{4}-\d{2}-\d{2}$/)
  assert.match(model.statisticsFilter.to, /^\d{4}-\d{2}-\d{2}$/)
  assert.equal((Date.parse(model.statisticsFilter.to) - Date.parse(model.statisticsFilter.from)) / 86400000, 7)
  model.dispose()
})
test('req_m1_011_actual_vue_form_submits_contract_dates_and_preserves_null_rates', async () => {
  session.profile.value = profile(['STATISTICS_READ'])
  const Page = (await server.ssrLoadModule('/src/admin/operations/Statistics.vue')).default
  const requests = []
  globalThis.fetch = async path => {
    if (path.includes('/consumer/rooms')) return json([{ roomId: 7, name: '测试阅览室', location: '一楼' }])
    requests.push(path); return json(report)
  }
  const view = mount(Page, 'web/src/admin/operations/Statistics.vue')
  try {
    const inputs = view.all('input')
    for (const [index, value] of ['2026-11-25', '2026-11-26'].entries()) inputs[index].props['onUpdate:modelValue'](value)
    inputs[2].props.onInput({ target: { value: '7' } })
    await nextTick()
    await view.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.equal(requests.length, 1)
    assert.equal(requests[0], '/api/m1/v1/statistics/rooms?from=2026-11-25&to=2026-11-26&roomId=7')
    assert.ok(view.text().includes('无可用分母'))
  } finally { view.app.unmount() }
})
test('req_m1_008_admin_pages_check_real_permissions_not_role_names', async () => {
  for (const [file, permission, title] of [
    ['Statistics', 'STATISTICS_READ', '运营统计'], ['Violations', 'SEAT_VIOLATION_READ_ALL', '违约记录'],
    ['StateHistory', 'SEAT_STATE_HISTORY_READ', '座位状态来源追溯']]) {
    const Page = (await server.ssrLoadModule(`/src/admin/operations/${file}.vue`)).default
    session.profile.value = profile([])
    const denied = await renderToString(createSSRApp(Page))
    assert.ok(denied.includes(file === 'Violations' ? '没有查询违约的权限' : permission)); assert.ok(!denied.includes('<form'))
    session.profile.value = profile([permission])
    assert.ok((await renderToString(createSSRApp(Page))).includes(title))
  }
})
test('req_m1_010_history_requires_paired_offset_times_and_preserves_sources_and_nulls', async () => {
  session.profile.value = profile(['SEAT_STATE_HISTORY_READ'])
  const model = await getModel(), calls = []
  globalThis.fetch = async path => { calls.push(path); return json({ seatId: 9, seatNo: 'A9', roomId: 7,
    records: [{ occurredAt: '2026-11-25T01:00:00Z', fromStatus: null, toStatus: 'BLOCKED',
      source: 'M3_REPAIR', sourceRef: 'ticket:12', reason: null, operator: null }] }) }
  Object.assign(model.historyFilter, { seatId: '9', from: '2026-11-25T08:00:00+08:00', to: '' })
  await model.loadHistory(); assert.equal(calls.length, 0)
  model.historyFilter.to = '2026-11-25T10:00:00+08:00'
  await model.loadHistory()
  assert.equal(new URL(calls[0], 'http://test').searchParams.get('from'), model.historyFilter.from)
  assert.equal(model.history.value.records[0].sourceRef, 'ticket:12')
  assert.equal(model.history.value.records[0].operator, null)
  model.dispose()
})
test('req_m1_010_history_selects_one_seat_before_query_and_keeps_schedule_all_options', async () => {
  session.profile.value = profile(['SEAT_STATE_HISTORY_READ'])
  const Page = (await server.ssrLoadModule('/src/admin/operations/StateHistory.vue')).default
  const calls = []
  globalThis.fetch = async path => {
    calls.push(path)
    if (path.includes('/consumer/rooms/7/seats')) return json([{ seatId: 9, seatNo: 'A9', active: true }])
    if (path.endsWith('/consumer/rooms')) return json([{ roomId: 7, name: '测试阅览室', location: '一楼', active: true }])
    if (path.includes('/seat-states/9/history')) return json({ seatId: 9, seatNo: 'A9', roomId: 7, records: [] })
    return json({ items: [], total: 0, page: 0, size: 20 })
  }
  const view = mount(Page, 'web/src/admin/operations/StateHistory.vue')
  try {
    await nextTick()
    assert.ok(view.text().includes('请选择教室'), '追溯不能把空教室显示为全量查询')
    assert.ok(view.text().includes('请选择座位'), '追溯接口需要具体座位')
    assert.equal(view.find('button', '查询来源').props.disabled, true)
    const selects = view.all('select')
    selects[0].props.onChange({ target: { selectedOptions: [{ value: '7' }] } })
    await nextTick()
    assert.equal(view.find('button', '查询来源').props.disabled, true)
    view.all('select')[1].props.onChange({ target: { value: '9' } })
    await nextTick()
    assert.equal(view.find('button', '查询来源').props.disabled, false)
    await view.find('form').props.onSubmit({ preventDefault() {} })
    assert.ok(calls.includes('/api/m1/v1/seat-states/9/history'))
    const times = view.all('input').filter(input => input.props.type === 'datetime-local')
    assert.equal(times.length, 2, '管理员应通过北京时间控件选择范围')
    times[0].props['onUpdate:modelValue']('2026-11-25T08:00')
    times[1].props['onUpdate:modelValue']('2026-11-25T10:00')
    await nextTick()
    await view.find('form').props.onSubmit({ preventDefault() {} })
    const offset = new URL(calls.filter(path => path.includes('/seat-states/9/history')).at(-1), 'http://test').searchParams
    assert.equal(offset.get('from'), '2026-11-25T08:00:00+08:00')
    assert.equal(offset.get('to'), '2026-11-25T10:00:00+08:00')
  } finally { view.app.unmount() }
  session.profile.value = profile(['STATISTICS_READ'])
  const Schedule = (await server.ssrLoadModule('/src/admin/operations/Reservations.vue')).default
  const html = await renderToString(createSSRApp(Schedule))
  assert.ok(html.includes('全部教室'))
  assert.ok(html.includes('全部座位'))
})
test('req_m1_008_admin_pagination_filter_reset_errors_and_revoked_pending_results', async () => {
  session.profile.value = profile(['SEAT_VIOLATION_READ_ALL'])
  const model = await getModel(), paths = []
  globalThis.fetch = async path => { paths.push(path); return json({ items: [], total: 42, page: 0, size: 20 }) }
  await model.loadViolations(); assert.equal(paths[0], '/api/m1/v1/violations?page=0&size=20')
  model.violationFilter.userId = '19'; model.violationPage.value = 2
  await model.loadViolations(true)
  assert.equal(paths[1], '/api/m1/v1/violations?page=0&size=20&userId=19')
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const pending = model.loadViolations()
  session.profile.value = profile([])
  release(json({ items: [{ violationId: 3, userId: 19 }], total: 1 }))
  await pending
  assert.equal(model.violations.value, null); assert.equal(model.loading.value, false)
  session.profile.value = profile(['SEAT_VIOLATION_READ_ALL'])
  globalThis.fetch = async () => json({ code: 'UPSTREAM_UNAVAILABLE', message: '名称服务不可用', traceId: 'trace-7' }, 503)
  await model.loadViolations(); assert.ok(model.error.value.includes('名称服务不可用'))
  model.dispose()
})
test('req_m1_010_room_trace_opens_from_a_record_and_limits_source_links_to_current_permissions', async () => {
  session.profile.value = profile(['SEAT_STATE_HISTORY_READ', 'TICKET_DISPATCH'])
  const file = '/src/admin/operations/StateHistory.vue'
  const Page = (await server.ssrLoadModule(file)).default
  const { createRouter, createMemoryHistory } = await import(
    pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/:pathMatch(.*)*', component: { render: () => null } },
  ] })
  await router.push('/admin/operations/history?roomId=7')
  const urls = []
  globalThis.fetch = async path => {
    const url = new URL(path, 'http://fixture')
    urls.push(url)
    if (path.endsWith('/consumer/rooms')) return json([{ roomId: 7, name: '测试阅览室', active: true }])
    if (path.endsWith('/seats')) return json([{ seatId: 9, seatNo: 'A9', active: true }])
    if (path.includes('/seat-states/9/history')) return json({ seatId: 9, seatNo: 'A9', roomId: 7, records: [] })
    const source = [
      { blockId: 1, source: 'M3_MAINTENANCE', sourceRef: '12', reason: '检修空调', status: 'RELEASED' },
      { blockId: 2, source: 'M2_APPROVAL', sourceRef: '58', reason: '活动申请', status: 'RELEASED' },
    ]
    const items = source.filter(item => item.status === url.searchParams.get('status'))
    return json({ items, total: items.length, page: 0, size: 20 })
  }
  const view = mount(Page, 'web' + file, app => app.use(router))
  const flush = async () => { await new Promise(resolve => setImmediate(resolve)); await nextTick() }
  try {
    await flush()
    const blocks = () => urls.filter(url => url.pathname.endsWith('/room-blocks'))
    assert.equal(blocks().at(-1)?.searchParams.get('roomId'), '7')
    assert.equal(blocks().at(-1)?.searchParams.get('status'), 'ACTIVE')
    assert.ok(!urls.some(url => url.pathname.includes('/seat-states/')), '只有教室编号时不查询座位历史')
    view.all('select').find(row => row.props['aria-label'] === '占用状态').props['onUpdate:modelValue']('RELEASED')
    await flush()
    assert.equal(blocks().at(-1).searchParams.get('status'), 'RELEASED')
    assert.ok(view.text().includes('检修空调'))
    assert.ok(view.all('a').some(link => link.props.href === '/admin/ticket?ticketId=12'))
    assert.ok(!view.all('a').some(link => link.props.href?.startsWith('/admin/room?')))
    await router.push('/admin/operations/history?roomId=7&seatId=9')
    await flush()
    assert.ok(urls.some(url => url.pathname.endsWith('/seat-states/9/history')))
  } finally { view.app.unmount() }
})
