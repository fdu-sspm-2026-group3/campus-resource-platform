export interface IdentityProfile {
  id: number
  username: string
  displayName: string
  departmentId: number | null
  roles: string[]
  permissions: string[]
}
export interface AdminUser extends IdentityProfile { enabled: boolean; roleIds: number[] }
export interface DirectoryEntry {
  id: number
  code: string
  name: string
  description: string | null
  builtIn: boolean
  serviceOwned?: boolean
}
export interface Page<T> { items: T[]; total: number; page: number; size: number }
export interface ServiceAccount {
  id: number
  username: string
  service: string
  permissions: string[]
  roleId?: number | null
}
export interface ConfigEntry {
  key: string
  value: unknown
  version: number
  updatedAt: string
  updatedBy: number | null
}
export interface AuditEntry {
  eventId: string
  service: string
  actorId: number | null
  actorType: 'USER' | 'SYSTEM'
  action: string
  resourceType: string
  resourceId: string
  occurredAt: string
  before?: Record<string, unknown>
  after?: Record<string, unknown>
}
export interface IdentityChange {
  id: number
  actorId: number
  resourceKind: string
  resourceId: number
  action: string
  before: Record<string, unknown> | null
  after: Record<string, unknown> | null
  createdAt: string
}
