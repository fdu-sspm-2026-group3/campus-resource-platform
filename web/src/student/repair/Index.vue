<script setup lang="ts">
/**
 * 学生报修页（G3-33）
 *
 * Owner: G3（P6）｜ 路由: /student/repair
 * 后端：m3-ticket `POST /api/m3/v1/tickets`（契约 reportTicket）
 *
 * 只做上报这一个动作。M3 的其余 9 个操作（列表/详情/流转/评价等）归 P5，
 * 未实现前本页不展示工单历史——查不到的后端接口不要在前端假装存在。
 *
 * 教室与座位选项来自 d-space 的查询接口；座位可选（整间教室的公共设施故障
 * 不指向具体座位），教室必选（契约 required: [roomId, category, description, contactPhone]）。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { authToken, setAuthToken } from '@/shared/auth/token'
import { identitySession } from '@/shared/auth/session'
import TicketWorkspace from './TicketWorkspace.vue'
import { ApiError, http } from '@/shared/api/http'
import {
  categoryLabels,
  describe,
  requestKey,
  statusLabels,
  type FaultCategory,
  type RoomOption,
  type SeatOption,
  type TicketCreatedResponse,
} from './repairApi'
import './repair.css'

const rooms = ref<RoomOption[]>([])
const seats = ref<SeatOption[]>([])
const loadingRooms = ref(false)
const loadingSeats = ref(false)
const roomsError = ref('')
const seatsError = ref('')
let roomsVersion = 0
let seatsVersion = 0

/**
 * 登录态。
 *
 * <p>为什么不复用 {@code StudentFrame}：那个组件在 {@code student/seat/} 下、
 * 归 G1，且导航是「搜索与预约 / 预约历史 / 签到」三件座位相关的事。
 * 报修页塞进去会同时污染两边的归属与导航语义。这里只做最小的登录入口，
 * 复用同一个登录契约（{@code POST /api/d/identity/v1/auth/login}），
 * 令牌仍写 {@code csp.token}，与其它学生页共享会话。</p>
 */
const signedIn = computed(() => Boolean(authToken.value))
const canReport = computed(() => identitySession.profile.value?.permissions.includes('TICKET_REPORT') ?? false)
const workspace = ref<InstanceType<typeof TicketWorkspace> | null>(null)
let disposed = false
onBeforeUnmount(() => { disposed = true; roomsVersion++; seatsVersion++ })
const loginName = ref('')
const loginPassword = ref('')
const loggingIn = ref(false)
const loginError = ref('')

async function login() {
  if (loggingIn.value) return
  loggingIn.value = true
  loginError.value = ''
  const key = requestKey()
  try {
    const result = await http.post<{ accessToken: string }>(
      '/api/d/identity/v1/auth/login',
      { username: loginName.value.trim(), password: loginPassword.value, channel: 'WEB' },
      { idempotencyKey: key },
    )
    setAuthToken(result.accessToken)
    loginPassword.value = ''
    await identitySession.refresh()
    await loadRooms()
  } catch (e) {
    loginError.value = describe(e)
  } finally {
    loggingIn.value = false
  }
}

function logout() {
  setAuthToken(null)
  roomsVersion++
  seatsVersion++
  loadingRooms.value = false
  loadingSeats.value = false
  rooms.value = []
  seats.value = []
  roomId.value = ''
  created.value = null
}

function recoverLogin(e: unknown): boolean {
  if (disposed || !(e instanceof ApiError) || e.status !== 401) return false
  setAuthToken(null)
  roomsVersion++
  seatsVersion++
  loadingRooms.value = false
  loadingSeats.value = false
  loginError.value = describe(e)
  return true
}

const roomId = ref<number | ''>('')
const seatId = ref<number | ''>('')
const category = ref<FaultCategory | ''>('')
const description = ref('')
const contactPhone = ref('')

const submitting = ref(false)
const error = ref('')
const created = ref<TicketCreatedResponse | null>(null)

/**
 * 幂等键：一个用户意图一个键（docs/02 §1.3）。
 *
 * 在表单内容变化时丢弃已用的键，保证"改了内容再提交"是新的意图，
 * 而"双击/网络重试"仍是同一个键、服务端只会建一张工单。
 */
let intentKey = ''
watch([roomId, seatId, category, description, contactPhone], () => {
  intentKey = ''
}, { flush: 'sync' })

