import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, profile, mount, nextTick } from './test-harness.mjs'
let server, session
const originalFetch = globalThis.fetch
const storageBefore = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (storageBefore) Object.defineProperty(globalThis, 'localStorage', storageBefore)
  else delete globalThis.localStorage
})
const response = (page = 0) => ({ page, size: 20, total: 21, items: [{ reservationId: 81 + page,
  roomId: 7, seatId: 101, timeFrom: '2026-11-26T00:00:00Z', timeTo: '2026-11-26T01:00:00Z', status: 'RESERVED' }] })
async function view() {
  session.profile.value = profile(['STATISTICS_READ'])
  const Page = (await server.ssrLoadModule('/src/admin/operations/Reservations.vue')).default
  return mount(Page, 'web/src/admin/operations/Reservations.vue')
}
function fill(view, values = ['2026-11-26', '2026-11-27', '7', '101']) {
  for (const [index, value] of values.slice(0, 2).entries()) view.all('input')[index].props['onUpdate:modelValue'](value)
  view.all('select')[0].props.onChange({ target: { selectedOptions: [{ value: values[2] }] } })
  view.all('select')[1].props.onChange({ target: { value: values[3] } })
}
test('req_m1_011_actual_vue_schedule_submits_resources_and_paginates_without_people', async () => {
  const calls = []
  globalThis.fetch = async path => {
    if (path.includes('/consumer/rooms')) return json(path.includes('/seats') ? [] : [])
    calls.push(path); return json(response(Number(new URL(path, 'http://test').searchParams.get('page'))))
  }
  const v = await view()
  try {
    fill(v); v.all('select')[2].props['onUpdate:modelValue']('RESERVED'); await nextTick()
    await v.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    const query = new URL(calls[0], 'http://test')
    assert.equal(query.pathname, '/api/m1/v1/operations/reservations')
    assert.deepEqual(Object.fromEntries(query.searchParams), {
      from: '2026-11-26', to: '2026-11-27', roomId: '7', seatId: '101', status: 'RESERVED', page: '0', size: '20',
    })
    assert.ok(v.text().includes('81')); assert.ok(v.text().includes('已预约'))
    assert.ok(!v.text().includes('测试用户'))
    await v.find('button', '下一页').props.onClick(); await nextTick()
    assert.equal(new URL(calls[1], 'http://test').searchParams.get('page'), '1')
    assert.ok(v.text().includes('82'))
    await v.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.equal(new URL(calls[2], 'http://test').searchParams.get('page'), '0')
  } finally { v.app.unmount() }
})
test('req_d_003_actual_vue_schedule_denies_current_missing_permission_and_discards_pending', async () => {
  const v = await view()
  try {
    session.profile.value = profile(['SPACE_ADMIN']); await nextTick()
    assert.equal(v.find('form'), undefined); assert.ok(v.text().includes('STATISTICS_READ'))
    session.profile.value = profile(['STATISTICS_READ']); await nextTick()
    fill(v); await nextTick()
    let release
    globalThis.fetch = () => new Promise(resolve => { release = resolve })
    const pending = v.find('form').props.onSubmit({ preventDefault() {} })
    await nextTick()
    session.profile.value = profile([]); await nextTick()
    release(json(response())); await pending; await nextTick()
    assert.ok(!v.text().includes('81')); assert.equal(v.find('form'), undefined)
  } finally { v.app.unmount() }
})
test('req_m1_011_actual_vue_schedule_rejects_bad_dates_and_shows_real_errors_empty_results', async () => {
  const v = await view(), calls = []
  globalThis.fetch = async path => { calls.push(path); return json({ items: [], total: 0, page: 0, size: 20 }) }
  try {
    fill(v, ['2026-11-26', '2026-12-28', '', '']); await nextTick()
    await v.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.equal(calls.length, 0); assert.ok(v.text().includes('31天'))
    fill(v, ['2026-11-26', '2026-11-27', '', '']); await nextTick()
    await v.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.ok(v.text().includes('暂无匹配预约'))
    globalThis.fetch = async () => json({ code: 'FORBIDDEN_MISSING_PERMISSION', message: '当前权限已撤销', traceId: 'trace-81' }, 403)
    await v.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.ok(v.text().includes('当前权限已撤销')); assert.ok(v.text().includes('trace-81'))
    assert.ok(!v.text().includes('暂无匹配预约'))
  } finally { v.app.unmount() }
})
