import { test, before, after, beforeEach, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
import { readFile } from 'node:fs/promises'
import { createServer as createHttpServer } from 'node:http'

const require = createRequire(resolve('web/package.json'))
const Vue = require('vue')
const { createSSRApp, createRenderer, h, ref, nextTick } = Vue
const { renderToString } = require('@vue/server-renderer')
const { parse, compileScript, compileTemplate } = require('@vue/compiler-sfc')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, Panel, RuntimePanel
before(async () => {
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  Panel = (await server.ssrLoadModule('/src/admin/identity/ConfigPanel.vue')).default
  const { descriptor } = parse(await readFile('web/src/admin/identity/ConfigPanel.vue', 'utf8'))
  const script = compileScript(descriptor, { id: 'config-ui-test' })
  const template = compileTemplate({ source: descriptor.template.content, filename: 'ConfigPanel.vue',
    id: 'config-ui-test', compilerOptions: { bindingMetadata: script.bindings } })
  assert.deepEqual(template.errors, [])
  const renderCode = template.code.replace(/import \{([\s\S]*?)\} from "vue"/g, (_, names) =>
    'const {' + names.replace(/(\w+) as (\w+)/g, '$1: $2') + '} = Vue')
    .replace('export function render', 'function render')
  RuntimePanel = { ...Panel, render: new Function('Vue', renderCode + '; return render')(Vue) }
})
after(async () => { await server?.close() })
const originalFetch = globalThis.fetch
const storageDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const documentDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'Document')
const shadowDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'ShadowRoot')
let calls
beforeEach(() => {
  calls = []
  Object.defineProperty(globalThis, 'Document', { configurable: true, value: class Document {} })
  Object.defineProperty(globalThis, 'ShadowRoot', { configurable: true, value: class ShadowRoot {} })
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: () => 'synthetic-config-ui-token',
  } })
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(201, config('73', 120))
  }
})
afterEach(() => {
  globalThis.fetch = originalFetch
  if (storageDescriptor) Object.defineProperty(globalThis, 'localStorage', storageDescriptor)
  else delete globalThis.localStorage
  if (documentDescriptor) Object.defineProperty(globalThis, 'Document', documentDescriptor)
  else delete globalThis.Document
  if (shadowDescriptor) Object.defineProperty(globalThis, 'ShadowRoot', shadowDescriptor)
  else delete globalThis.ShadowRoot
})
const configKey = room => ['m2', 'room', room, 'max-booking-minutes'].join('.')
const config = (room, minutes) => ({
  key: configKey(room), value: minutes, version: 1,
  updatedAt: '2026-11-25T12:00:00Z', updatedBy: 3,
})
const response = (status, body) => new Response(JSON.stringify(body), {
  status, headers: { 'Content-Type': 'application/json' },
})
const model = async (permissions = ref(['SYSTEM_CONFIG_WRITE'])) => {
  const { useConfigInitialize } = await server.ssrLoadModule('/src/admin/identity/config-initialize.ts')
  const result = useConfigInitialize(() => permissions.value)
  result.roomId.value = '73'
  result.minutes.value = '120'
  return result
}
const renderer = createRenderer({
  createElement: type => ({
    type, props: {}, children: [], listeners: {}, value: '',
    addEventListener(event, handler) { this.listeners[event] = handler },
    getRootNode() { return {} },
  }),
  createText: text => ({ text }), createComment: text => ({ text, comment: true }),
  setText: (node, text) => { node.text = text },
  setElementText: (node, text) => { node.children = [{ text }] },
  parentNode: node => node.parent, nextSibling: node => {
    const siblings = node.parent?.children ?? []
    return siblings[siblings.indexOf(node) + 1] ?? null
  },
  insert: (node, parent, anchor) => {
    if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1)
    node.parent = parent
    const index = anchor ? parent.children.indexOf(anchor) : -1
    parent.children.splice(index < 0 ? parent.children.length : index, 0, node)
  },
  remove: node => { node.parent?.children.splice(node.parent.children.indexOf(node), 1) },
  patchProp: (node, key, previous, value) => { node.props[key] = value },
})
const nodes = node => [node, ...(node.children ?? []).flatMap(nodes)]
const text = node => node.comment ? '' : node.text ?? (node.children ?? []).map(text).join('')
const mount = async () => {
  const permissions = ref(['SYSTEM_CONFIG_WRITE'])
  const root = { children: [] }
  const app = renderer.createApp({ render: () => h(RuntimePanel, { permissions: permissions.value }) })
  app.provide(Vue.ssrContextKey, { modules: new Set() })
  app.mount(root)
  await new Promise(resolve => setImmediate(resolve))
  await nextTick()
  return { app, root, permissions }
}
const fillInitialization = root => {
  const form = nodes(root).find(node => node.type === 'form' && text(node).includes('为新教室启用预约'))
  assert.ok(form, '真实组件缺少初始化表单')
  const inputs = nodes(form).filter(node => node.type === 'input')
  assert.equal(inputs.length, 2)
  inputs[0].value = '73'
  inputs[0].listeners.input({ target: inputs[0] })
  inputs[1].value = '120'
  inputs[1].listeners.input({ target: inputs[1] })
  return form
}

