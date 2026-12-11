import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { mount, nextTick, json } from '../../web/src/admin/operations/test-harness.mjs'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createRouter, createMemoryHistory } = require('vue-router')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, Page
before(async () => {
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  Page = (await server.ssrLoadModule('/src/admin/identity/Index.vue')).default
})
after(async () => { await server?.close() })
const profile = (permissions, roles = ['CUSTOM']) => ({
  id: 2, username: 'test.admin', displayName: '管理验收', departmentId: null, roles, permissions,
})
const render = async (permissions, roles, extra = {}) => {
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/admin/identity', component: Page }, { path: '/login', component: { render: () => null } },
  ] })
  await router.push('/admin/identity')
  await router.isReady()
  return renderToString(createSSRApp(Page, { profile: { ...profile(permissions, roles), ...extra } }).use(router))
}

test('req_d_001_real_vue_renders_all_authorized_management_entries', async () => {
  const html = await render(['IDENTITY_MANAGE', 'SYSTEM_CONFIG_WRITE', 'AUDIT_READ'])
  for (const text of ['用户管理', '院系管理', '角色与权限', '系统配置', '操作审计', '变更记录', '服务账号'])
    assert.ok(html.includes(text), '缺少可操作入口：' + text)
  assert.ok(!html.includes('此页面尚未实现'))
})
test('req_d_004_audit_reader_does_not_receive_identity_management_controls', async () => {
  const html = await render(['AUDIT_READ'])
  assert.ok(html.includes('操作审计'))
  assert.ok(!html.includes('用户管理'))
  assert.ok(!html.includes('服务账号'))
})
test('req_d_005_configuration_permission_exposes_only_its_panel', async () => {
  const html = await render(['SYSTEM_CONFIG_WRITE'])
  assert.ok(html.includes('系统配置'))
  assert.ok(html.includes('为新教室启用预约'), '配置页必须传递当前权限以启用初始化入口')
  assert.ok(!html.includes('用户管理'))
  assert.ok(!html.includes('操作审计'))
})
test('req_d_001_role_names_do_not_grant_a_management_interface', async () => {
  const html = await render([], ['SYSTEM_ADMIN'])
  assert.ok(html.includes('当前账号没有身份管理权限'))
  assert.ok(!html.includes('用户管理'))
})
test('req_d_001_custom_role_with_permission_can_use_management', async () => {
  assert.ok((await render(['IDENTITY_MANAGE'], ['MY_CUSTOM_ROLE'])).includes('用户管理'))
})
test('req_d_002_profile_credentials_are_never_rendered', async () => {
  const html = await render(['IDENTITY_MANAGE'], [], { accessToken: 'private-token-test', passwordHash: 'private-hash-test' })
  assert.ok(!html.includes('private-token-test'))
  assert.ok(!html.includes('private-hash-test'))
})
test('req_d_001_user_search_matches_subsequent_pages_and_all_selected_filters', async () => {
  const Users = (await server.ssrLoadModule('/src/admin/identity/UsersPanel.vue')).default
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  const fetch = globalThis.fetch, storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  identitySession.profile.value = profile(['IDENTITY_MANAGE'])
  const rows = Array.from({ length: 111 }, (_, i) => ({ id: i + 1, username: `student${i}`, displayName: `测试 ${i}`,
    departmentId: 7, enabled: true, roleIds: [] }))
  Object.assign(rows[100], { displayName: '共同关键字', enabled: false })
  Object.assign(rows[101], { displayName: '共同关键字', departmentId: 8, enabled: false })
  Object.assign(rows[102], { displayName: '共同关键字' })
  const reads = []
  globalThis.fetch = async path => {
    const url = new URL(String(path), 'http://test')
    if (url.pathname.endsWith('/users')) {
      const page = Number(url.searchParams.get('page')), size = Number(url.searchParams.get('size') ?? 20)
      reads.push(Object.fromEntries(url.searchParams))
      const selected = url.searchParams.get('q') === '共同关键字'
        && url.searchParams.get('departmentId') === '7' && url.searchParams.get('enabled') === 'false'
        ? [rows[100]] : rows
      return json({ items: selected.slice(page * size, (page + 1) * size), total: selected.length, page, size })
    }
    if (url.pathname.endsWith('/departments')) return json({ items: [{ id: 7, name: '计算机学院' }, { id: 8, name: '数学学院' }], total: 2 })
    return json({ items: [], total: 0 })
  }
  const view = mount(Users, resolve('web/src/admin/identity/UsersPanel.vue'))
  try {
    await new Promise(resolve => setTimeout(resolve, 10)); await nextTick()
    const search = view.find('input')
    assert.equal(search?.props.type, 'search')
    search.props['onUpdate:modelValue']('共同关键字')
    view.all('select')[0].props['onUpdate:modelValue']('7')
    view.all('select')[1].props['onUpdate:modelValue']('disabled')
    await nextTick()
    await view.find('form').props.onSubmit({ preventDefault() {} })
    await nextTick()
    assert.match(view.text(), /student100/)
    assert.doesNotMatch(view.text(), /student101|student102/)
    assert.match(view.text(), /共 1 条/)
    assert.equal(reads.length, 2, '一次搜索只读取一页')
    assert.deepEqual(reads[1], { page: '0', size: '20', q: '共同关键字', departmentId: '7', enabled: 'false' })
  } finally {
    view.app.unmount(); globalThis.fetch = fetch; identitySession.profile.value = null
    if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
    else delete globalThis.localStorage
  }
})