const phoneValid = computed(() => /^1[3-9]\d{9}$/.test(contactPhone.value))
const descriptionValid = computed(
  () => description.value.trim().length >= 5 && description.value.trim().length <= 2000,
)
const canSubmit = computed(
  () =>
    roomId.value !== '' &&
    category.value !== '' &&
    descriptionValid.value &&
    phoneValid.value &&
    signedIn.value &&
    canReport.value &&
    !loadingRooms.value &&
    !loadingSeats.value &&
    !roomsError.value &&
    !submitting.value,
)

const categories = Object.entries(categoryLabels) as [FaultCategory, string][]

async function loadRooms() {
  const version = ++roomsVersion
  loadingRooms.value = true
  roomsError.value = ''
  try {
    const result = await http.get<RoomOption[]>('/api/d/space/v1/rooms?active=true')
    if (version !== roomsVersion || !signedIn.value) return
    rooms.value = result
    if (roomId.value !== '') await loadSeats()
  } catch (e) {
    if (version !== roomsVersion) return
    if (!recoverLogin(e)) roomsError.value = `教室列表加载失败：${describe(e)}`
  } finally {
    if (version === roomsVersion) loadingRooms.value = false
  }
}

async function loadSeats(preserveSelection = true) {
  const version = ++seatsVersion
  const selectedRoom = roomId.value
  const selectedSeat = preserveSelection ? seatId.value : ''
  seats.value = []
  seatsError.value = ''
  loadingSeats.value = false
  if (selectedRoom === '' || !signedIn.value) return
  loadingSeats.value = true
  try {
    const result = await http.get<SeatOption[]>(
      `/api/d/space/v1/rooms/${selectedRoom}/seats?active=true`,
    )
    if (version !== seatsVersion || selectedRoom !== roomId.value || !signedIn.value) return
    seats.value = result
    seatId.value = result.some(seat => seat.seatId === selectedSeat) ? selectedSeat : ''
  } catch (e) {
    if (version !== seatsVersion || selectedRoom !== roomId.value) return
    if (!recoverLogin(e)) {
      seatId.value = ''
      seatsError.value = `座位列表加载失败：${describe(e)}。可重试，或选择不指定座位。`
    }
  } finally {
    if (version === seatsVersion) loadingSeats.value = false
  }
}

watch(roomId, () => {
  seatId.value = ''
  void loadSeats(false)
}, { flush: 'sync' })

async function submit() {
  if (!canSubmit.value) return
  intentKey ||= requestKey()
  submitting.value = true
  error.value = ''
  try {
    created.value = await http.post<TicketCreatedResponse>(
      '/api/m3/v1/tickets',
      {
        roomId: roomId.value,
        ...(seatId.value === '' ? {} : { seatId: seatId.value }),
        category: category.value,
        description: description.value.trim(),
        contactPhone: contactPhone.value,
      },
      { idempotencyKey: intentKey },
    )
    // 成功后才丢弃键：失败时保留，用户重试仍是同一意图，不会建出第二张工单
    intentKey = ''
    contactPhone.value = ''
    void workspace.value?.refresh()
  } catch (e) {
    if (!recoverLogin(e)) error.value = describe(e)
  } finally {
    submitting.value = false
  }
}

function reportAgain() {
  created.value = null
  seatId.value = ''
  category.value = ''
  description.value = ''
  contactPhone.value = ''
  intentKey = ''
}

onMounted(() => {
  if (signedIn.value) void loadRooms()
})
</script>

