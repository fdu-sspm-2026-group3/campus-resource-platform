import { before, after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { createServer, json, profile, mount, nextTick, require } from '../../web/src/admin/operations/test-harness.mjs'
let server, session
const originalFetch = globalThis.fetch
const storage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => 'synthetic-token', setItem() {}, removeItem() {} } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
})
afterEach(() => { globalThis.fetch = originalFetch; session.profile.value = null })
after(async () => { await server?.close(); if (storage) Object.defineProperty(globalThis, 'localStorage', storage); else delete globalThis.localStorage })
const settle = async () => { await new Promise(r => setTimeout(r, 5)); await nextTick() }
test('req_m1_013_home_queries_overlapping_current_bookings_with_both_bounds', async () => {
  session.profile.value = profile(['SEAT_BOOK'])
  const Page = (await server.ssrLoadModule('/src/shared/workspace/Home.vue')).default
  const { defineComponent, h, provide, reactive } = require('vue')
  const { pathToFileURL } = await import('node:url')
  const { dirname } = await import('node:path')
  const router = await import(pathToFileURL(resolve(dirname(require.resolve('vue-router')), 'dist/vue-router.mjs')).href)
  const Host = defineComponent({ setup() {
    provide(router.routeLocationKey, reactive({ query: {} }))
    return {}
  }, render: () => h(Page) })
  const calls = []
  globalThis.fetch = async path => {
    const url = new URL(String(path), 'http://fixture')
    calls.push(url)
    if (!url.searchParams.get('from') || !url.searchParams.get('to'))
      return json({ code: 'INVALID_ARGUMENT', message: '必须成对提供时段' }, 400)
    return json({ items: [{ reservationId: 7, roomName: '当前阅览室', seatNo: 'A01',
      timeFrom: new Date(Date.now() - 3600000).toISOString(), timeTo: new Date(Date.now() + 3600000).toISOString(),
      checkinDeadline: new Date(Date.now() + 600000).toISOString(), status: 'CHECKED_IN' }], total: 1 })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('当前阅览室'))
    assert.ok(view.text().includes('已签到'))
    assert.ok(!view.text().includes('当前预约暂不可用'))
    assert.ok(Date.parse(calls[0].searchParams.get('from')) < Date.parse(calls[0].searchParams.get('to')))
  } finally { view.app.unmount() }
})
test('req_m2_006_rule_editor_adds_and_edits_real_nodes_without_json_entry', async () => {
  session.profile.value = profile(['IDENTITY_MANAGE'])
  const Page = (await server.ssrLoadModule('/src/admin/room/RuleEditor.vue')).default
  const { defineComponent, h, ref } = require('vue')
  const value = ref('{"rules":[]}')
  const Host = defineComponent({ render: () => h(Page, { modelValue: value.value, disabled: false,
    'onUpdate:modelValue': next => { value.value = next } }) })
  globalThis.fetch = async () => json({ items: [], total: 0 })
  const view = mount(Host, null)
  try {
    view.find('button', '添加审批规则').props.onClick()
    await settle()
    view.find('button', '添加下一级').props.onClick()
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes.length, 2)
    const input = view.all('input').find(node => node.props.max === '525600')
    input.props.onInput({ target: { value: '90' } })
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes[0].timeoutMinutes, 90)
    view.find('button', '移除末级').props.onClick()
    await settle()
    assert.equal(JSON.parse(value.value).rules[0].nodes.length, 1)
  } finally { view.app.unmount() }
})
test('req_d_006_person_picker_search_keeps_selected_name_and_ignores_other_actor', async () => {
  session.profile.value = profile(['ROOM_BOOKING_APPROVE'])
  const Page = (await server.ssrLoadModule('/src/shared/components/PersonPicker.vue')).default
  const { defineComponent, h } = require('vue')
  const selected = []
  const Host = defineComponent({ render: () => h(Page, { modelValue: 8, permission: 'ROOM_BOOKING_APPROVE',
    'onUpdate:modelValue': id => selected.push(id) }) })
  const calls = []
  globalThis.fetch = async path => {
    calls.push(String(path))
    return json({ items: [{ id: 8, displayName: '张老师', departmentName: '信息学院' }], total: 1 })
  }
  const view = mount(Host, null)
  try {
    await settle()
    assert.ok(view.text().includes('张老师'))
    assert.ok(calls.some(p => p.includes('personId=8')))
    view.find('select').props.onChange({ target: { value: '8' } })
    assert.deepEqual(selected, [8])
    let release
    globalThis.fetch = async () => new Promise(r => { release = r })
    const button = view.find('button', '查找')
    const pending = button.props.onClick()
    session.profile.value = { ...profile(['ROOM_BOOKING_APPROVE']), id: 99 }
    release(json({ items: [{ id: 9, displayName: '旧账号结果' }], total: 1 }))
    await pending; await settle()
    assert.ok(!view.text().includes('旧账号结果'))
  } finally { view.app.unmount() }
})
