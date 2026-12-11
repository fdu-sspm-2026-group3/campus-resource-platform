<script setup lang="ts">
/**
 * 学生报修页（G3-33）
 *
 * 归属: G3（P6）｜ 路由: /student/repair
 * 后端：m3-ticket `POST /api/m3/v1/tickets`（契约 reportTicket）
 *
 * 上报表单与相关工单工作区复用当前会话；工作区只展示后端裁剪的结果，
 * 维修人员与上报人动作由各自的当前权限和工单关系控制。
 *
 * 教室与座位选项来自 d-space 的查询接口；座位可选（整间教室的公共设施故障
 * 不指向具体座位），教室必选（契约 required: [roomId, category, description, contactPhone]）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import FormErrors from '@/shared/components/FormErrors.vue'
import { useSessionDraft, beforeUnload } from '@/shared/forms/drafts'
import { loadOwnPreferences } from '@/shared/account/preferences'
import { authToken } from '@/shared/auth/token'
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

/** 全站会话由外壳管理，模块不再提供第二套登录与退出。 */
const signedIn = computed(() => Boolean(authToken.value))
const canReport = computed(() => identitySession.profile.value?.permissions.includes('TICKET_REPORT') ?? false)
const workspace = ref<InstanceType<typeof TicketWorkspace> | null>(null)
let disposed = false
onBeforeUnmount(() => { disposed = true; roomsVersion++; seatsVersion++ })
const loginError = ref('')

function recoverLogin(e: unknown): boolean {
  if (disposed || !(e instanceof ApiError) || e.status !== 401) return false
  identitySession.clear()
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
const submitted = ref(false)
const draftForm = reactive({ roomId, seatId, category, description })
const draft = useSessionDraft('repair', draftForm, ['roomId', 'seatId', 'category', 'description'])
const { available: draftAvailable, dirty: draftDirty } = draft
const stopUnload = beforeUnload(draftDirty)
const issues = computed(() => {
  if (!submitted.value) return []
  const values = []
  if (roomId.value === '') values.push({ id: 'repair-room', label: '教室', message: '请选择教室。' })
  if (category.value === '') values.push({ id: 'repair-category', label: '类别', message: '请选择故障类别。' })
  if (!descriptionValid.value) values.push({ id: 'repair-description', label: '描述', message: '请填写5–2000个字，说明位置和现象。' })
  if (!phoneValid.value) values.push({ id: 'repair-phone', label: '联系电话', message: '请填写11位手机号，以1开头。' })
  return values
})
onBeforeRouteLeave(() => !draftDirty.value || window.confirm('报修有未提交内容。离开后可在当前会话恢复草稿，确认离开？'))
onBeforeUnmount(() => { draft.dispose(); stopUnload() })
async function useContact() {
  const own = await loadOwnPreferences()
  if (own?.phone) contactPhone.value = own.phone
  else error.value = '尚未设置本人手机号，请手动填写或到个人中心维护。'
}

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
    const result = await http.get<RoomOption[]>('/api/d/space/v2/consumer/rooms?active=true')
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
      `/api/d/space/v2/consumer/rooms/${selectedRoom}/seats?active=true`,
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
  submitted.value = true
  if (issues.value.length) return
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
    draft.discard()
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
        <h2>{{ canReport ? '上报故障' : '我的维修任务' }}</h2>
      </div>
    </header>

    <p v-if="!signedIn" class="repair__card">请通过统一登录入口登录后查看任务。{{ loginError }}</p>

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

    <form v-else-if="canReport" class="repair__card" novalidate @submit.prevent="submit">
      <div v-if="draftAvailable" class="draft-banner"><span>有一份未提交的报修。恢复后请重新填写联系电话。</span>
        <button type="button" class="csp-btn" :disabled="submitting" @click="draft.restore">恢复草稿</button>
        <button type="button" class="csp-btn" :disabled="submitting" @click="draft.discard">丢弃草稿</button></div>
      <FormErrors :issues="issues" />
      <fieldset :disabled="submitting" style="border: 0; padding: 0; margin: 0; min-width: 0">
      <label class="repair__field">
        <span>教室 <b aria-hidden="true">*</b></span>
        <select id="repair-room" v-model="roomId" name="roomId" :disabled="loadingRooms" required>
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
        <select id="repair-category" v-model="category" name="category" required>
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
          id="repair-description"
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
          id="repair-phone"
          name="contactPhone"
          type="tel"
          inputmode="numeric"
          autocomplete="tel"
          placeholder="11 位手机号，维修人员联系用"
          required
        />
        <small :class="{ 'repair__invalid': contactPhone && !phoneValid }">
          {{ submitted && !phoneValid ? '请填写11位手机号，以1开头。' : '仅用于联系维修，页面不展示给其他学生' }}
        </small>
      </label>
      <button type="button" class="csp-btn" @click="useContact">使用本人资料中的联系电话</button>

      <p v-if="error" class="repair__error" role="alert">{{ error }}</p>

      <button class="repair__button" type="submit" :disabled="submitting || loadingRooms || loadingSeats || !!roomsError" :aria-busy="submitting">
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