<template>
  <section class="repair">
    <header class="repair__head">
      <div>
        <p class="repair__kicker">校园设施</p>
        <h1>上报故障</h1>
      </div>
      <button v-if="signedIn" type="button" class="repair__logout" :disabled="submitting" @click="logout">退出登录</button>
    </header>

    <form v-if="!signedIn" class="repair__card" @submit.prevent="login">
      <h2>学生登录</h2>
      <p class="repair__hint">登录后才能上报故障；与座位预约共用同一个登录状态。</p>
      <label class="repair__field">
        <span>账号</span>
        <input v-model="loginName" name="username" autocomplete="username" required />
      </label>
      <label class="repair__field">
        <span>密码</span>
        <input
          v-model="loginPassword"
          name="password"
          type="password"
          autocomplete="current-password"
          required
        />
      </label>
      <p v-if="loginError" class="repair__error" role="alert">{{ loginError }}</p>
      <button class="repair__button" type="submit" :disabled="loggingIn">
        {{ loggingIn ? '登录中…' : '登录' }}
      </button>
    </form>

    <div v-else-if="created" class="repair__card repair__done">
      <h2>已上报</h2>
      <dl class="repair__summary">
        <dt>工单号</dt>
        <dd>{{ created.ticketNo }}</dd>
        <dt>状态</dt>
        <dd>{{ statusLabels[created.status] ?? created.status }}</dd>
        <dt>时间</dt>
        <dd>{{ new Date(created.createdAt).toLocaleString('zh-CN') }}</dd>
      </dl>
      <p v-if="created.alreadyProcessed" class="repair__hint">
        这次提交与之前的请求重复，已返回原工单，没有新建第二张。
      </p>
      <button class="repair__button" type="button" @click="reportAgain">再上报一处</button>
    </div>

    <form v-else-if="canReport" class="repair__card" @submit.prevent="submit">
      <fieldset :disabled="submitting" style="border: 0; padding: 0; margin: 0; min-width: 0">
      <label class="repair__field">
        <span>教室 <b aria-hidden="true">*</b></span>
        <select v-model="roomId" name="roomId" :disabled="loadingRooms" required>
          <option value="" disabled>{{ loadingRooms ? '加载中…' : '请选择教室' }}</option>
          <option v-for="room in rooms" :key="room.roomId" :value="room.roomId">
            {{ room.name }}（{{ room.location }}）
          </option>
        </select>
      </label>
      <div v-if="roomsError">
        <p class="repair__error" role="alert">{{ roomsError }}</p>
        <button type="button" class="repair__logout" :disabled="loadingRooms" @click="loadRooms">
          重试教室列表
        </button>
      </div>

      <label class="repair__field">
        <span>座位（可选）</span>
        <select v-model="seatId" name="seatId" :disabled="loadingSeats || !seats.length">
          <option value="">
            {{ loadingSeats ? '加载中…' : seats.length ? '整间教室的公共设施' : '不指定座位' }}
          </option>
          <option v-for="seat in seats" :key="seat.seatId" :value="seat.seatId">
            {{ seat.seatNo }}
          </option>
        </select>
      </label>
      <div v-if="seatsError">
        <p class="repair__error" role="alert">{{ seatsError }}</p>
        <button type="button" class="repair__logout" :disabled="loadingSeats" @click="loadSeats()">
          重试座位列表
        </button>
      </div>

      <label class="repair__field">
        <span>故障类别 <b aria-hidden="true">*</b></span>
        <select v-model="category" name="category" required>
          <option value="" disabled>请选择类别</option>
          <option v-for="[value, label] in categories" :key="value" :value="value">
            {{ label }}
          </option>
        </select>
      </label>

      <label class="repair__field">
        <span>故障描述 <b aria-hidden="true">*</b></span>
        <textarea
          v-model="description"
          name="description"
          rows="4"
          maxlength="2000"
          placeholder="至少 5 个字，写清位置与现象，例如：空调出风口有异响且不制冷"
          required
        ></textarea>
        <small :class="{ 'repair__invalid': description && !descriptionValid }">
          {{ description.trim().length }}/2000，至少 5 个字
        </small>
      </label>

      <label class="repair__field">
        <span>联系电话 <b aria-hidden="true">*</b></span>
        <input
          v-model.trim="contactPhone"
          name="contactPhone"
          type="tel"
          inputmode="numeric"
          autocomplete="tel"
          maxlength="11"
          placeholder="11 位手机号，维修人员联系用"
          required
        />
        <small :class="{ 'repair__invalid': contactPhone && !phoneValid }">
          仅用于联系维修，页面不展示给其他学生
        </small>
      </label>

      <p v-if="error" class="repair__error" role="alert">{{ error }}</p>

      <button class="repair__button" type="submit" :disabled="!canSubmit">
        {{ submitting ? '提交中…' : '提交报修' }}
      </button>

      <p class="repair__hint">
        重复提交不会产生多张工单；同一问题只需提交一次。
      </p>
      </fieldset>
    </form>
    <p v-else class="repair__card">当前账号没有故障上报权限，可查看与处理相关工单。</p>
    <TicketWorkspace v-if="signedIn" ref="workspace" />
  </section>
</template>
