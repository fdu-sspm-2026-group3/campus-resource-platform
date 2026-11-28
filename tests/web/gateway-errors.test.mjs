import './http-context.mjs'
import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')),
  'dist/node/index.js')).href)
let server, request
const originalFetch = globalThis.fetch, originalStorage = globalThis.localStorage
before(async () => {
  globalThis.localStorage = { getItem: () => null }
  server = await createServer({ root: resolve('web'),
    server: { middlewareMode: true, hmr: false }, appType: 'custom' })
  request = (await server.ssrLoadModule('/src/shared/api/http.ts')).request
})
after(async () => {
  globalThis.fetch = originalFetch; globalThis.localStorage = originalStorage
  await server?.close()
})
for (const status of [502, 503, 504]) {
  test(`req_p_014_html_${status}_is_actionable_without_leaking_page`, async () => {
    let calls = 0
    globalThis.fetch = async () => {
      calls++
      return new Response('<html><title>Bad Gateway</title>private upstream</html>',
        { status, headers: { 'X-Request-Id': 'gateway-trace' } })
    }
    await assert.rejects(request('/api/m1/v1/reservations',
      { method: 'POST', body: { roomId: 1 }, idempotencyKey: 'original-intent' }), error => {
      assert.equal(error.status, status)
      assert.equal(error.traceId, 'gateway-trace')
      assert.match(error.message, /暂时|超时/)
      assert.match(error.message, /核对|重试/)
      assert.doesNotMatch(error.message, /html|private upstream|合法 JSON/)
      return true
    })
    assert.equal(calls, 1, '结果未知时不能自动再次发送写请求')
  })
}
test('req_p_014_business_json_error_is_preserved', async () => {
  globalThis.fetch = async () => new Response(JSON.stringify({
    code: 'BOOKING_CONFLICT', message: '时段已被占用', traceId: 'business-trace', details: { roomId: 4 },
  }), { status: 409 })
  await assert.rejects(request('/api/m1/v1/reservations'), error => {
    assert.equal(error.status, 409); assert.equal(error.code, 'BOOKING_CONFLICT')
    assert.equal(error.message, '时段已被占用'); assert.equal(error.traceId, 'business-trace')
    assert.deepEqual(error.details, { roomId: 4 }); return true
  })
})
test('req_p_014_successful_non_json_remains_protocol_failure', async () => {
  globalThis.fetch = async () => new Response('<html>unexpected SPA</html>', { status: 200 })
  await assert.rejects(request('/api/m1/v1/rooms'), error => {
    assert.equal(error.status, 200); assert.equal(error.code, 'NON_JSON_RESPONSE'); return true
  })
})