test('req_d_001_same_intent_shares_a_pending_write_and_retries_the_same_key', async () => {
  const { createIntent } = await server.ssrLoadModule('/src/admin/identity/intent.ts')
  let sequence = 0, calls = 0, release
  const intent = createIntent(() => 'intent-' + ++sequence)
  const keys = []
  const operation = key => { calls++; keys.push(key); return new Promise(resolve => { release = resolve }) }
  const first = intent.run({ name: 'first' }, operation)
  const second = intent.run({ name: 'first' }, operation)
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(calls, 1)
  release('created')
  assert.equal(await first, 'created')
  assert.equal(await second, 'created')
  await assert.rejects(intent.run({ name: 'first' }, async key => { keys.push(key); throw new Error('network') }))
  await intent.run({ name: 'first' }, async key => { keys.push(key); return 'replayed' })
  assert.equal(new Set(keys).size, 1)
  await intent.run({ name: 'edited' }, async key => { assert.notEqual(key, keys[0]) })
})
test('req_d_001_editing_a_pending_intent_cannot_silently_submit_another_body', async () => {
  const { createIntent } = await server.ssrLoadModule('/src/admin/identity/intent.ts')
  const intent = createIntent(() => 'stable-intent')
  let release
  const pending = intent.run({ name: 'first' }, () => new Promise(resolve => { release = resolve }))
  await new Promise(resolve => setTimeout(resolve, 0))
  await assert.rejects(intent.run({ name: 'changed' }, async () => 'wrong'))
  release('first')
  assert.equal(await pending, 'first')
})

test('req_d_002_navigation_uses_live_permissions_and_never_role_names', async () => {
  const { createNavigationGuard } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  let permissions = ['IDENTITY_MANAGE'], calls = 0
  const guard = createNavigationGuard(async () => { calls++; return profile(permissions, ['SYSTEM_ADMIN']) })
  assert.equal(await guard({ path: '/admin/identity', fullPath: '/admin/identity' }), true)
  permissions = []
  assert.equal((await guard({ path: '/admin/identity', fullPath: '/admin/identity' })).path, '/forbidden')
  assert.equal(calls, 2)
})
test('req_d_002_login_redirects_stay_inside_the_application', async () => {
  const { safeNext } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  for (const target of ['https://example.com', '//example.com', 'javascript:alert(1)', '/login', '/%2f%2fexample.com'])
    assert.equal(safeNext(target, profile([])), '/student/home')
  assert.equal(safeNext('/admin/identity?tab=roles', profile(['IDENTITY_MANAGE'])), '/admin/identity?tab=roles')
})
test('req_d_002_identity_outage_or_missing_session_never_allows_an_admin_page', async () => {
  const { createNavigationGuard } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  const missing = createNavigationGuard(async () => null)
  assert.equal((await missing({ path: '/admin/identity', fullPath: '/admin/identity' })).path, '/login')
  const unavailable = createNavigationGuard(async () => { throw new Error('offline') })
  const decision = await unavailable({ path: '/admin/identity', fullPath: '/admin/identity' })
  assert.equal(decision.path, '/login')
  assert.equal(decision.query.unavailable, '1')
})

test('req_d_002_legacy_student_logout_clears_the_shared_account_display', async () => {
  const storageDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const windowDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'window')
  const values = new Map()
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key),
  } })
  Object.defineProperty(globalThis, 'window', { configurable: true, value: new EventTarget() })
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  try {
    const student = await server.ssrLoadModule('/src/student/seat/seatApi.ts')
    student.setStudentToken('synthetic-test-token')
    identitySession.profile.value = profile(['SEAT_BOOK'])
    student.setStudentToken(null)
    assert.equal(student.signedIn.value, false)
    assert.equal(identitySession.profile.value, null)
  } finally {
    identitySession.profile.value = null
    if (storageDescriptor) Object.defineProperty(globalThis, 'localStorage', storageDescriptor)
    else delete globalThis.localStorage
    if (windowDescriptor) Object.defineProperty(globalThis, 'window', windowDescriptor)
    else delete globalThis.window
  }
})

test('req_d_002_identity_outage_keeps_an_existing_student_session_but_not_admin_access', async () => {
  const { createNavigationGuard } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  const guard = createNavigationGuard(async () => { throw new Error('offline') }, () => profile(['SEAT_BOOK']))
  assert.equal(await guard({ path: '/student/booking', fullPath: '/student/booking' }), true)
  assert.equal((await guard({ path: '/admin/identity', fullPath: '/admin/identity' })).path, '/login')
})
