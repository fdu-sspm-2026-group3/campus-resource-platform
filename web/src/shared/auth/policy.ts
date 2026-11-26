import type { IdentityProfile } from '@/admin/identity/types'
const policies: Record<string, string[]> = {
  '/admin/identity': ['IDENTITY_MANAGE', 'SYSTEM_CONFIG_WRITE', 'AUDIT_READ'],
  '/admin/room': ['ROOM_BOOKING_APPROVE'],
  '/admin/seat': ['SPACE_ADMIN', 'STATISTICS_READ', 'SEAT_STATE_HISTORY_READ'],
  '/admin/operations/statistics': ['STATISTICS_READ'],
  '/admin/operations/reservations': ['STATISTICS_READ'],
  '/admin/operations/violations': ['SEAT_VIOLATION_READ_ALL'],
  '/admin/operations/history': ['SEAT_STATE_HISTORY_READ'],
  '/admin/ticket': ['TICKET_DISPATCH', 'TICKET_MANAGE'],
  '/admin/notify': ['NOTIFY_ADMIN'],
}
export function mayVisit(profile: IdentityProfile, path: string): boolean {
  if (path === '/student/violations') return profile.permissions.includes('SEAT_BOOK')
  if (path.startsWith('/student/')) return true
  return (policies[path] ?? []).some(permission => profile.permissions.includes(permission))
}
export function safeNext(next: unknown, profile: IdentityProfile): string {
  if (typeof next === 'string' && !next.includes('\\')) {
    try {
      const url = new URL(next, 'http://csp.local')
      if (url.origin === 'http://csp.local' && (url.pathname.startsWith('/student/') || url.pathname.startsWith('/admin/')))
        return url.pathname + url.search + url.hash
    } catch { /* Invalid redirect becomes an ordinary application landing page. */ }
  }
  return mayVisit(profile, '/admin/identity') ? '/admin/identity' : '/student/seat'
}
type Destination = { path: string; fullPath: string }
type Decision = true | { path: string; query: Record<string, string> }
export function createNavigationGuard(loadProfile: () => Promise<IdentityProfile | null>, cachedProfile: () => IdentityProfile | null = () => null) {
  return async (to: Destination): Promise<Decision> => {
    if (!to.path.startsWith('/admin/') && !to.path.startsWith('/student/')) return true
    try {
      const profile = await loadProfile()
      if (!profile) return { path: '/login', query: { next: to.fullPath } }
      if (!mayVisit(profile, to.path)) return { path: '/forbidden', query: { next: to.fullPath, permission: (policies[to.path] ?? []).join(' 或 ') } }
      return true
    } catch {
      // Existing student pages retain their own backend checks; sensitive administration fails closed.
      if (to.path.startsWith('/student/') && cachedProfile()) return true
      return { path: '/login', query: { next: to.fullPath, unavailable: '1' } }
    }
  }
}
