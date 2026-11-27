<script setup lang="ts">
/**
 * 管理端工单页（G3-33）
 *
 * Owner: G3（P5）｜ 路由: /admin/ticket
 * 后端：m3-ticket `GET /tickets`、`GET /outbox`
 *
 * 页面只做三件事：看单、派单/改派、看待补偿。**不做**开工/完工/验收——
 * 那些是维修人员与上报人的动作，管理员代点会让"谁验收的"这条审计失去意义
 * （REQ-M3-009 要求时间线能还原操作人）。
 *
 * 详情与派单在 TicketDetailPanel 里：列表是"针对一个集合"的浏览，详情是
 * "针对一张单"的操作，两者共用一份加载版本号会表现成"点 A 显示 B 的详情"，
 * 所以拆开（R-23 / C-02）。
 *
 * 当前 TICKET_MANAGE 控制全量视图与待补偿，TICKET_DISPATCH 控制派单。
 * DEAD 只读展示，人工处置需要先判断根因。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError } from '@/shared/api/http'
import { identitySession } from '@/shared/auth/session'
import { authToken } from '@/shared/auth/token'
import TicketDetailPanel from './TicketDetailPanel.vue'
import TicketCloseoutPanel from './TicketCloseoutPanel.vue'
import DeadRecoveryButton from './DeadRecoveryButton.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import {
  categoryLabels,
  describe,
  formatTime,
  listOutbox,
  listTickets,
  statusLabels,
  type FaultCategory,
  type OutboxEntry,
  type TicketStatus,
  type TicketSummary,
} from './ticketAdminApi'
import './ticket-admin.css'

const STATUS_ORDER: TicketStatus[] = [
  'REPORTED',
  'DISPATCHED',
  'IN_REPAIR',
  'COMPLETED',
  'ACCEPTED',
  'CANCELLED',
]

const CATEGORIES = Object.keys(categoryLabels) as FaultCategory[]

const filters = ref<{ status: TicketStatus[]; category: FaultCategory | '' }>({
  status: [],
  category: '',
})
const page = ref(0)
const size = 20
const items = ref<TicketSummary[]>([])
const total = ref(0)
const loading = ref(false)
const listError = ref('')
const canManage = computed(() => identitySession.profile.value?.permissions.includes('TICKET_MANAGE') ?? false)

/** 请求版本：慢响应回来时如果已经是另一次查询，直接丢弃（避免旧结果覆盖新结果）。 */
let listVersion = 0
let alive = true, outboxVersion = 0
onBeforeUnmount(() => { alive = false; listVersion++; outboxVersion++ })

async function loadTickets() {
  const version = ++listVersion, actor = identitySession.profile.value?.id
  loading.value = true
  listError.value = ''
  try {
    const result = await listTickets({
      status: filters.value.status,
      category: filters.value.category,
      page: page.value,
      size,
    })
    if (!alive || version !== listVersion || actor !== identitySession.profile.value?.id) {
      return
    }
    items.value = result.items
    total.value = result.total
  } catch (e) {
    if (!alive || version !== listVersion || actor !== identitySession.profile.value?.id) {
      return
    }
    items.value = []
    total.value = 0
    listError.value = describe(e)
    recoverLogin(e)
  } finally {
    if (alive && version === listVersion && actor === identitySession.profile.value?.id) {
      loading.value = false
    }
  }
}

function toggleStatus(status: TicketStatus) {
  const current = filters.value.status
  filters.value.status = current.includes(status)
    ? current.filter((value) => value !== status)
    : [...current, status]
}

watch(filters, () => {
  page.value = 0
  void loadTickets()
}, { deep: true })

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)))

function goPage(next: number) {
  if (next < 0 || next >= totalPages.value || next === page.value) {
    return
  }
  page.value = next
  void loadTickets()
}

// ---------------------------------------------------------------- 详情

/** 只存 id，详情状态全在子组件内 —— 父组件不需要知道详情长什么样。 */
const selectedId = ref<number | null>(null)
const route = useRoute()
function openQuery() {
  const id = Number(route?.query.ticketId)
  if (Number.isSafeInteger(id) && id > 0) selectedId.value = id
}
watch(() => route?.query.ticketId, openQuery)

function closeDetail() {
  selectedId.value = null
}

/** 子组件派单成功后回调：列表里的状态与处理人已经变了，刷新一次。 */
function onDetailChanged() {
  void loadTickets()
}

// ---------------------------------------------------------------- 待补偿

const outbox = ref<OutboxEntry[]>([])
const outboxTotal = ref(0)
const outboxLoading = ref(false)
const outboxError = ref('')
const outboxLoaded = ref(false)

async function loadOutbox() {
  const version = ++outboxVersion, actor = identitySession.profile.value?.id
  if (!canManage.value) { outbox.value = []; outboxTotal.value = 0; outboxLoading.value = false; return }
  outboxLoading.value = true
  outboxError.value = ''
  try {
    const result = await listOutbox()
    if (!alive || version !== outboxVersion || actor !== identitySession.profile.value?.id || !canManage.value) return
    outbox.value = result.items
    outboxTotal.value = result.total
    outboxLoaded.value = true
  } catch (e) {
    if (!alive || version !== outboxVersion || actor !== identitySession.profile.value?.id) return
    outbox.value = []
    outboxTotal.value = 0
    outboxError.value = describe(e)
    recoverLogin(e)
  } finally {
    if (alive && version === outboxVersion) outboxLoading.value = false
  }
}

// ---------------------------------------------------------------- 登录态

const signedIn = computed(() => Boolean(authToken.value))

