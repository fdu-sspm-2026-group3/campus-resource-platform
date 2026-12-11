import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, createSSRApp, renderToString, json, profile, mount, nextTick } from '../../admin/operations/test-harness.mjs'
let server, session
const savedFetch = globalThis.fetch, savedStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = savedFetch; session.profile.value = null })
after(async () => { await server?.close(); if (savedStorage) Object.defineProperty(globalThis, 'localStorage', savedStorage); else delete globalThis.localStorage })
test('req_m1_008_real_vue_student_queries_only_self_even_with_read_all_and_pages', async () => {
  session.profile.value = profile(['SEAT_BOOK', 'SEAT_VIOLATION_READ_ALL'])
  const Page = (await server.ssrLoadModule('/src/student/violations/Index.vue')).default
  const paths = []
  globalThis.fetch = async path => {
    paths.push(path)
    return path.endsWith('/restriction')
      ? json({ userId: 2, restriction: { triggerViolationId: 123, suspendedUntil: '2099-01-01T00:00:00Z' } })
      : json({ items: [], page: Number(new URL(path, 'http://local').searchParams.get('page')), size: 20, total: 21 })
  }
  const view = mount(Page, 'web/src/student/violations/Index.vue')
  try {
    await new Promise(resolve => setImmediate(resolve)); await nextTick()
    assert.equal(paths[0], '/api/m1/v1/violations?page=0&size=20&userId=2')
    assert.equal(view.all('input').length, 0)
    await view.find('button', '下一页').props.onClick(); await nextTick()
    assert.equal(paths[1], '/api/m1/v1/violations/restriction')
    assert.equal(paths[2], '/api/m1/v1/violations?page=1&size=20&userId=2')
    assert.match(view.text(), /暂不能创建座位预约/)
    assert.ok(view.text().includes('我的违约记录'))
  } finally { view.app.unmount() }
})
test('req_m1_008_student_permissionless_page_does_not_offer_query', async () => {
  session.profile.value = profile(['SEAT_VIOLATION_READ_ALL'])
  const Page = (await server.ssrLoadModule('/src/student/violations/Index.vue')).default
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('没有座位预约权限')); assert.ok(!html.includes('<button'))
})
test('req_m1_008_cross_user_reply_rejected_and_revoked_inflight_data_never_shown', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const { useMyViolations } = await server.ssrLoadModule('/src/student/violations/model.ts')
  const model = useMyViolations()
  globalThis.fetch = async () => json({ items: [{ userId: 19 }], page: 0, size: 20, total: 1 })
  await model.load()
  assert.equal(model.result.value, null)
  assert.ok(model.error.value.includes('本人'))
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const pending = model.load()
  session.profile.value = { ...profile(['SEAT_BOOK']), id: 3 }
  release(json({ items: [{ userId: 2 }], total: 1, page: 0, size: 20 }))
  await pending
  assert.equal(model.result.value, null); assert.equal(model.loading.value, false)
  model.dispose()
})
