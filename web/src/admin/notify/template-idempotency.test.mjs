import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { dirname, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'
import { createServer, json, mount, nextTick, require } from '../operations/test-harness.mjs'
let server
const originalFetch = globalThis.fetch
const originalStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const template = { code: 'TEST_TEMPLATE', name: '通知', subject: '${x}', body: '${x}',
  variables: ['x'], enabled: true, createdAt: '2026-11-26T00:00:00Z', updatedAt: '2026-11-26T00:00:00Z' }
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
})
afterEach(() => { globalThis.fetch = originalFetch })
after(async () => {
  await server?.close()
  if (originalStorage) Object.defineProperty(globalThis, 'localStorage', originalStorage)
  else delete globalThis.localStorage
})
async function view() {
  const Page = (await server.ssrLoadModule('/src/admin/notify/TemplatePanel.vue')).default
  const v = mount(Page, 'web/src/admin/notify/TemplatePanel.vue')
  await nextTick(); await new Promise(resolve => setImmediate(resolve)); await nextTick()
  return v
}
function field(v, key, value) {
  const node = key === 'body' ? v.all('textarea')[0] : v.all('input')[
    { code: 0, name: 1, subject: 2, variables: 3 }[key]]
  assert.ok(node, key)
  node.props['onUpdate:modelValue'](value)
}
async function submit(v) {
  await nextTick()
  await v.find('form').props.onSubmit({ preventDefault() {} })
  await nextTick()
}
function capture(writes, fail = true) {
  globalThis.fetch = async (path, options = {}) => {
    if (!options.method || options.method === 'GET') return json([template])
    writes.push({ method: options.method, key: options.headers['Idempotency-Key'], body: JSON.parse(options.body) })
    if (fail) throw new Error('response lost')
    return json({ ...template, ...JSON.parse(options.body) }, options.method === 'POST' ? 201 : 200)
  }
}
test('req_d_014_actual_vue_create_retry_keeps_key_changed_body_starts_new_intent', async () => {
  const writes = []; capture(writes)
  const v = await view()
  try {
    field(v, 'code', 'NEW_TEMPLATE'); field(v, 'name', 'first')
    field(v, 'subject', '${x}'); field(v, 'body', '${x}'); field(v, 'variables', 'x')
    await submit(v); assert.ok(v.text().includes('NETWORK_ERROR'))
    await submit(v)
    assert.equal(writes[0].key, writes[1].key)
    assert.deepEqual(writes[0].body, writes[1].body)
    field(v, 'name', 'changed'); await submit(v)
    assert.notEqual(writes[2].key, writes[1].key)
    assert.equal(writes[2].body.name, 'changed')
    await submit(v); assert.equal(writes[3].key, writes[2].key)
    await v.find('button', '新建模板').props.onClick(); await nextTick()
    field(v, 'code', 'NEW_TEMPLATE'); field(v, 'name', 'changed')
    field(v, 'subject', '${x}'); field(v, 'body', '${x}'); field(v, 'variables', 'x')
    await submit(v); assert.notEqual(writes[4].key, writes[3].key)
  } finally { v.app.unmount() }
})
test('req_d_014_actual_vue_edit_retry_and_success_have_stable_distinct_intents', async () => {
  const writes = []; capture(writes)
  const v = await view()
  try {
    await v.find('button', '编辑').props.onClick(); await nextTick()
    field(v, 'name', 'edited'); await submit(v); await submit(v)
    assert.equal(writes[0].method, 'PUT'); assert.equal(writes[0].key, writes[1].key)
    field(v, 'body', 'new ${x}'); await submit(v)
    assert.notEqual(writes[2].key, writes[1].key)
    capture(writes, false); await submit(v)
    assert.equal(writes[3].key, writes[2].key)
    assert.ok(v.text().includes('已更新'))
    await submit(v); assert.notEqual(writes[4].key, writes[3].key)
    assert.equal(writes.length, 5)
  } finally { v.app.unmount() }
})
test('req_d_016_notification_lookup_uses_the_exact_key_from_business_navigation', async () => {
  const Page = (await server.ssrLoadModule('/src/admin/notify/MessagePanel.vue')).default
  const { createRouter, createMemoryHistory } = await import(
    pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/admin/notify', component: Page },
  ] })
  await router.push('/admin/notify?bizKey=m1%3Areservation%3A23%3Amaintenance-cancelled')
  const calls = []
  globalThis.fetch = async path => { calls.push(new URL(path, 'http://fixture')); return json({ items: [], total: 0 }) }
  const v = mount(Page, 'web/src/admin/notify/MessagePanel.vue', app => app.use(router))
  try {
    await nextTick()
    assert.equal(calls.length, 1)
    assert.equal(calls[0].searchParams.get('bizKey'), 'm1:reservation:23:maintenance-cancelled')
    assert.equal(v.find('input').value, 'm1:reservation:23:maintenance-cancelled')
    await router.push('/admin/notify?bizKey=M3_NOTIFY%3A42%3Adispatched')
    await new Promise(resolve => setImmediate(resolve)); await nextTick()
    assert.equal(calls.at(-1).searchParams.get('bizKey'), 'M3_NOTIFY:42:dispatched')
    assert.ok(v.text().includes('没有匹配的通知记录'))
    await router.push('/admin/notify?businessKind=ticket&businessId=42')
    await new Promise(resolve => setImmediate(resolve)); await nextTick()
    assert.equal(calls.at(-1).searchParams.get('businessKind'), 'ticket')
    assert.equal(calls.at(-1).searchParams.get('businessId'), '42')
    assert.equal(calls.at(-1).searchParams.has('bizKey'), false)
    assert.ok(v.text().includes('工单 #42'))
  } finally { v.app.unmount() }
})
