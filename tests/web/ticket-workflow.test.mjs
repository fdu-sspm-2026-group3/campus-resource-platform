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
const profile = (permissions, id = 3) => ({ id, username: 'test.actor', displayName: '工单操作人',
  departmentId: null, roles: ['SYSTEM_ADMIN'], permissions })
const ticket = { ticketId: 19, ticketNo: 'T20261125019', status: 'DISPATCHED', roomId: 7,
  category: 'LIGHTING', description: '照明故障等待维修', reporterId: 2, assigneeId: 3,
  contactPhoneMasked: '138****0000', roomBlockActive: false, createdAt: '2026-11-25T01:00:00Z' }
const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-test-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  Page = (await server.ssrLoadModule('/src/student/repair/Index.vue')).default
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (storageDescriptor) Object.defineProperty(globalThis, 'localStorage', storageDescriptor)
  else delete globalThis.localStorage
})
const state = async (permissions = ['TICKET_READ', 'TICKET_REPAIR'], id = 3) => {
  session.profile.value = profile(permissions, id)
  return (await server.ssrLoadModule('/src/student/repair/workflow.ts')).useTicketWorkflow()
}
const reads = path => path.includes('/timeline') ? json({ records: [] })
  : path.includes('?') ? json({ items: [ticket], total: 1 }) : json(ticket)

