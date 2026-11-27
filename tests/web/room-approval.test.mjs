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
const booking = { bookingId: 19, roomId: 7, applicantId: 2, timeFrom: '2026-11-26T01:00:00Z',
  timeTo: '2026-11-26T02:00:00Z', purpose: '课程小组讨论', expectedAttendees: 8, status: 'PENDING_L1',
  currentLevel: 1, approvalChain: [{ level: 1, approverId: 3, status: 'PENDING' }], syncStatus: 'NOT_REQUIRED' }
const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
const profile = permissions => ({ id: 3, username: 'test.approver', displayName: '审批人',
  departmentId: null, roles: ['CUSTOM'], permissions })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  Page = (await server.ssrLoadModule('/src/admin/room/Index.vue')).default
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (storageDescriptor) Object.defineProperty(globalThis, 'localStorage', storageDescriptor)
  else delete globalThis.localStorage
})
const state = async () => {
  session.profile.value = profile(['ROOM_BOOKING_APPROVE'])
  return (await server.ssrLoadModule('/src/admin/room/model.ts')).useRoomApproval()
}
test('req_m2_007_real_vue_exposes_approval_list_without_role_based_grants', async () => {
  session.profile.value = profile(['ROOM_BOOKING_APPROVE'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('教室申请审批'))
  assert.ok(html.includes('刷新列表'))
  assert.ok(!html.includes('此页面尚未实现'))
  session.profile.value = { ...profile([]), roles: ['SYSTEM_ADMIN'] }
  assert.ok((await renderToString(createSSRApp(Page))).includes('没有教室审批权限'))
})
test('req_m2_003_only_current_designated_approver_can_send_actions', async () => {
  const model = await state()
  let writes = 0
  globalThis.fetch = async () => { writes++; return json(booking) }
  assert.equal(model.canOperate(booking), true)
  assert.equal(model.canOperate({ ...booking, status: 'APPROVED' }), false)
  const other = { ...booking, approvalChain: [{ level: 1, approverId: 4, status: 'PENDING' }] }
  assert.equal(model.canOperate(other), false)
  await model.operate(other, 'approve')
  assert.equal(writes, 0)
})
test('req_m2_007_approval_default_requests_server_pending_scope', async () => {
  const model = await state()
  let url
  globalThis.fetch = async path => { url = String(path); return json({ items: [], total: 0 }) }
  await model.load()
  assert.equal(new URL(url, 'http://test').searchParams.get('pendingForMe'), 'true')
  model.dispose()
})
test('req_m2_004_short_rejection_never_sent_and_valid_reason_is_preserved', async () => {
  const model = await state()
  const bodies = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { bodies.push(JSON.parse(options.body)); return json({ ...booking, status: 'REJECTED' }) }
    return path.includes('/timeline') ? json({ records: [] }) : path.includes('?') ? json({ items: [], total: 0 }) : json(booking)
  }
  model.reason.value = '太短'
  await model.operate(booking, 'reject')
  assert.equal(bodies.length, 0)
  assert.ok(model.error.value.includes('五'))
  model.reason.value = '  用途不符合要求  '
  await model.operate(booking, 'reject')
  assert.deepEqual(bodies, [{ reason: '用途不符合要求' }])
})
test('req_x_007_accepted_pending_response_is_visible_and_refresh_reads_current_status', async () => {
  const model = await state()
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes.push(options.headers['Idempotency-Key'])
      return json({ code: 'DOWNSTREAM_SYNC_PENDING', message: '审批已保存',
        details: { bookingId: 19, status: 'APPROVED', syncStatus: 'PENDING' } }, 202)
    }
    return path.includes('/timeline') ? json({ records: [] })
      : path.includes('?') ? json({ items: [], total: 0 })
      : json({ ...booking, status: 'APPROVED', syncStatus: 'PENDING' })
  }
  await model.operate(booking, 'approve')
  assert.ok(model.notice.value.includes('待同步'))
  assert.equal(model.detail.value.syncStatus, 'PENDING')
  assert.equal(writes.length, 1)
  assert.equal(model.canOperate(model.detail.value), false)
  globalThis.fetch = async path => path.includes('/timeline') ? json({ records: [] })
    : json({ ...booking, status: 'APPROVED', syncStatus: 'SYNCED' })
  await model.open(19)
  assert.equal(model.detail.value.syncStatus, 'SYNCED')
})
test('req_m2_003_network_retry_reuses_approval_key_and_different_intent_rotates_it', async () => {
  const model = await state()
  const keys = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw new Error('network')
      return json({ ...booking, status: 'APPROVED' })
    }
    return path.includes('/timeline') ? json({ records: [] }) : path.includes('?') ? json({ items: [], total: 0 }) : json(booking)
  }
  await model.operate(booking, 'approve')
  await model.operate(booking, 'approve')
  assert.equal(keys[0], keys[1])
  model.opinion.value = '新的审批意见'
  await model.operate({ ...booking, bookingId: 20 }, 'approve')
  assert.notEqual(keys[2], keys[1])
})

test('req_m2_007_revoked_permission_clears_loading_and_ignores_pending_list_response', async () => {
  const model = await state()
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const pendingLoad = model.load()
  assert.equal(model.loading.value, true)
  session.profile.value = profile([])
  await model.load()
  assert.equal(model.loading.value, false)
  release(json({ items: [booking], total: 1, page: 1, pageSize: 20 }))
  await pendingLoad
  assert.deepEqual(model.items.value, [])
  assert.equal(model.total.value, 0)
  assert.equal(model.loading.value, false)
})
