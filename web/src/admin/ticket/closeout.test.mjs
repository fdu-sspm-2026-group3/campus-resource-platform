import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, session, Page
const originalFetch = globalThis.fetch
const descriptor = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const profile = permissions => ({ id: 12, username: 'synthetic.manager', displayName: '管理人',
  departmentId: null, roles: ['SYSTEM_ADMIN'], permissions })
const response = (body, status = 200) => new Response(JSON.stringify(body), { status })
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  Page = (await server.ssrLoadModule('/src/admin/ticket/Index.vue')).default
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (descriptor) Object.defineProperty(globalThis, 'localStorage', descriptor)
  else delete globalThis.localStorage
})
const model = async (permissions = ['TICKET_MANAGE', 'TICKET_DISPATCH']) => {
  session.profile.value = profile(permissions)
  const module = await server.ssrLoadModule('/src/admin/ticket/closeout.ts')
  return module.useTicketCloseout()
}
test('req_m3_002_real_vue_management_exposes_coverage_and_recovery_without_role_grants', async () => {
  session.profile.value = profile(['TICKET_MANAGE'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('维修服务覆盖'))
  assert.ok(html.includes('集中审计待发'))
  assert.ok(!html.includes('本页只读'))
  session.profile.value = profile(['TICKET_DISPATCH'])
  const limited = await renderToString(createSSRApp(Page))
  assert.ok(!limited.includes('维修服务覆盖'))
  assert.ok(!limited.includes('集中审计待发'))
})
test('req_m3_002_coverage_uses_people_and_named_room_choices', async () => {
  session.profile.value = profile(['TICKET_MANAGE'])
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('搜索姓名'))
  assert.ok(html.includes('选择服务教室'))
  assert.ok(!html.includes('教室 ID（逗号分隔）'))
})
test('req_m3_002_coverage_save_preserves_same_intent_key_and_changes_rotate_it', async () => {
  const state = await model()
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'PUT') { writes.push({ path, key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) }); throw Error('network') }
    return response({ items: [] })
  }
  state.userId.value = '41'
  state.roomIds.value = '7,8'
  state.categories.value = ['LIGHTING']
  await state.saveCoverage(); await state.saveCoverage()
  assert.equal(writes.length, 2)
  assert.equal(writes[0].key, writes[1].key)
  assert.deepEqual(writes[0].body, { enabled: true, categories: ['LIGHTING'], roomIds: [7, 8] })
  state.roomIds.value = '9'
  await state.saveCoverage()
  assert.notEqual(writes[2].key, writes[1].key)
  session.profile.value = profile([])
  await state.saveCoverage()
  assert.equal(writes.length, 3)
})
test('req_x_007_dead_recovery_checks_reason_and_preserves_original_target_retry_key', async () => {
  const state = await model()
  const row = { outboxId: 31, status: 'DEAD' }
  const writes = []
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes.push({ path, key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) }); throw Error('network') }
    return response({ items: [], total: 0 })
  }
  state.reason.value = '短'
  await state.recover('BUSINESS', row)
  assert.equal(writes.length, 0)
  state.reason.value = '  当前身份已修复并核对原请求  '
  await state.recover('BUSINESS', row); await state.recover('BUSINESS', row)
  assert.equal(writes[0].key, writes[1].key)
  assert.deepEqual(writes[0].body, { reason: '当前身份已修复并核对原请求' })
  assert.ok(writes[0].path.endsWith('/outbox/31:retry'))
  await state.recover('AUDIT', { id: 31, status: 'DEAD' })
  assert.notEqual(writes[2].key, writes[1].key)
  assert.ok(writes[2].path.endsWith('/audit-outbox/31:retry'))
  await state.recover('BUSINESS', { outboxId: 32, status: 'SENT' })
  assert.equal(writes.length, 3)
})
test('req_m3_002_candidate_selection_never_guesses_first_and_explicit_auto_rejects_ambiguity', async () => {
  const state = await model(['TICKET_DISPATCH'])
  const choices = [{ userId: 41 }, { userId: 42 }]
  let writes = 0
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') { writes++; return response({}) }
    return response({ items: choices })
  }
  await state.loadCandidates(19)
  assert.equal(state.selectedCandidate.value, '')
  await state.dispatchCandidate(19, false)
  await state.autoDispatch(19, false)
  assert.equal(writes, 0)
  state.selectedCandidate.value = '42'
  await state.dispatchCandidate(19, false)
  assert.equal(writes, 1)
})
test('req_m3_009_revoked_management_discards_pending_audit_and_coverage_reads', async () => {
  const state = await model()
  let finish
  globalThis.fetch = () => new Promise(resolve => { finish = resolve })
  const load = state.loadCoverage()
  session.profile.value = profile([])
  await state.loadCoverage()
  finish(response({ items: [{ userId: 41 }] }))
  await load
  assert.deepEqual(state.coverages.value, [])
  assert.equal(state.loading.value, false)
})
test('req_m3_009_candidate_old_response_cannot_replace_refreshed_candidates', async () => {
  const state = await model(['TICKET_DISPATCH'])
  const replies = []
  globalThis.fetch = () => new Promise(resolve => replies.push(resolve))
  const first = state.loadCandidates(19), second = state.loadCandidates(19)
  replies[1](response({ items: [{ userId: 42 }] })); await second
  replies[0](response({ items: [{ userId: 41 }] })); await first
  assert.deepEqual(state.candidates.value.map(row => row.userId), [42])
})
test('req_m3_009_old_actor_audit_error_cannot_erase_new_actor_audit', async () => {
  const state = await model()
  const replies = []
  globalThis.fetch = () => new Promise(resolve => replies.push(resolve))
  const first = state.loadAudit()
  session.profile.value = { ...profile(['TICKET_MANAGE']), id: 99 }
  const second = state.loadAudit()
  replies[1](response({ items: [{ id: 2 }] })); await second
  replies[0](response({ code: 'UPSTREAM_UNAVAILABLE', message: '旧账号故障' }, 503)); await first
  assert.deepEqual(state.audits.value.map(row => row.id), [2])
  assert.ok(!state.error.value.includes('旧账号故障'))
})
