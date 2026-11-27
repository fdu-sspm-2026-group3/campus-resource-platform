import type { IdentityProfile } from '@/admin/identity/types'
const policies: Record<string, string[]> = {
  '/student/seat': ['SEAT_BOOK'],
  '/student/booking': ['SEAT_BOOK'],
  '/student/checkin': ['SEAT_BOOK'],
  '/student/violations': ['SEAT_BOOK'],
  '/student/room-booking': ['ROOM_BOOKING_SUBMIT', 'ROOM_BOOKING_APPROVE'],
  '/student/repair': ['TICKET_READ', 'TICKET_REPORT', 'TICKET_REPAIR'],
  '/admin/identity': ['IDENTITY_MANAGE', 'SYSTEM_CONFIG_WRITE', 'AUDIT_READ'],
  '/admin/room': ['ROOM_BOOKING_APPROVE', 'IDENTITY_MANAGE'],
  '/admin/seat': ['SPACE_ADMIN', 'STATISTICS_READ', 'SEAT_STATE_HISTORY_READ'],
  '/admin/operations/statistics': ['STATISTICS_READ'],
  '/admin/operations/reservations': ['STATISTICS_READ'],
  '/admin/operations/violations': ['SEAT_VIOLATION_READ_ALL'],
  '/admin/operations/history': ['SEAT_STATE_HISTORY_READ'],
  '/admin/ticket': ['TICKET_DISPATCH', 'TICKET_MANAGE'],
  '/admin/notify': ['NOTIFY_ADMIN'],
}
export type Workspace = { key: string; label: string; path: string }
export function workspaces(profile: IdentityProfile): Workspace[] {
  const has = (...codes: string[]) => codes.some(code => profile.permissions.includes(code))
  const views: Workspace[] = []
  if (has('SEAT_BOOK', 'ROOM_BOOKING_SUBMIT', 'TICKET_REPORT') || !profile.permissions.length)
    views.push({ key: 'personal', label: '我的日常', path: '/student/home' })
  if (has('ROOM_BOOKING_APPROVE'))
    views.push({ key: 'approval', label: '审批工作台', path: '/student/home?view=approval' })
  if (has('TICKET_REPAIR'))
    views.push({ key: 'repair', label: '维修工作台', path: '/student/home?view=repair' })
  if (has('SPACE_ADMIN', 'IDENTITY_MANAGE', 'TICKET_DISPATCH', 'TICKET_MANAGE', 'STATISTICS_READ', 'NOTIFY_ADMIN', 'SYSTEM_CONFIG_WRITE'))
    views.push({ key: 'management', label: '管理工作台', path: '/student/home?view=management' })
  return views.length ? views : [{ key: 'personal', label: '我的日常', path: '/student/home' }]
}
export function mayVisit(profile: IdentityProfile, path: string): boolean {
  if (['/student/home', '/student/account', '/student/notifications'].includes(path)) return true
  return (policies[path] ?? []).some(permission => profile.permissions.includes(permission))
}
export function safeNext(next: unknown, profile: IdentityProfile): string {
  if (typeof next === 'string' && !next.includes('\\')) {
    try {
      const url = new URL(next, 'http://csp.local')
      if (url.origin === 'http://csp.local' && mayVisit(profile, url.pathname))
        return url.pathname + url.search + url.hash
    } catch { /* Invalid redirect becomes an ordinary application landing page. */ }
  }
  return workspaces(profile)[0]!.path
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
      // 身份暂不可读时仅允许已缓存资料支持的个人页面，业务接口仍校验当前权限。
      const cached = cachedProfile()
      if (to.path.startsWith('/student/') && cached && mayVisit(cached, to.path)) return true
      return { path: '/login', query: { next: to.fullPath, unavailable: '1' } }
    }
  }
}