test('req_m3_009_real_vue_exposes_related_ticket_workspace', async () => {
  session.profile.value = profile(['TICKET_READ', 'TICKET_REPAIR'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('我的相关工单'))
  assert.ok(html.includes('刷新工单'))
})
test('req_m3_009_current_ticket_permissions_allow_management_route_without_legacy_grant', async () => {
  const { mayVisit } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  assert.equal(mayVisit(profile(['TICKET_DISPATCH']), '/admin/ticket'), true)
  assert.equal(mayVisit(profile(['TICKET_MANAGE']), '/admin/ticket'), true)
  assert.equal(mayVisit(profile(['FACILITY_ADMIN']), '/admin/ticket'), false)
})
test('req_m3_009_forbidden_message_does_not_claim_registered_permissions_are_missing', async () => {
  const { describe } = await server.ssrLoadModule('/src/admin/ticket/ticketAdminApi.ts')
  const { ApiError } = await server.ssrLoadModule('/src/shared/api/http.ts')
  assert.equal(describe(new ApiError(403, { code: 'NOT_ASSIGNEE', message: '不是本单维修人员' })), '不是本单维修人员')
})
test('req_m3_009_dispatcher_without_management_permission_never_sees_outbox_controls', async () => {
  const Admin = (await server.ssrLoadModule('/src/admin/ticket/Index.vue')).default
  session.profile.value = profile(['TICKET_READ', 'TICKET_DISPATCH'])
  assert.ok(!(await renderToString(createSSRApp(Admin))).includes('待补偿的外发'))
  session.profile.value = profile(['TICKET_READ', 'TICKET_MANAGE'])
  assert.ok((await renderToString(createSSRApp(Admin))).includes('待补偿的外发'))
})
test('req_m3_005_relation_and_current_permission_both_required_for_repair', async () => {
  const model = await state()
  globalThis.fetch = reads
  await model.open(19)
  assert.equal(model.can('start'), true)
  assert.equal(model.can('complete'), false)
  session.profile.value = profile(['TICKET_READ', 'TICKET_MANAGE'], 3)
  assert.equal(model.can('start'), false)
  session.profile.value = profile(['TICKET_READ', 'TICKET_REPAIR'], 4)
  assert.equal(model.can('start'), false)
  let writes = 0
  globalThis.fetch = async () => { writes++; return json({}) }
  await model.operate('start')
  assert.equal(writes, 0)
})
test('req_m3_005_same_intent_retry_keeps_key_and_pending202_is_not_resent', async () => {
  const model = await state()
  let writes = [], release, status = 'DISPATCHED'
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') {
      writes.push(options.headers['Idempotency-Key'])
      if (writes.length === 1) return new Promise(resolve => { release = resolve })
      if (writes.length === 2) throw new Error('network')
      status = 'IN_REPAIR'
      return json({ code: 'DOWNSTREAM_SYNC_PENDING', details: { ticketId: 19, status, pendingAction: 'BLOCK_ROOM' } }, 202)
    }
    return path.includes('/timeline') ? json({ records: [] }) : path.includes('?')
      ? json({ items: [], total: 0 }) : json({ ...ticket, status })
  }
  await model.open(19)
  const first = model.operate('start'), double = model.operate('start')
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(writes.length, 1)
  release(json({ code: 'UPSTREAM_UNAVAILABLE', message: '故障' }, 503))
  await first; await double
  await model.operate('start')
  await model.operate('start')
  assert.equal(new Set(writes).size, 1)
  assert.ok(model.notice.value.includes('待同步'))
  assert.equal(model.detail.value.status, 'IN_REPAIR')
  assert.equal(model.can('start'), false)
  assert.equal(writes.length, 3)
})
test('req_m3_005_changed_repair_payload_gets_new_key_and_short_note_is_blocked', async () => {
  const model = await state()
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push({ key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) }); throw new Error('network') }
    return path.includes('/timeline') ? json({ records: [] }) : json({ ...ticket, status: 'IN_REPAIR' })
  }
  await model.open(19)
  model.repairNote.value = '太短'
  await model.operate('complete')
  assert.equal(writes.length, 0)
  model.repairNote.value = '  已更换照明设备  '
  await model.operate('complete'); await model.operate('complete')
  assert.equal(writes[0].key, writes[1].key)
  assert.deepEqual(writes[0].body, { repairNote: '已更换照明设备' })
  model.repairNote.value = '另一份维修完成说明'
  await model.operate('complete')
  assert.notEqual(writes[2].key, writes[1].key)
})
test('req_m3_006_reporter_acceptance_rating_and_cancellation_respect_state', async () => {
  const model = await state(['TICKET_READ', 'TICKET_REPORT'], 2)
  let status = 'COMPLETED', writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push({ path, body: JSON.parse(options.body) }); return json({}) }
    return path.includes('/timeline') ? json({ records: [] }) : json({ ...ticket, status })
  }
  await model.open(19)
  assert.equal(model.can('accept'), true)
  assert.equal(model.can('cancel'), false)
  model.reason.value = '不行'
  await model.operate('reject')
  assert.equal(writes.length, 0)
  model.reason.value = '  仍然无法正常照明  '
  await model.operate('reject')
  assert.deepEqual(writes[0].body, { reason: '仍然无法正常照明' })
  status = 'ACCEPTED'
  await model.open(19)
  assert.equal(model.can('accept'), false)
  assert.equal(model.can('rating'), true)
  model.score.value = 6
  await model.operate('rating')
  assert.equal(writes.length, 1)
  model.score.value = 4
  await model.operate('rating')
  assert.ok(writes[1].path.endsWith('/rating'))
  assert.equal(writes[1].body.score, 4)
})
test('req_m3_009_permission_revocation_invalidates_pending_reads_and_clears_loading', async () => {
  const model = await state()
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const load = model.load()
  assert.equal(model.loading.value, true)
  session.profile.value = profile([], 3)
  await model.load()
  assert.equal(model.loading.value, false)
  release(json({ items: [ticket], total: 1 }))
  await load
  assert.deepEqual(model.items.value, [])
  assert.equal(model.total.value, 0)
})
test('req_m3_010_detail_failure_clears_old_ticket_and_timeline', async () => {
  const model = await state()
  globalThis.fetch = reads
  await model.open(19)
  globalThis.fetch = async () => json({ code: 'FORBIDDEN_MISSING_PERMISSION', message: '不可查看' }, 403)
  await model.open(20)
  assert.equal(model.detail.value, null)
  assert.deepEqual(model.records.value, [])
})
test('req_m3_006_existing_rating_is_readonly_and_no_new_rating_sent', async () => {
  const model = await state(['TICKET_READ', 'TICKET_REPORT'], 2)
  let writes = 0
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') writes++
    return path.includes('/timeline') ? json({ records: [] })
      : json({ ...ticket, status: 'ACCEPTED', rating: { score: 4, comment: '处理及时', createdAt: ticket.createdAt } })
  }
  await model.open(19)
  assert.equal(model.detail.value.rating.score, 4)
  assert.equal(model.can('rating'), false)
  await model.operate('rating')
  assert.equal(writes, 0)
})
test('req_m3_010_repair_queue_uses_server_assigned_scope', async () => {
  const session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  session.profile.value = { id: 3, roles: [], permissions: ['TICKET_READ', 'TICKET_REPAIR'] }
  const model = (await server.ssrLoadModule('/src/student/repair/workflow.ts')).useTicketWorkflow()
  let url
  globalThis.fetch = async path => { url = String(path); return json({ items: [], total: 0 }) }
  await model.load()
  assert.equal(new URL(url, 'http://test').searchParams.get('ownScope'), 'assigned')
  model.dispose()
})
