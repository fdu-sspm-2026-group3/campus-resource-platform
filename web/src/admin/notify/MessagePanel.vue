<script setup lang="ts">
/**
 * 发送记录面板（管理端通知中心的一个 Tab）
 *
 * Owner: G3（P6）｜ 契约 contracts/d-notify.v1.yaml
 *
 * 复用后端 3 个消息操作：列表（含筛选与分页）/ 详情 / 取消未发送的定时通知。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { http } from '@/shared/api/http'
import { authGeneration } from '@/shared/auth/token'
import { traceId } from '@/admin/operations/trace-links'
import {
  describe,
  formatTime,
  statusClass,
  type Channel,
  type Message,
  type MessagePage,
  type MessageStatus,
} from './types'

const messages = ref<Message[]>([])
const total = ref(0)
const page = ref(0)
const size = 20
const loading = ref(false)

const filterBizKey = ref('')
const filterStatus = ref<'' | MessageStatus>('')
const filterChannel = ref<'' | Channel>('')
const route = useRoute()
const businessLabels = { reservation: '座位预约', 'room-booking': '教室申请', ticket: '工单' } as const
type BusinessKind = keyof typeof businessLabels
const business = ref<{ kind: BusinessKind; id: string } | null>(null)
const invalidBusiness = ref(false)

const detail = ref<Message | null>(null)
const error = ref('')
const notice = ref('')

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))
let request = 0
let detailRequest = 0

async function load() {
  const run = ++request
  if (invalidBusiness.value) {
    error.value = '通知链接缺少有效的业务类型或编号。'
    loading.value = false
    return
  }
  loading.value = true
  error.value = ''
  try {
    const query = new URLSearchParams()
    if (filterBizKey.value.trim()) query.set('bizKey', filterBizKey.value.trim())
    if (business.value) {
      query.set('businessKind', business.value.kind)
      query.set('businessId', business.value.id)
    }
    if (filterStatus.value) query.set('status', filterStatus.value)
    if (filterChannel.value) query.set('channel', filterChannel.value)
    query.set('page', String(page.value))
    query.set('size', String(size))

    const result = await http.get<MessagePage>(`/api/d/notify/v1/messages?${query.toString()}`)
    if (run !== request) return
    messages.value = result.items
    total.value = result.total
  } catch (e) {
    if (run === request) error.value = describe(e)
  } finally {
    if (run === request) loading.value = false
  }
}

function search() {
  page.value = 0
  void load()
}

function goPage(delta: number) {
  const next = page.value + delta
  if (next < 0 || next >= totalPages.value) return
  page.value = next
  void load()
}

async function openDetail(message: Message) {
  const run = ++detailRequest
  error.value = ''
  try {
    // 列表与详情都向服务端取，避免两处口径不一致
    const result = await http.get<Message>(`/api/d/notify/v1/messages/${message.messageId}`)
    if (run === detailRequest) detail.value = result
  } catch (e) {
    if (run === detailRequest) error.value = describe(e)
  }
}

/**
 * 取消未发送的定时通知（REQ-D-015）。
 *
 * 只有 SCHEDULED 可取消，其余状态服务端返回 409。界面上保留按钮，
 * 让使用者看到"为什么不能取消"，而不是静默隐藏。
 */
async function cancel(message: Message) {
  const context = request
  error.value = ''
  notice.value = ''
  try {
    const updated = await http.del<Message>(`/api/d/notify/v1/messages/${message.messageId}`, {
      idempotencyKey: `cancel:${message.messageId}`,
    })
    if (context !== request) return
    notice.value = `已取消 ${updated.messageId}`
    if (detail.value?.messageId === updated.messageId) detail.value = updated
    await load()
  } catch (e) {
    if (context === request) error.value = describe(e)
  }
}

