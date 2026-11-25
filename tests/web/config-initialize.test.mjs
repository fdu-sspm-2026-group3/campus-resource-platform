import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, Panel
before(async () => {
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  Panel = (await server.ssrLoadModule('/src/admin/identity/ConfigPanel.vue')).default
})
after(async () => { await server?.close() })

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
