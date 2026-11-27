import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, mount, nextTick } from '../../web/src/admin/operations/test-harness.mjs'
let server
const savedFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
})
afterEach(() => { globalThis.fetch = savedFetch })
after(async () => {
  await server.close()
  if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
  else delete globalThis.localStorage
})
test('req_d_018_registration_reports_all_fields_and_live_password_progress', async () => {
  const { useRegistration } = await server.ssrLoadModule('/src/shared/auth/registration.ts')
  const state = useRegistration()
  let requests = 0
  globalThis.fetch = async () => { requests++; throw new Error('invalid form cannot send') }
  state.form.password = '12345678'
  state.form.confirmPassword = 'mismatch'
  assert.match(state.passwordHint.value, /还差4/)
  await state.submit()
  assert.deepEqual(Object.keys(state.fieldErrors.value).sort(), ['confirmPassword', 'displayName', 'password', 'username'])
  Object.assign(state.form, { username: 'valid_user', displayName: '用户', password: 'abcdefghijkl', confirmPassword: 'abcdefghijkl' })
  assert.equal(Object.keys(state.fieldErrors.value).length, 0)
  assert.match(state.passwordHint.value, /满足长度/)
  assert.equal(requests, 0)
})
test('req_d_018_real_registration_inputs_keep_long_paste_and_expose_field_links', async () => {
  const Page = (await server.ssrLoadModule('/src/shared/auth/Register.vue')).default
  const view = mount(Page, resolve('web/src/shared/auth/Register.vue'))
  try {
    const passwords = view.all('input').filter(n => n.props.autocomplete === 'new-password')
    assert.equal(passwords.length, 2)
    for (const input of passwords) assert.equal(input.props.maxlength, undefined)
    const form = view.find('form')
    await form.props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.ok(view.text().includes('请检查以下内容'))
    assert.ok(view.all('a').some(n => n.props.href === '#register-password'))
  } finally { view.app.unmount() }
})
const own = (name = '原昵称', version = 0) => ({
  id: 2, username: 'fixture', displayName: name, departmentId: null, departmentName: null,
  departmentStatus: 'UNASSIGNED', phone: '13800138000', email: null, avatar: null,
  contactsVerified: false, version, updatedAt: null,
  preferences: { defaultWorkspace: 'personal', preferredRoomId: null, powerSocketType: '', favoriteRoomIds: [] },
})
test('req_d_019_profile_save_retry_keeps_intent_then_refreshes_current_name', async () => {
  const { useOwnProfile } = await server.ssrLoadModule('/src/shared/account/profile.ts')
  const state = useOwnProfile()
  const keys = []
  globalThis.fetch = async (path, options) => {
    if (options.method === 'PUT') {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw new Error('lost reply')
      assert.equal(JSON.parse(options.body).expectedVersion, 0)
      return json(own('新昵称', 1))
    }
    if (String(path).endsWith('/me')) return json({
      id: 2, username: 'fixture', displayName: '新昵称', departmentId: null, permissions: ['SEAT_BOOK'], roles: ['STUDENT'],
    })
    return json(own())
  }
  await state.load()
  state.form.displayName = '新昵称'
  assert.equal(state.dirty.value, true)
  assert.equal(await state.save(), false)
  assert.equal(state.form.displayName, '新昵称')
  assert.equal(await state.save(), true)
  assert.equal(new Set(keys).size, 1)
  assert.equal(state.dirty.value, false)
  assert.equal(state.current.value.version, 1)
  state.form.displayName = '未保存'
  state.cancel()
  assert.equal(state.form.displayName, '新昵称')
  state.dispose()
})
test('req_d_019_profile_discards_old_login_responses_and_private_form', async () => {
  const { useOwnProfile } = await server.ssrLoadModule('/src/shared/account/profile.ts')
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  identitySession.profile.value = { id: 2 }
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const state = useOwnProfile(), pending = state.load()
  identitySession.profile.value = { id: 99 }
  release(json(own('旧账号隐私')))
  await pending; await nextTick()
  assert.equal(state.current.value, null)
  assert.equal(state.form.phone, '')
  assert.equal(state.form.displayName, '')
  state.dispose()
  identitySession.profile.value = null
})