function applyRoute() {
  const key = route?.query.bizKey
  const kind = route?.query.businessKind, id = traceId(route?.query.businessId)
  business.value = typeof kind === 'string' && Object.hasOwn(businessLabels, kind) && id
    ? { kind: kind as BusinessKind, id } : null
  invalidBusiness.value = (kind !== undefined || route?.query.businessId !== undefined) && !business.value
  detailRequest++
  filterBizKey.value = typeof key === 'string' && key.length <= 200 ? key : ''
  filterStatus.value = ''; filterChannel.value = ''
  messages.value = []; total.value = 0; detail.value = null; notice.value = ''
  search()
}
onMounted(applyRoute)
watch(() => [route?.query.bizKey, route?.query.businessKind, route?.query.businessId], applyRoute)
watch(authGeneration, () => {
  request++; detailRequest++
  messages.value = []; total.value = 0; detail.value = null; notice.value = ''; error.value = ''; loading.value = false
}, { flush: 'sync' })

defineExpose({ reload: load })
</script>

<template>
  <div>
    <p v-if="business" class="csp-callout">正在查看 {{ businessLabels[business.kind] }} #{{ business.id }} 的通知发送记录。
      <RouterLink to="/admin/notify">查看全部记录</RouterLink>
    </p>
    <form class="filters" @submit.prevent="search">
      <input v-model="filterBizKey" class="input" aria-label="按业务键精确匹配" placeholder="按业务键精确匹配" maxlength="200" />
      <select v-model="filterStatus" class="select">
        <option value="">全部状态</option>
        <option value="SCHEDULED">待发送</option>
        <option value="SENT">已发送</option>
        <option value="FAILED">发送失败</option>
        <option value="CANCELLED">已取消</option>
      </select>
      <select v-model="filterChannel" class="select">
        <option value="">全部渠道</option>
        <option value="LOG">LOG</option>
        <option value="EMAIL">EMAIL</option>
        <option value="WECHAT">WECHAT</option>
      </select>
      <button class="csp-btn" type="submit">查询</button>
    </form>

    <p v-if="error" class="banner banner--error">{{ error }}</p>
    <p v-if="notice" class="banner banner--ok">{{ notice }}</p>

    <p v-if="loading" class="muted">加载中…</p>
    <p v-else-if="!messages.length" class="muted">没有匹配的通知记录。</p>

    <table v-else class="table">
      <thead>
        <tr>
          <th>时间</th>
          <th>业务键</th>
          <th>模板</th>
          <th>渠道</th>
          <th>状态</th>
          <th>标题</th>
          <th></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="m in messages" :key="m.messageId">
          <td class="mono">{{ formatTime(m.createdAt) }}</td>
          <td class="mono ellipsis" :title="m.bizKey">{{ m.bizKey }}</td>
          <td class="mono">{{ m.templateCode }}</td>
          <td>{{ m.channel }}</td>
          <td><span :class="statusClass(m.status)">{{ m.status }}</span></td>
          <td class="ellipsis" :title="m.subject">{{ m.subject ?? '—' }}</td>
          <td class="actions">
            <button class="link" @click="openDetail(m)">详情</button>
            <button v-if="m.status === 'SCHEDULED'" class="link link--danger" @click="cancel(m)">
              取消
            </button>
          </td>
        </tr>
      </tbody>
    </table>

    <div v-if="total > size" class="pager">
      <button class="csp-btn" :disabled="page === 0" @click="goPage(-1)">上一页</button>
      <span class="muted">第 {{ page + 1 }} / {{ totalPages }} 页，共 {{ total }} 条</span>
      <button class="csp-btn" :disabled="page + 1 >= totalPages" @click="goPage(1)">下一页</button>
    </div>

    <div v-if="detail" class="detail">
      <div class="detail__head">
        <strong class="mono">{{ detail.messageId }}</strong>
        <button class="link" @click="detail = null">关闭</button>
      </div>
      <dl class="kv">
        <dt>业务键</dt><dd class="mono">{{ detail.bizKey }}</dd>
        <dt>模板</dt><dd class="mono">{{ detail.templateCode }}</dd>
        <dt>渠道</dt><dd>{{ detail.channel }}</dd>
        <dt>状态</dt><dd><span :class="statusClass(detail.status)">{{ detail.status }}</span></dd>
        <dt>计划发送</dt><dd>{{ formatTime(detail.scheduledAt) }}</dd>
        <dt>实际发送</dt><dd>{{ formatTime(detail.sentAt) }}</dd>
        <dt>尝试次数</dt><dd>{{ detail.attemptCount }}</dd>
        <template v-if="detail.status === 'FAILED'">
          <dt>恢复状态</dt>
          <dd>{{ detail.nextRetryAt ? '等待自动重试' : '无自动重试计划，需人工介入' }}</dd>
          <dt>下次重试</dt><dd>{{ formatTime(detail.nextRetryAt) }}</dd>
        </template>
        <template v-if="detail.lastError">
          <dt>失败原因</dt><dd class="danger">{{ detail.lastError }}</dd>
        </template>
      </dl>
      <div class="preview">
        <div class="preview__subject">{{ detail.subject }}</div>
        <div class="preview__body">{{ detail.body }}</div>
      </div>
      <button v-if="detail.status === 'SCHEDULED'" class="csp-btn" @click="cancel(detail)">
        取消这条定时通知
      </button>
    </div>
  </div>