test('req_d_005_real_vue_exposes_room_duration_initialization_for_current_permission', async () => {
  const html = await renderToString(createSSRApp(Panel, { permissions: ['SYSTEM_CONFIG_WRITE'] }))
  assert.ok(html.includes('为新教室启用预约'), '系统配置缺少教室初始化操作')
  assert.ok(html.includes('教室 ID'), '必须输入从空间管理取得的实际教室')
  assert.ok(html.includes('最长预约时间（分钟）'))
  assert.ok(html.includes('已有配置不会覆盖'))
})
test('req_d_005_real_vue_hides_all_config_writes_without_current_permission', async () => {
  const html = await renderToString(createSSRApp(Panel, { permissions: [] }))
  assert.ok(html.includes('当前账号没有系统配置修改权限'))
  assert.ok(!html.includes('为新教室启用预约'))
  assert.ok(!html.includes('保存配置'))
})
test('req_d_005_real_vue_defaults_to_denied_when_permission_prop_is_missing', async () => {
  const html = await renderToString(createSSRApp(Panel))
  assert.ok(html.includes('当前账号没有系统配置修改权限'))
  assert.ok(!html.includes('为新教室启用预约'))
})

test('req_d_005_model_posts_the_exact_initialization_contract_through_real_fetch', async () => {
  const form = await model()
  assert.deepEqual(await form.submit(), config('73', 120))
  assert.equal(calls.length, 1)
  assert.equal(calls[0].path, '/api/d/identity/v1/configs/' + configKey('73') + ':initialize')
  assert.equal(calls[0].method, 'POST')
  assert.deepEqual(JSON.parse(calls[0].body), { value: 120 })
  assert.match(calls[0].headers['Idempotency-Key'], /^[0-9a-f-]{36}$/i)
  assert.equal(calls[0].headers.Authorization, 'Bearer synthetic-config-ui-token')
  assert.ok(calls[0].headers['X-Request-Id'])
  assert.ok(form.note.value.includes('73'))
  assert.ok(form.note.value.includes('120'))
  assert.ok(form.note.value.includes('分钟'))
  assert.match(form.note.value, /审批链.*开放时间/)
})

test('req_d_005_network_response_loss_retries_the_original_intent_key', async () => {
  const form = await model()
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    if (calls.length === 1) throw new TypeError('lost response')
    return response(201, config('73', 120))
  }
  assert.equal(await form.submit(), null)
  assert.equal(form.roomId.value, '73')
  assert.equal(form.minutes.value, '120')
  assert.match(form.error.value, /重试/)
  assert.deepEqual(await form.submit(), config('73', 120))
  assert.equal(calls.length, 2)
  assert.equal(calls[0].headers['Idempotency-Key'], calls[1].headers['Idempotency-Key'])
  assert.equal(calls[0].body, calls[1].body)
})

test('req_d_005_changed_room_or_duration_uses_a_new_intent_after_failure', async () => {
  const form = await model()
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    throw new TypeError('offline')
  }
  await form.submit()
  form.minutes.value = '180'
  await form.submit()
  form.roomId.value = '74'
  await form.submit()
  assert.equal(calls.length, 3)
  assert.equal(new Set(calls.map(call => call.headers['Idempotency-Key'])).size, 3)
  assert.deepEqual(calls.map(call => JSON.parse(call.body).value), [120, 180, 180])
  assert.ok(calls[2].path.includes(configKey('74')))
})

test('req_d_005_existing_configuration_conflict_never_falls_back_to_put', async () => {
  const form = await model()
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(409, { code: 'CONFLICT', message: 'Configuration already exists',
      traceId: 'b3f1c2a4-0000-4000-8000-000000000003', details: {} })
  }
  assert.equal(await form.submit(), null)
  assert.match(form.error.value, /已有配置.*修改/)
  assert.match(form.error.value, /b3f1c2a4-0000-4000-8000-000000000003/)
  assert.equal(form.note.value, '')
  assert.equal(form.roomId.value, '73')
  assert.equal(form.minutes.value, '120')
  await form.submit()
  assert.equal(calls.length, 2)
  assert.ok(calls.every(call => call.method === 'POST'))
  assert.equal(calls[0].headers['Idempotency-Key'], calls[1].headers['Idempotency-Key'])
})

