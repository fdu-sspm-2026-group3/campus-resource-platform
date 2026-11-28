import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
const { createSSRApp } = require('vue'), { renderToString } = require('@vue/server-renderer')
let server, session, state, Page
const originalFetch = globalThis.fetch
const booking = { bookingId: 19, roomId: 7, applicantId: 2, timeFrom: '2026-11-26T01:00:00Z',
  timeTo: '2026-11-26T02:00:00Z', purpose: '讨论', expectedAttendees: 8, status: 'CANCEL_PENDING_L2',
  currentLevel: 2, approvalChain: [{ level: 2, approverId: 4, status: 'APPROVED' }],
  cancellationChain: [{ level: 2, approverId: 4, assignedApproverId: 3, status: 'PENDING' }], syncStatus: 'SYNCED' }
const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  state = (await server.ssrLoadModule('/src/admin/room/model.ts')).useRoomApproval
  Page = (await server.ssrLoadModule('/src/admin/room/Index.vue')).default
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => { await server?.close() })
function model(permissions = ['ROOM_BOOKING_APPROVE']) {
  session.profile.value = { id: 3, permissions, roles: ['CUSTOM'] }
  return state()
}
test('req_m2_007_cancellation_uses_current_assignee_chain', async () => {
  const m = model()
  assert.equal(m.canOperate(booking), true)
  assert.equal(m.canOperate({ ...booking, cancellationChain: [{ ...booking.cancellationChain[0], assignedApproverId: 9 }] }), false)
  m.dispose()
})
test('req_m2_008_transfer_real_request_and_network_retry_keeps_intent', async () => {
  const m = model(), writes = []
  m.targetApprover.value = 8; m.transferReason.value = '请其他审批人处理'
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes.push({ path, body: JSON.parse(options.body), key: options.headers['Idempotency-Key'] })
      if (writes.length === 1) throw new Error('network')
      return json(booking)
    }
    return path.includes('/timeline') ? json({ records: [] }) : path.includes('?') ? json({ items: [], total: 0 }) : json(booking)
  }
  await m.transfer(booking, false); await m.transfer(booking, false)
  assert.equal(writes.length, 2); assert.equal(writes[0].key, writes[1].key)
  assert.equal(writes[1].path, '/api/m2/v2/room-bookings/19:transfer')
  assert.deepEqual(writes[1].body, { approverId: 8, reason: '请其他审批人处理' })
  m.dispose()
})
test('req_m2_003_manager_rules_and_compensation_use_actual_http', async () => {
  const m = model(['IDENTITY_MANAGE']), requests = []
  globalThis.fetch = async (path, options = {}) => {
    requests.push({ path, options })
    if (path.endsWith('/approval-rules')) return json({ version: 2, rules: [] })
    if (path.includes(':retry')) return json({ status: 'PENDING' })
    return json({ items: [{ id: 7, kind: 'RESOURCE', status: 'DEAD', bookingId: 19 }] })
  }
  await m.loadManagement()
  m.ruleDraft.value = JSON.stringify({ rules: [{ roomType: 'ANY', purpose: 'ANY', priority: 3, minMinutes: 60, maxMinutes: 120,
    nodes: [{ approverId: 8, timeoutMinutes: 10 }] }] })
  await m.saveRules()
  await m.retryCompensation({ id: 7, kind: 'RESOURCE', status: 'DEAD', bookingId: 19 })
  assert.ok(requests.some(r => r.options.method === 'PUT' && r.path === '/api/m2/v2/approval-rules'))
  assert.ok(requests.some(r => r.options.method === 'POST' && r.path === '/api/m2/v2/compensations/7:retry'))
  session.profile.value = { ...session.profile.value, permissions: [] }
  const before = requests.length
  await m.saveRules()
  assert.equal(requests.length, before)
  m.dispose()
})
test('req_m2_003_real_vue_exposes_manager_operations', async () => {
  model(['IDENTITY_MANAGE'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('审批规则'))
  assert.ok(html.includes('待补偿'))
})
test('req_m2_003_manager_has_visual_rule_editor_without_mandatory_json', async () => {
  model(['IDENTITY_MANAGE'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('添加审批规则'))
  assert.ok(!html.includes('须填真实审批用户 ID'))
  assert.ok(!html.includes('有效规则<textarea'))
})