</template>

<style scoped>
.filters {
  display: flex;
  gap: 0.5rem;
  flex-wrap: wrap;
  margin-bottom: 0.75rem;
}

.input,
.select {
  padding: 5px 9px;
  border: 1px solid var(--csp-border);
  border-radius: var(--csp-radius);
  background: var(--csp-bg);
  font-size: 13px;
  font-family: inherit;
  color: var(--csp-text);
}

.input {
  min-width: 220px;
}

.table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.table th {
  text-align: left;
  font-weight: 500;
  color: var(--csp-text-muted);
  padding: 0.4rem 0.5rem;
  border-bottom: 1px solid var(--csp-border);
  white-space: nowrap;
}

.table td {
  padding: 0.45rem 0.5rem;
  border-bottom: 1px solid rgba(0, 0, 0, 0.05);
  vertical-align: middle;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}

.ellipsis {
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.actions {
  display: flex;
  gap: 0.6rem;
  white-space: nowrap;
}

.link {
  border: none;
  background: none;
  padding: 0;
  color: var(--csp-accent);
  font-size: 13px;
  cursor: pointer;
}

.link--danger {
  color: var(--csp-danger);
}

.pill {
  display: inline-block;
  padding: 1px 8px;
  border-radius: 10px;
  font-size: 12px;
  background: rgba(0, 0, 0, 0.06);
  color: var(--csp-text-muted);
}

:deep(.pill--ok) {
  background: var(--csp-success-weak);
  color: var(--csp-success);
}

:deep(.pill--bad) {
  background: var(--csp-danger-weak);
  color: var(--csp-danger);
}

:deep(.pill--wait) {
  background: var(--csp-accent-weak);
  color: var(--csp-accent);
}

.pager {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  margin-top: 0.75rem;
}

.muted {
  color: var(--csp-text-muted);
  font-size: 13px;
}

.banner {
  margin: 0 0 0.75rem;
  padding: 0.5rem 0.75rem;
  border-radius: var(--csp-radius);
  font-size: 13px;
}

.banner--error {
  background: var(--csp-danger-weak);
  color: var(--csp-danger);
}

.banner--ok {
  background: var(--csp-success-weak);
  color: var(--csp-success);
}

.danger {
  color: var(--csp-danger);
}

.detail {
  margin-top: 1rem;
  padding: 0.85rem;
  border: 1px solid var(--csp-border);
  border-radius: var(--csp-radius);
  background: var(--csp-bg);
}

.detail__head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.6rem;
}

.kv {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: 0.25rem 1rem;
  margin: 0 0 0.75rem;
  font-size: 13px;
}

.kv dt {
  color: var(--csp-text-muted);
}

.kv dd {
  margin: 0;
  word-break: break-all;
}

.preview {
  padding: 0.7rem;
  border-radius: var(--csp-radius);
  background: var(--csp-surface);
  margin-bottom: 0.75rem;
}

.preview__subject {
  font-weight: 500;
  margin-bottom: 0.35rem;
}

.preview__body {
  white-space: pre-wrap;
  font-size: 13px;
  color: var(--csp-text);
}
</style>
