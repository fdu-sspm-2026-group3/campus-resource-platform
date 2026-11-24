import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'

const require = createRequire(resolve('web/package.json'))
const { createSSRApp } = require('vue')
const { renderToString } = require('@vue/server-renderer')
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
const render = (permissions, roles, extra = {}) =>
  renderToString(createSSRApp(Page, { profile: { ...profile(permissions, roles), ...extra } }))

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
