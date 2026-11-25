import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve, dirname } from 'node:path'
import { pathToFileURL } from 'node:url'
const require = createRequire(resolve('web/package.json'))
const { createServer } = await import(pathToFileURL(resolve(dirname(require.resolve('vite/package.json')), 'dist/node/index.js')).href)
let server, session, state
const originalFetch = globalThis.fetch
before(async () => {
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: { getItem: () => null } })
  server = await createServer({ root: resolve('web'), server: { middlewareMode: true }, appType: 'custom' })
  session = (await server.ssrLoadModule('/src/shared/auth/session.ts')).identitySession
  state = (await server.ssrLoadModule('/src/student/room-booking/model.ts')).useRoomBooking
})
after(async () => { globalThis.fetch = originalFetch; await server?.close() })
test('req_m2_007_approved_cancel_requests_approval_without_claiming_release', async () => {
  session.profile.value = { id: 2, permissions: ['ROOM_BOOKING_SUBMIT'] }
  const m = state(), writes = []
  const b = { bookingId: 19, applicantId: 2, status: 'APPROVED', syncStatus: 'SYNCED', approvalChain: [] }
  globalThis.fetch = async (path, options = {}) => {
    if (options.method === 'POST') writes.push(path)
    return new Response(JSON.stringify(path.includes('?') ? { items: [], total: 0 } : { ...b, status: 'CANCEL_PENDING_L1' }), { status: 200 })
  }
  await m.cancel(b)
  assert.deepEqual(writes, ['/api/m2/v1/room-bookings/19:cancel'])
  assert.ok(m.notice.value.includes('撤销审批'))
  assert.ok(!m.notice.value.includes('已撤销'))
  m.dispose()
})
