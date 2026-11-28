import { test, before, after, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, session
const originalFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const json = (body, status = 200) => new Response(JSON.stringify(body), { status })
const profile = id => ({ id, displayName: '测试学生', username: 'test', permissions: [], roles: [] })
const item = { messageId: 'ntf_1', subject: '预约提醒', body: '请准时签到', channel: 'LOG', status: 'SENT', createdAt: '2026-11-25T01:00:00Z' }
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true,
    value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => {
  await server?.close()
  if (storage) Object.defineProperty(globalThis, 'localStorage', storage)
  else delete globalThis.localStorage
})
const state = async () => {
  session.profile.value = profile(12)
  return (await server.ssrLoadModule('/src/student/notifications/model.ts')).useNotifications()
}
test('req_d_013_real_vue_exposes_inbox_unread_and_preference_controls', async () => {
  session.profile.value = profile(12)
  const Page = (await server.ssrLoadModule('/src/student/notifications/Index.vue')).default
  const html = await renderToString(createSSRApp(Page))
  for (const text of ['我的通知', '只看未读', '渠道偏好', '刷新通知']) assert.ok(html.includes(text))
})
test('req_d_013_owned_load_uses_inbox_and_failure_clears_old_content', async () => {
  const model = await state()
  const paths = []
  globalThis.fetch = async path => { paths.push(path); return path.includes('/preferences')
    ? json({ channels: ['LOG'] }) : json({ items: [item], total: 1, unreadCount: 1 }) }
  await model.load()
  assert.equal(model.items.value[0].subject, item.subject)
  assert.ok(paths.some(p => p.includes('/inbox?')))
  assert.ok(paths.every(p => !p.includes('recipientUserId')))
  globalThis.fetch = async () => json({ code: 'IDENTITY_UNAVAILABLE', message: '身份服务暂不可用' }, 503)
  await model.load()
  assert.deepEqual(model.items.value, [])
  assert.ok(model.error.value.includes('身份服务暂不可用'))
})
test('req_d_013_mark_read_double_click_and_unknown_result_keep_same_key', async () => {
  const model = await state()
  model.items.value = [item]
  model.unreadCount.value = 1
  let release, writes = []
  globalThis.fetch = async (path, options) => {
    writes.push(options.headers['Idempotency-Key'])
    if (writes.length === 1) return new Promise(resolve => { release = resolve })
    return json({ messageId: item.messageId, readAt: '2026-11-25T02:00:00Z' })
  }
  const a = model.read(item), b = model.read(item)
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(writes.length, 1)
  release(json({ code: 'INTERNAL_ERROR', message: '稍后重试' }, 500))
  await a; await b; await model.read(item)
  assert.equal(new Set(writes).size, 1)
  assert.equal(model.items.value[0].readAt, '2026-11-25T02:00:00Z')
  assert.equal(model.unreadCount.value, 0)
})
test('req_d_013_marking_read_refreshes_global_badge_without_route_change', async () => {
  const model = await state()
  const badge = (await server.ssrLoadModule('/src/shared/notifications/unread.ts')).useUnreadNotifications()
  model.items.value = [item]; model.unreadCount.value = 1
  let read = false
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'PUT') { read = true; return json({ messageId: item.messageId, readAt: '2026-11-25T02:00:00Z' }) }
    return json({ unreadCount: read ? 0 : 1 })
  }
  try {
    await badge.refresh()
    assert.equal(badge.count.value, 1)
    await model.read(item)
    await new Promise(resolve => setTimeout(resolve, 5))
    assert.equal(badge.count.value, 0)
  } finally { badge.dispose() }
})
test('req_d_013_account_switch_discards_pending_list_and_clears_loading', async () => {
  const model = await state()
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const loading = model.load()
  assert.equal(model.loading.value, true)
  session.profile.value = profile(13)
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(model.loading.value, false)
  release(json({ items: [item], total: 1, unreadCount: 1 }))
  await loading
  assert.deepEqual(model.items.value, [])
})
test('req_d_013_preference_retry_preserves_intent_and_changed_order_gets_new_key', async () => {
  const model = await state()
  const writes = []
  globalThis.fetch = async (path, options) => {
    writes.push({ key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) })
    throw new Error('test network')
  }
  model.channels.value = ['EMAIL', 'LOG']
  await model.savePreferences(); await model.savePreferences()
  assert.equal(writes[0].key, writes[1].key)
  model.channels.value = ['LOG', 'EMAIL']
  await model.savePreferences()
  assert.notEqual(writes[1].key, writes[2].key)
  assert.deepEqual(writes[2].body, { channels: ['LOG', 'EMAIL'] })
})
test('req_d_013_refresh_during_read_and_save_never_leaves_controls_busy', async () => {
  const model = await state()
  model.items.value = [item]
  model.channels.value = ['EMAIL', 'LOG']
  let releaseRead, releaseSave
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'PUT' && path.includes('/read')) return new Promise(resolve => { releaseRead = resolve })
    if (options.method === 'PUT') return new Promise(resolve => { releaseSave = resolve })
    return path.includes('/inbox') ? json({ items: [item], total: 1, unreadCount: 1 })
      : path.includes('/preferences') ? json({ channels: ['LOG'] }) : json([])
  }
  const read = model.read(item), save = model.savePreferences()
  await model.load()
  releaseRead(json({ messageId: item.messageId, readAt: '2026-11-25T02:00:00Z' }))
  releaseSave(json({ channels: ['EMAIL', 'LOG'] }))
  await read; await save
  assert.deepEqual(model.reading.value, [])
  assert.equal(model.saving.value, false)
})
test('req_d_017_preference_failure_preserves_loaded_inbox_and_channel_state', async () => {
  const model = await state()
  globalThis.fetch = async path => path.includes('/inbox')
    ? json({ items: [item], total: 1, unreadCount: 1 })
    : path.includes('/preferences')
      ? json({ code: 'UPSTREAM_UNAVAILABLE', message: '偏好暂不可用' }, 503)
      : json([{ channel: 'LOG', enabled: true, priority: 1 }])
  await model.load()
  assert.equal(model.items.value[0]?.messageId, item.messageId)
  assert.equal(model.total.value, 1)
  assert.equal(model.unreadCount.value, 1)
  assert.equal(model.available.value[0]?.channel, 'LOG')
  assert.match(model.preferenceError.value, /偏好暂不可用/)
  assert.equal(model.error.value, '')
})
test('req_d_013_notification_target_maps_only_known_business_routes', async () => {
  const { notificationPath } = await server.ssrLoadModule('/src/shared/api/notifications.ts')
  assert.equal(notificationPath({ kind: 'ticket', id: 19 }), '/student/repair?ticketId=19')
  assert.equal(notificationPath({ kind: 'room-booking', id: 7 }), '/student/room-booking?bookingId=7')
  assert.equal(notificationPath({ kind: 'reservation', id: 2 }), '/student/booking?reservationId=2')
  assert.equal(notificationPath({ kind: 'https://external.test', id: 2 }), null)
  assert.equal(notificationPath({ kind: 'ticket', id: -1 }), null)
})
test('req_d_013_delivery_address_load_is_personal_and_page_explains_opt_in', async () => {
  const model = await state()
  const paths = []
  globalThis.fetch = async path => {
    paths.push(path)
    return path.includes('/delivery-address') ? json({ email: 'owner@example.invalid' })
      : path.includes('/inbox') ? json({ items: [], total: 0, unreadCount: 0 })
        : path.includes('/preferences') ? json({ channels: [] }) : json([])
  }
  await model.load()
  assert.equal(model.deliveryEmail?.value, 'owner@example.invalid')
  assert.ok(paths.includes('/api/d/notify/v1/delivery-address'))
  const Page = (await server.ssrLoadModule('/src/student/notifications/Index.vue')).default
  const html = await renderToString(createSSRApp(Page))
  assert.ok(html.includes('通知接收邮箱'))
  assert.ok(html.includes('未经验证'))
})
test('req_d_013_delivery_address_unknown_result_retry_keeps_key_and_account_switch_discards_late_result', async () => {
  const model = await state()
  assert.equal(typeof model.saveDeliveryAddress, 'function')
  model.deliveryEmail.value = 'owner@example.invalid'
  const writes = []
  globalThis.fetch = async (path, options) => {
    writes.push({ path, key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) })
    throw new Error('response lost')
  }
  await model.saveDeliveryAddress(); await model.saveDeliveryAddress()
  assert.equal(writes[0].key, writes[1].key)
  assert.deepEqual(writes[0].body, { email: 'owner@example.invalid' })
  model.deliveryEmail.value = 'next@example.invalid'
  await model.saveDeliveryAddress()
  assert.notEqual(writes[1].key, writes[2].key)
  let release
  globalThis.fetch = () => new Promise(resolve => { release = resolve })
  const pending = model.saveDeliveryAddress()
  session.profile.value = profile(13)
  release(json({ email: 'next@example.invalid' }))
  await pending
  assert.equal(model.deliveryEmail.value, '')
  assert.equal(model.addressSaving.value, false)
  assert.equal(model.notice.value, '')
})