function recoverLogin(e: unknown): boolean {
  if (!(e instanceof ApiError) || e.status !== 401) {
    return false
  }
  identitySession.clear()
  return true
}

onMounted(() => {
  openQuery()
  if (signedIn.value) {
    void loadTickets()
    if (canManage.value) void loadOutbox()
  }
})
</script>

<template>
  <section class="csp-card ta">
    <header class="ta__head">
      <div>
        <h2 class="ta__title">工单管理与派单</h2>
        <p class="ta__hint">
          管理员可查看全部工单、派单与改派，并查看外发失败后的待补偿记录。
          开工 / 完工 / 验收由维修人员与上报人操作，本页不代点。
        </p>
      </div>
      <button class="ta__button" type="button" :disabled="loading" @click="loadTickets">
        {{ loading ? '加载中…' : '刷新' }}
      </button>
    </header>

    <p v-if="!signedIn" class="ta__notice">
      未登录。请通过页面顶部的登录入口登录。
    </p>

    <template v-else>
      <!-- 筛选 -->
      <div class="ta__filters">
        <div class="ta__filter-group">
          <span class="ta__filter-label">状态</span>
          <button
            v-for="status in STATUS_ORDER"
            :key="status"
            type="button"
            class="ta__chip"
            :class="{ 'ta__chip--on': filters.status.includes(status) }"
            @click="toggleStatus(status)"
          >
            {{ statusLabels[status] }}
          </button>
        </div>
        <label class="ta__filter-group">
          <span class="ta__filter-label">类别</span>
          <select v-model="filters.category" class="ta__select">
            <option value="">全部</option>
            <option v-for="category in CATEGORIES" :key="category" :value="category">
              {{ categoryLabels[category] }}
            </option>
          </select>
        </label>
        <span class="ta__count">共 {{ total }} 张</span>
      </div>

      <p v-if="listError" class="ta__error">{{ listError }}</p>

      <!-- 列表 -->
      <div class="ta__table-wrap">
        <table class="ta__table">
          <thead>
            <tr>
              <th>工单号</th>
              <th>状态</th>
              <th>类别</th>
              <th>位置</th>
              <th>描述</th>
              <th>上报时间</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!items.length && !loading">
              <td colspan="7" class="ta__empty">没有符合条件的工单</td>
            </tr>
            <tr v-for="item in items" :key="item.ticketId">
              <td class="ta__mono">{{ item.ticketNo }}</td>
              <td>
                <span class="ta__badge" :class="`ta__badge--${item.status}`">
                  {{ statusLabels[item.status] }}
                </span>
              </td>
              <td>{{ categoryLabels[item.category] }}</td>
              <td>
                <RoomLabel :room-id="item.roomId" /><template v-if="item.seatId"> / 座位 {{ item.seatId }}</template>
              </td>
              <td class="ta__ellipsis" :title="item.description">{{ item.description }}</td>
              <td class="ta__mono">{{ formatTime(item.createdAt) }}</td>
              <td>
                <button class="ta__link" type="button" @click="selectedId = item.ticketId">
                  详情 / 派单
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="ta__pager">
        <button class="ta__button" type="button" :disabled="page === 0" @click="goPage(page - 1)">
          上一页
        </button>
        <span>第 {{ page + 1 }} / {{ totalPages }} 页</span>
        <button
          class="ta__button"
          type="button"
          :disabled="page + 1 >= totalPages"
          @click="goPage(page + 1)"
        >
          下一页
        </button>
      </div>

      <!-- 详情：用 v-if 而不是 v-show，关闭即重建，避免上一张单的派单表单残留 -->
      <TicketDetailPanel
        v-if="selectedId !== null"
        :ticket-id="selectedId"
        @close="closeDetail"
        @changed="onDetailChanged"
      />

      <!-- 待补偿 -->
      <section v-if="canManage" class="ta__panel">
        <div class="ta__panel-head">
          <h2>待补偿的外发 <span class="ta__count">共 {{ outboxTotal }} 条</span></h2>
          <button class="ta__button" type="button" :disabled="outboxLoading" @click="loadOutbox">
            {{ outboxLoading ? '加载中…' : '刷新' }}
          </button>
        </div>
        <p class="ta__hint">
          <code>PENDING</code> 会由后台按 5s→15s→45s→5min→15min→1h 自动重试；
          <code>DEAD</code> 表示已放弃，需要人工判断根因（服务身份未配置？下游真的挂了？）。
          修复根因后填写处置原因，恢复原请求等待后台同步。
        </p>
        <p v-if="outboxError" class="ta__error">{{ outboxError }}</p>
        <table v-else-if="outboxLoaded && outbox.length" class="ta__table">
          <thead>
            <tr>
              <th>工单号</th>
              <th>动作</th>
              <th>状态</th>
              <th>尝试</th>
              <th>下次重试</th>
              <th>最后错误</th>
              <th>人工处置</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in outbox" :key="row.outboxId">
              <td class="ta__mono">{{ row.ticketNo }}</td>
              <td class="ta__mono">{{ row.action }}</td>
              <td>
                <span class="ta__badge" :class="`ta__badge--${row.status}`">{{ row.status }}</span>
              </td>
              <td>{{ row.attempts }}</td>
              <td class="ta__mono">{{ formatTime(row.nextRetryAt) }}</td>
              <td class="ta__ellipsis" :title="row.lastError ?? ''">{{ row.lastError ?? '—' }}</td>
              <td><DeadRecoveryButton :row="row" /></td>
            </tr>
          </tbody>
        </table>
        <p v-else-if="outboxLoaded" class="ta__hint">没有待补偿记录。</p>
      </section>
      <TicketCloseoutPanel v-if="canManage" />
    </template>
  </section>
</template>