test('req_d_005_live_permission_loss_blocks_submissions_even_with_retained_inputs', async () => {
  const permissions = ref(['SYSTEM_CONFIG_WRITE'])
  const form = await model(permissions)
  assert.equal(form.allowed.value, true)
  permissions.value = []
  assert.equal(form.allowed.value, false)
  assert.equal(await form.submit(), null)
  assert.match(form.error.value, /权限/)
  assert.equal(calls.length, 0)
  permissions.value = ['SYSTEM_CONFIG_WRITE']
  assert.deepEqual(await form.submit(), config('73', 120))
  assert.equal(calls.length, 1)
})

test('req_d_005_permission_is_checked_again_before_queued_fetch', async () => {
  const permissions = ref(['SYSTEM_CONFIG_WRITE'])
  const form = await model(permissions)
  const pending = form.submit()
  permissions.value = []
  assert.equal(await pending, null)
  assert.equal(calls.length, 0)
  assert.match(form.error.value, /权限/)
})

test('req_d_005_invalid_room_ids_never_send_an_initialization_request', async () => {
  const form = await model()
  for (const invalid of ['', '0', '-1', '01', '1.5', '1e3', '73/other', '9223372036854775808']) {
    form.roomId.value = invalid
    assert.equal(await form.submit(), null, invalid)
    assert.match(form.error.value, /教室 ID/)
  }
  assert.equal(calls.length, 0)
})

test('req_d_005_invalid_minutes_never_send_a_request', async () => {
  const form = await model()
  for (const invalid of ['', '0', '59', '-60', '60.5', 'NaN', '1e2', '2147483648']) {
    form.minutes.value = invalid
    assert.equal(await form.submit(), null, invalid)
    assert.ok(form.error.value.includes('60'))
    assert.ok(form.error.value.includes('2147483647'))
  }
  assert.equal(calls.length, 0)
})

test('req_d_005_int64_room_and_both_integer_minute_boundaries_are_preserved', async () => {
  const form = await model()
  form.roomId.value = '9223372036854775807'
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(201, config(form.roomId.value, JSON.parse(options.body).value))
  }
  for (const minutes of ['60', '2147483647']) {
    form.minutes.value = minutes
    assert.equal((await form.submit()).value, Number(minutes))
  }
  assert.equal(calls.length, 2)
  assert.ok(calls.every(call => call.path.includes(configKey('9223372036854775807'))))
  assert.deepEqual(calls.map(call => JSON.parse(call.body).value), [60, 2147483647])
})

test('req_d_005_pending_initialization_sends_only_one_fetch_and_releases_busy', async () => {
  const form = await model()
  let release
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return new Promise(resolve => { release = resolve })
  }
  const pending = form.submit()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(form.busy.value, true)
  assert.equal(await form.submit(), null)
  assert.equal(calls.length, 1)
  release(response(201, config('73', 120)))
  assert.deepEqual(await pending, config('73', 120))
  assert.equal(form.busy.value, false)
})

test('req_d_005_server_revocation_or_missing_permission_is_never_shown_as_success', async () => {
  const form = await model()
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(403, { code: 'FORBIDDEN_MISSING_PERMISSION', message: 'Current permission denied',
      traceId: 'b3f1c2a4-0000-4000-8000-000000000001', details: {} })
  }
  assert.equal(await form.submit(), null)
  assert.equal(form.note.value, '')
  assert.match(form.error.value, /权限/)
  assert.match(form.error.value, /b3f1c2a4-0000-4000-8000-000000000001/)
  assert.equal(calls.length, 1)
})

test('req_d_005_real_vue_submit_retries_then_refreshes_existing_configuration_list', async () => {
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    const posts = calls.filter(call => call.method === 'POST')
    if (options.method === 'GET') return response(200, { items: posts.length >= 2 ? [config('73', 120)] : [] })
    if (posts.length === 1) throw new TypeError('response lost')
    return response(201, config('73', 120))
  }
  const mounted = await mount()
  try {
    const form = fillInitialization(mounted.root)
    await form.props.onSubmit({ preventDefault() {} })
    await nextTick()
    assert.match(text(mounted.root), /重试/)
    await form.props.onSubmit({ preventDefault() {} })
    await nextTick()
    const posts = calls.filter(call => call.method === 'POST')
    assert.equal(posts.length, 2)
    assert.deepEqual(JSON.parse(posts[0].body), { value: 120 })
    assert.equal(posts[0].headers['Idempotency-Key'], posts[1].headers['Idempotency-Key'])
    const row = nodes(mounted.root).find(node => node.type === 'tr' && text(node).includes(configKey('73')))
    assert.ok(row, '成功后必须查询列表并展示初始化配置')
    assert.ok(text(row).includes('120'))
  } finally { mounted.app.unmount() }
})

