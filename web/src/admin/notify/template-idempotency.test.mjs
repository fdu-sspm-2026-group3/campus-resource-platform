import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, mount, nextTick } from '../operations/test-harness.mjs'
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
