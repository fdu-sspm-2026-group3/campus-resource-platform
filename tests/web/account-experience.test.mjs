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
test('req_d_019_account_page_exposes_editable_details_security_and_preferences', async () => {
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  identitySession.profile.value = { id: 2, username: 'fixture', displayName: '原昵称', roles: ['STUDENT'], permissions: ['SEAT_BOOK'] }
  globalThis.fetch = async path => String(path).includes('/consumer/rooms') ? json([]) : json(own())
  const Page = (await server.ssrLoadModule('/src/shared/workspace/Account.vue')).default
  const view = mount(Page, resolve('web/src/shared/workspace/Account.vue'))
  try {
    await new Promise(resolve => setTimeout(resolve, 10)); await nextTick()
    for (const label of ['保存资料', '取消修改', '修改密码', '默认工作台', '常用教室', '插座偏好', '未验证']) assert.ok(view.text().includes(label), label)
    assert.ok(view.all('input').some(node => node.props.autocomplete === 'nickname'))
    assert.ok(!view.all('select').some(node => node.props.name === 'role' || node.props.name === 'departmentId'))
  } finally { view.app.unmount(); identitySession.profile.value = null }
})
test('req_m1_013_calendar_export_escapes_user_text_and_uses_actual_booking_times', async () => {
  const { bookingCalendar } = await server.ssrLoadModule('/src/shared/calendar/booking.ts')
  const calendar = bookingCalendar({ reservationId: 7, roomName: '教室;\n恶意标题', seatNo: 'A,01',
    timeFrom: '2026-11-29T01:00:00Z', timeTo: '2026-11-29T02:00:00Z', status: 'RESERVED' })
  assert.ok(calendar.includes('DTSTART:20261129T010000Z'))
  assert.ok(calendar.includes('教室\\;\\n恶意标题'))
  assert.equal(calendar.split('BEGIN:VEVENT').length, 2)
  assert.throws(() => bookingCalendar({ reservationId: 7, timeFrom: 'invalid', timeTo: 'invalid' }))
})
test('req_m2_003_session_drafts_omit_contacts_and_are_cleared_on_actor_change', async () => {
  const { useSessionDraft } = await server.ssrLoadModule('/src/shared/forms/drafts.ts')
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  const { reactive } = await server.ssrLoadModule('/node_modules/vue/dist/vue.runtime.esm-bundler.js')
  identitySession.profile.value = { id: 2 }
  const form = reactive({ purpose: '社团讨论', contactPhone: '13800138000' })
  const draft = useSessionDraft('fixture', form, ['purpose'])
  form.purpose = '草稿内容'; await nextTick(); draft.dispose()
  const fresh = reactive({ purpose: '', contactPhone: '' })
  const restored = useSessionDraft('fixture', fresh, ['purpose'])
  assert.equal(restored.available.value, true)
  restored.restore()
  assert.equal(fresh.purpose, '草稿内容'); assert.equal(fresh.contactPhone, '')
  assert.equal(restored.dirty.value, true)
  restored.discard()
  assert.equal(restored.dirty.value, false, '提交成功或丢弃后的基线应立刻更新')
  identitySession.profile.value = { id: 99 }
  await nextTick()
  assert.equal(restored.available.value, false)
  restored.dispose(); identitySession.profile.value = null
})
test('req_d_019_avatar_preview_keeps_decoded_image_source_until_user_applies_crop', async () => {
  const Page = (await server.ssrLoadModule('/src/shared/account/AvatarEditor.vue')).default
  const oldImage = globalThis.Image
  const create = URL.createObjectURL, revoke = URL.revokeObjectURL
  const revoked = []
  globalThis.Image = class { src = ''; naturalWidth = 400; naturalHeight = 300; async decode() {} }
  URL.createObjectURL = () => 'blob:synthetic-avatar'
  URL.revokeObjectURL = value => revoked.push(value)
  const view = mount(Page, resolve('web/src/shared/account/AvatarEditor.vue'))
  try {
    await view.find('input').props.onChange({ target: { files: [{ type: 'image/png', size: 1200 }] } })
    await nextTick()
    const preview = view.all('img').find(node => node.props.alt === '待裁剪图片')
    assert.ok(preview)
    assert.ok(!revoked.includes(preview.props.src), '预览仍在使用的URL不可提前释放')
  } finally {
    view.app.unmount(); globalThis.Image = oldImage
    URL.createObjectURL = create; URL.revokeObjectURL = revoke
  }
})
test('req_d_019_favorite_retry_uses_same_write_key_after_lost_response', async () => {
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  const { ownProfileCache } = await server.ssrLoadModule('/src/shared/account/profile.ts')
  const { favoriteRoom } = await server.ssrLoadModule('/src/shared/account/preferences.ts')
  identitySession.profile.value = { id: 2 }
  ownProfileCache.value = own()
  const keys = []
  globalThis.fetch = async (_, options) => {
    keys.push(options.headers['Idempotency-Key'])
    if (keys.length === 1) throw new Error('lost favorite reply')
    return json({ ...own('原昵称', 1), preferences: { ...own().preferences, favoriteRoomIds: [7] } })
  }
  try {
    await assert.rejects(favoriteRoom(7))
    assert.equal(await favoriteRoom(7), true)
    assert.equal(new Set(keys).size, 1)
  } finally { identitySession.profile.value = null; ownProfileCache.value = null }
})
test('req_d_020_late_password_response_cannot_clear_a_different_login', async () => {
  const { identitySession } = await server.ssrLoadModule('/src/shared/auth/session.ts')
  identitySession.profile.value = { id: 2 }
  const Page = (await server.ssrLoadModule('/src/shared/account/PasswordForm.vue')).default
  let release
  globalThis.fetch = async () => new Promise(resolve => { release = resolve })
  const view = mount(Page, resolve('web/src/shared/account/PasswordForm.vue'))
  try {
    const inputs = view.all('input')
    for (const [index, value] of ['Current#2026!', 'NewPassword#2026', 'NewPassword#2026'].entries())
      inputs[index].props['onUpdate:modelValue'](value)
    const pending = view.find('form').props.onSubmit({ preventDefault() {} })
    await new Promise(resolve => setTimeout(resolve, 5))
    identitySession.profile.value = { id: 99, displayName: '新账号' }
    release(json({ changed: true, requiresLogin: true, existingSessionsExpireNormally: true }))
    await pending
    assert.equal(identitySession.profile.value?.id, 99)
  } finally { view.app.unmount(); identitySession.profile.value = null }
})
