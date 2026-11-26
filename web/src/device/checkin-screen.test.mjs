import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, mount, nextTick } from '../admin/operations/test-harness.mjs'
let server
const savedFetch = globalThis.fetch, savedStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const secret = 'a'.repeat(64)
const day = { roomId: 7, date: '2026-11-25', code: 'abcdef123456', expiresAt: '2026-11-25T16:00:00Z' }
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem() { throw new Error('device must not read JWT') }, setItem() { throw new Error('device must not persist') },
  } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
})
afterEach(() => { globalThis.fetch = savedFetch })
after(async () => { await server?.close(); if (savedStorage) Object.defineProperty(globalThis, 'localStorage', savedStorage); else delete globalThis.localStorage })
async function state() {
  const { useCheckinScreen } = await server.ssrLoadModule('/src/device/model.ts')
  const clock = { time: Date.parse('2026-11-25T15:59:59Z'), timers: new Map(), next: 0 }
  const model = useCheckinScreen({ now: () => clock.time,
    setTimer: (fn, delay) => { const id = ++clock.next; clock.timers.set(id, { fn, delay }); return id },
    clearTimer: id => clock.timers.delete(id) })
  model.room.value = '7'; model.bearerInput.value = secret
  return { model, clock }
}
test('req_m1_005_device_transport_is_bearer_only_no_JWT_URL_cache_credentials_or_redirect', async () => {
  const { model } = await state(), calls = []
  globalThis.fetch = async (url, options) => { calls.push({ url, options }); return json(day) }
  await model.connect()
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url, '/api/m1/v1/rooms/7/checkin-code')
  assert.equal(calls[0].options.headers.Authorization, 'Bearer ' + secret)
  assert.equal(calls[0].options.credentials, 'omit')
  assert.equal(calls[0].options.redirect, 'error')
  assert.equal(calls[0].options.cache, 'no-store')
  assert.equal(calls[0].options.referrerPolicy, 'no-referrer')
  assert.equal(model.bearerInput.value, '')
  assert.equal(model.code.value.code, day.code)
  model.dispose()
})
test('req_m1_005_expiry_hides_old_code_before_rotation_and_clock_wakeup', async () => {
  const { model, clock } = await state()
  globalThis.fetch = async () => json(day)
  await model.connect()
  assert.ok([...clock.timers.values()].some(timer => timer.delay <= 1000))
  clock.time = Date.parse(day.expiresAt)
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const rotating = model.refresh()
  assert.equal(model.code.value, null)
  release(json({ ...day, date: '2026-11-26', code: '123456abcdef', expiresAt: '2026-11-26T16:00:00Z' }))
  await rotating
  assert.equal(model.code.value.date, '2026-11-26')
  model.dispose(); assert.equal(clock.timers.size, 0)
})
test('req_m1_005_inflight_refresh_crossing_midnight_cannot_keep_expired_code_visible', async () => {
  const { model, clock } = await state()
  globalThis.fetch = async () => json(day)
  await model.connect()
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const pending = model.refresh()
  clock.time = Date.parse(day.expiresAt)
  for (const [id, timer] of [...clock.timers]) {
    if (timer.delay <= 1000) { clock.timers.delete(id); timer.fn() }
  }
  assert.equal(model.code.value, null)
  release(json(day)); await pending
  assert.equal(model.code.value, null)
  model.dispose()
})
test('req_m1_005_mismatched_room_date_code_and_expiry_never_displayed', async () => {
  for (const change of [{ roomId: 8 }, { date: '2026-11-24' }, { code: 'unsafe' },
    { expiresAt: '2026-11-25T17:00:00Z' }, { expiresAt: '2026-11-25T15:00:00Z' }]) {
    const { model } = await state()
    globalThis.fetch = async () => json({ ...day, ...change })
    await model.connect()
    assert.equal(model.code.value, null); assert.ok(model.error.value)
    model.dispose()
  }
})
test('req_m1_005_room_change_and_disposal_ignore_pending_reply_and_forbidden_discards_secret', async () => {
  const { model } = await state()
  let release, requests = 0
  globalThis.fetch = () => { requests++; return new Promise(resolve => { release = resolve }) }
  const pending = model.connect()
  model.room.value = '8'
  release(json(day)); await pending
  assert.equal(model.code.value, null); assert.equal(model.active.value, false)
  await model.refresh(); assert.equal(requests, 1)
  model.room.value = '7'; model.bearerInput.value = secret
  globalThis.fetch = async () => json({ message: secret, details: { token: secret } }, 403)
  await model.connect()
  assert.equal(model.active.value, false)
  assert.ok(!model.error.value.includes(secret))
  assert.equal(model.bearerInput.value, '')
  model.dispose()
})
test('req_m1_005_real_vue_password_form_is_one_time_and_manual_no_url_input', async () => {
  const Page = (await server.ssrLoadModule('/src/device/CheckinScreen.vue')).default
  const savedDocument = globalThis.document, savedWindow = globalThis.window
  globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: 'visible' }
  globalThis.window = { addEventListener() {}, removeEventListener() {} }
  const view = mount(Page, 'web/src/device/CheckinScreen.vue')
  const calls = []
  globalThis.fetch = async (url, options) => { calls.push({ url, options }); return json(day) }
  try {
    const inputs = view.all('input')
    assert.equal(inputs[1].props.type, 'password'); assert.equal(inputs[1].props.autocomplete, 'off')
    inputs[0].props['onUpdate:modelValue']('7'); inputs[1].props['onUpdate:modelValue'](secret)
    await nextTick()
    await view.find('form').props.onSubmit({ preventDefault() {} }); await nextTick()
    assert.equal(calls.length, 1); assert.equal(inputs[1].value, '')
    assert.ok(!view.text().includes(secret))
    assert.ok(view.text().includes('签到日码屏幕'))
  } finally { view.app.unmount(); globalThis.document = savedDocument; globalThis.window = savedWindow }
})
