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
