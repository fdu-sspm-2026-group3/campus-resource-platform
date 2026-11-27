// Match a public HTTP browser: secure-context randomUUID is absent, getRandomValues remains.
import { webcrypto } from 'node:crypto'
Object.defineProperty(globalThis, 'crypto', { configurable: true,
  value: { getRandomValues: webcrypto.getRandomValues.bind(webcrypto) } })