test('req_d_005_real_vue_permission_update_hides_form_and_rejects_retained_submit_handler', async () => {
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(200, { items: [] })
  }
  const mounted = await mount()
  try {
    const form = fillInitialization(mounted.root)
    mounted.permissions.value = []
    await nextTick()
    assert.ok(!text(mounted.root).includes('为新教室启用预约'))
    assert.ok(text(mounted.root).includes('当前账号没有系统配置修改权限'))
    await form.props.onSubmit({ preventDefault() {} })
    assert.equal(calls.filter(call => call.method === 'POST').length, 0)
  } finally { mounted.app.unmount() }
})

test('req_d_005_real_vue_legacy_edit_still_updates_only_existing_configuration', async () => {
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    if (options.method === 'GET') return response(200, { items: [config('73', 120)] })
    return response(200, { ...config('73', 180), version: 2 })
  }
  const mounted = await mount()
  try {
    const edit = nodes(mounted.root).find(node => node.type === 'button' && text(node) === '修改')
    assert.ok(edit)
    edit.props.onClick()
    await nextTick()
    const form = nodes(mounted.root).find(node => node.type === 'form' && text(node).includes('保存配置'))
    const input = nodes(form).find(node => node.type === 'textarea')
    input.value = '180'
    input.listeners.input({ target: input })
    await form.props.onSubmit({ preventDefault() {} })
    const writes = calls.filter(call => call.method !== 'GET')
    assert.equal(writes.length, 1)
    assert.equal(writes[0].method, 'PUT')
    assert.equal(writes[0].path, '/api/d/identity/v1/configs/' + configKey('73'))
    assert.deepEqual(JSON.parse(writes[0].body), { value: 180 })
    assert.ok(writes[0].headers['Idempotency-Key'])
  } finally { mounted.app.unmount() }
})

test('req_d_005_real_vue_legacy_save_is_blocked_after_current_permission_loss', async () => {
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(200, { items: [config('73', 120)] })
  }
  const mounted = await mount()
  try {
    const edit = nodes(mounted.root).find(node => node.type === 'button' && text(node) === '修改')
    edit.props.onClick()
    await nextTick()
    const form = nodes(mounted.root).find(node => node.type === 'form' && text(node).includes('保存配置'))
    mounted.permissions.value = []
    await nextTick()
    assert.ok(!text(mounted.root).includes('保存配置'))
    await form.props.onSubmit({ preventDefault() {} })
    assert.equal(calls.filter(call => call.method !== 'GET').length, 0)
  } finally { mounted.app.unmount() }
})

test('req_d_005_different_body_receipt_conflict_keeps_its_distinct_contract_error', async () => {
  const form = await model()
  globalThis.fetch = async (path, options) => {
    calls.push({ path, ...options })
    return response(409, { code: 'IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY',
      message: '幂等键已用于不同请求', traceId: 'b3f1c2a4-0000-4000-8000-000000000002', details: {} })
  }
  assert.equal(await form.submit(), null)
  assert.match(form.error.value, /幂等键已用于不同请求/)
  assert.ok(!form.error.value.includes('该教室已有配置'))
  assert.equal(form.note.value, '')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].method, 'POST')
})

test('req_d_005_native_fetch_socket_response_loss_replays_the_same_initialization', async () => {
  const requests = []
  const listener = createHttpServer(async (request, reply) => {
    let body = ''
    for await (const chunk of request) body += chunk
    requests.push({ path: request.url, method: request.method, headers: request.headers, body })
    if (requests.length === 1) { request.socket.destroy(); return }
    reply.writeHead(201, { 'Content-Type': 'application/json', ETag: '"1"' })
    reply.end(JSON.stringify(config('73', 120)))
  })
  await new Promise(resolve => listener.listen(0, '127.0.1', resolve))
  const origin = 'http://127.0.1:' + listener.address().port
  globalThis.fetch = (path, options) => originalFetch(origin + path, options)
  try {
    const form = await model()
    assert.equal(await form.submit(), null)
    assert.match(form.error.value, /重试/)
    assert.deepEqual(await form.submit(), config('73', 120))
    assert.equal(requests.length, 2)
    const [first, replay] = requests
    assert.equal(first.path, '/api/d/identity/v1/configs/' + configKey('73') + ':initialize')
    assert.equal(first.method, 'POST')
    assert.deepEqual(JSON.parse(first.body), { value: 120 })
    assert.equal(first.headers.authorization, 'Bearer synthetic-config-ui-token')
    assert.ok(first.headers['x-request-id'])
    assert.match(first.headers['idempotency-key'], /^[0-9a-f-]{36}$/i)
    assert.equal(replay.headers['idempotency-key'], first.headers['idempotency-key'])
    assert.equal(replay.path, first.path)
    assert.equal(replay.body, first.body)
  } finally {
    listener.closeAllConnections()
    await new Promise(resolve => listener.close(resolve))
  }
})
