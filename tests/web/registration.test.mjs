import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { readFile } from 'node:fs/promises'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createRouter, createMemoryHistory } = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server
const originalFetch = globalThis.fetch
const originalStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => null, setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
})
afterEach(() => {
  globalThis.fetch = originalFetch
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => null, setItem() {}, removeItem() {} } })
})
after(async () => {
  await server?.close()
  if (originalStorage) Object.defineProperty(globalThis, 'localStorage', originalStorage)
  else delete globalThis.localStorage
})
async function render(path) {
  const Page = (await server.ssrLoadModule(path === '/register' ? '/src/shared/auth/Register.vue' : '/src/shared/auth/Login.vue')).default
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/login', component: Page }, { path: '/register', component: Page },
  ] })
  await router.push(path); await router.isReady()
  return renderToString(createSSRApp(Page).use(router))
}
test('req_d_018_public_register_page_contains_minimal_form_and_login_link', async () => {
  const html = await render('/register')
  for (const text of ['创建校园账号', '确认密码', '显示名称', 'href="/login"']) assert.ok(html.includes(text), text)
  assert.ok(!html.includes('<select'), '注册不能选择角色或院系')
})
test('req_d_018_login_exposes_registration_without_dropping_existing_form', async () => {
  const html = await render('/login')
  assert.ok(html.includes('href="/register"'))
  assert.ok(html.includes('autocomplete="current-password"'))
})
test('req_d_018_password_pages_expose_visibility_and_honest_recovery_help', async () => {
  const login = await render('/login'), registration = await render('/register')
  assert.ok(login.includes('显示密码'))
  assert.ok(login.includes('忘记密码'))
  assert.ok(login.includes('管理员'))
  assert.ok(registration.includes('显示密码'))
  assert.ok(registration.includes('72字节'))
})
test('req_d_018_registration_route_is_public_without_profile_lookup', async () => {
  const source = await readFile(resolve('web/src/router/index.ts'), 'utf8')
  assert.ok(source.includes("path: '/register'"))
  const { createNavigationGuard } = await server.ssrLoadModule('/src/shared/auth/policy.ts')
  let calls = 0
  const guard = createNavigationGuard(async () => { calls++; throw new Error('offline') })
  assert.equal(await guard({ path: '/register', fullPath: '/register' }), true)
  assert.equal(calls, 0)
})
test('req_d_018_password_confirmation_and_utf8_limit_prevent_requests', async () => {
  const { useRegistration } = await server.ssrLoadModule('/src/shared/auth/registration.ts')
  const state = useRegistration()
  let calls = 0
  globalThis.fetch = async () => { calls++; throw new Error('must not request') }
  Object.assign(state.form, { username: 'new_user', displayName: '新用户', password: 'Register-Test#2026', confirmPassword: 'other' })
  assert.equal(await state.submit(), null)
  assert.match(state.error.value, /一致/)
  state.form.password = state.form.confirmPassword = '密'.repeat(25)
  assert.equal(await state.submit(), null)
  assert.match(state.error.value, /72/)
  assert.equal(calls, 0)
})
test('req_d_018_network_retry_reuses_intent_and_success_clears_passwords', async () => {
  const { useRegistration } = await server.ssrLoadModule('/src/shared/auth/registration.ts')
  const state = useRegistration()
  Object.assign(state.form, { username: 'new_user', displayName: '新用户', password: 'Register-Test#2026', confirmPassword: 'Register-Test#2026' })
  const keys = [], bodies = []
  globalThis.fetch = async (url, options) => {
    assert.ok(String(url).endsWith('/auth/register'))
    keys.push(options.headers['Idempotency-Key']); bodies.push(JSON.parse(options.body))
    if (keys.length === 1) throw new Error('response lost')
    return new Response(JSON.stringify({ id: 4, username: 'new_user', displayName: '新用户' }), { status: 201 })
  }
  assert.equal(await state.submit(), null)
  assert.equal((await state.submit()).username, 'new_user')
  assert.equal(new Set(keys).size, 1)
  assert.deepEqual(Object.keys(bodies[0]).sort(), ['displayName', 'password', 'username'])
  assert.equal(state.form.password, '')
  assert.equal(state.form.confirmPassword, '')
})
test('req_d_018_public_registration_omits_stale_session_without_clearing_it', async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'expired-session', setItem() {}, removeItem() { assert.fail('注册不能清除既有会话') } } })
  const { useRegistration } = await server.ssrLoadModule('/src/shared/auth/registration.ts')
  const state = useRegistration()
  Object.assign(state.form, { username: 'new_user', displayName: '新用户',
    password: 'Register-Test#2026', confirmPassword: 'Register-Test#2026' })
  globalThis.fetch = async (_, options) => {
    if (options.headers.Authorization) return new Response(JSON.stringify({
      code: 'UNAUTHENTICATED', message: '旧凭证无效',
    }), { status: 401 })
    return new Response(JSON.stringify({ id: 4, username: 'new_user', displayName: '新用户' }), { status: 201 })
  }
  assert.equal((await state.submit())?.username, 'new_user')
  assert.equal(localStorage.getItem('csp.token'), 'expired-session')
})
