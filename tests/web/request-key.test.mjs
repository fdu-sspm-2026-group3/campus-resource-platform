import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')),
  'dist/node/index.js')).href)
let server
const cryptoDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
before(async () => {
  server = await createServer({ root: resolve('web'),
    server: { middlewareMode: true, hmr: false }, appType: 'custom' })
})
after(async () => {
  await server?.close()
  if (cryptoDescriptor) Object.defineProperty(globalThis, 'crypto', cryptoDescriptor)
})
test('req_d_018_public_http_keys_are_unique_standard_v4_uuids', async () => {
  assert.equal(globalThis.crypto.randomUUID, undefined)
  const { newRequestKey } = await server.ssrLoadModule('/src/shared/api/request-key.ts')
  const keys = Array.from({ length: 128 }, () => newRequestKey())
  assert.equal(new Set(keys).size, 128)
  assert.ok(keys.every(key => /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(key)))
})
test('req_d_018_public_http_intents_keep_retries_and_rotate_for_new_body', async () => {
  const { createIntent } = await server.ssrLoadModule('/src/admin/identity/intent.ts')
  const intent = createIntent(), keys = []
  const attempt = async key => { keys.push(key); if (keys.length === 1) throw new Error('response lost'); return key }
  await assert.rejects(intent.run({ name: 'first' }, attempt), /response lost/)
  await intent.run({ name: 'first' }, attempt)
  await intent.run({ name: 'second' }, attempt)
  assert.equal(keys[0], keys[1])
  assert.notEqual(keys[1], keys[2])
})
test('req_p_014_missing_random_source_fails_before_a_business_request', async () => {
  const { newRequestKey } = await server.ssrLoadModule('/src/shared/api/request-key.ts')
  const original = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
  try {
    Object.defineProperty(globalThis, 'crypto', { configurable: true, value: {} })
    assert.throws(newRequestKey, /安全随机数/)
  } finally { Object.defineProperty(globalThis, 'crypto', original) }
})
