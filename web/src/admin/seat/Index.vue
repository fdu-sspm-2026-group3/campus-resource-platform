<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useSpaceManagement } from './model'
import OpeningRulesEditor from './OpeningRulesEditor.vue'
import RoomLaunchPanel from './RoomLaunchPanel.vue'
import DepartmentPicker from '@/shared/components/DepartmentPicker.vue'
const state = useSpaceManagement()
const { canManage, rooms, seats, selected, form, editing, seatId, seatForm, batch, reason, error, notice,
  busy, loading, readiness, deleteConfirmed, seatDeleteConfirmed } = state
onMounted(state.refresh)
onBeforeUnmount(state.dispose)
const step = ref('basic')
const steps = [{ key: 'basic', label: '基础信息' }, { key: 'opening', label: '开放安排' },
  { key: 'seats', label: '座位管理' }, { key: 'application', label: '申请配置' }]
</script>
<template>
  <section class="csp-card space-admin">
    <h2>教室与座位管理</h2>
    <p v-if="!canManage" role="alert">当前账号没有空间管理权限（SPACE_ADMIN）。</p>
    <template v-else>
      <div class="actions">
        <button :disabled="loading || busy" @click="state.refresh">刷新列表</button>
        <button :disabled="busy" @click="state.newRoom">新增教室</button>
      </div>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <div class="csp-callout">
        <h3>上线配置清单</h3>
        <p>按基础信息、开放安排、座位管理、申请配置逐步完成。空间、时长和审批流程分别保存，各自成功后才生效。</p>
        <ul><li v-for="item in readiness" :key="item.label">
          {{ item.done ? '✓ 已完成' : '○ 待配置' }} · {{ item.label }}
          <span v-if="item.detail">{{ item.detail }}</span>
        </li></ul>
        <button v-if="selected && editing" type="button" @click="step = 'opening'">查看开放安排</button>
      </div>
      <nav class="actions" aria-label="房间配置步骤"><button v-for="item in steps" :key="item.key"
        :aria-pressed="step === item.key" @click="step = item.key">{{ item.label }}</button></nav>
      <p v-if="loading" role="status">加载中…</p>
      <p v-if="!rooms.length && !loading">暂无教室，可以登记新教室。</p>
      <ul class="room-list">
        <li v-for="room in rooms" :key="room.roomId">
          <button :disabled="busy" @click="state.openRoom(room)">{{ room.name }}</button>
          <span>{{ room.location }} · {{ room.departmentId === null ? '校级' : `院系 ${room.departmentId}` }} · {{ room.active ? '启用' : '停用' }}</span>
          <span>类型 {{ room.roomType ?? '未返回' }}</span>
        </li>
      </ul>
      <form v-if="editing" @submit.prevent="state.saveRoom">
        <h2>{{ selected ? `修改教室 #${selected.roomId}` : '登记新教室' }}</h2>
        <fieldset v-show="step === 'basic'" :disabled="busy || loading">
          <legend>基础信息</legend>
          <label>名称 <input v-model="form.name" required maxlength="100" /></label>
          <label>位置 <input v-model="form.location" required maxlength="255" /></label>
          <label>教室类型 <input v-model="form.roomType" list="csp-room-types" maxlength="40" pattern="[A-Z][A-Z0-9_]{0,39}" placeholder="选择或填写类型" :required="!selected" />
            <datalist id="csp-room-types"><option value="GENERAL">普通教室</option><option value="LAB">实验室</option><option value="SEMINAR">讨论室</option></datalist></label>
          <p>审批规则按类型匹配。新教室默认为 GENERAL；可输入1–40字大写标识。</p>
          <label>容量 <input v-model.number="form.capacity" type="number" min="1" required /></label>
          <label>楼层 <input v-model.number="form.floor" type="number" min="1" placeholder="未知可留空" /></label>
          <label>可见范围 <select v-model="form.visibility"><option value="CAMPUS">全校可见</option><option value="DEPARTMENT">所属院系</option></select></label>
          <label>所属院系 <DepartmentPicker v-model="form.departmentId" /></label>
        </fieldset>
        <div v-show="step === 'opening'"><OpeningRulesEditor :rules="form" :disabled="busy || loading" /></div>
        <button v-if="step === 'basic' || step === 'opening'" type="submit" :disabled="busy || loading">{{ busy ? '提交中…' : '保存教室与开放安排' }}</button>
      </form>
      <template v-if="selected && editing && step === 'seats'">
        <h2>教室启停与注销</h2>
        <label>启停原因 <input v-model="reason" :disabled="busy" placeholder="填写本次修改原因" /></label>
        <button :disabled="busy || loading" @click="state.setActive">{{ selected.active ? '停用教室' : '启用教室' }}</button>
        <p>注销前必须先停用所有座位。注销保留历史，当前页面不能恢复。</p>
        <label><input v-model="deleteConfirmed" type="checkbox" :disabled="busy" /> 确认注销 {{ selected.name }}</label>
        <button :disabled="!deleteConfirmed || busy || loading" @click="state.deleteRoom">注销教室</button>
        <h2>座位管理</h2>
        <p>全局编号必须唯一，改号后旧全局号不复用。旧编号保留；待登记座位需要明确填写全局编号。</p>
        <ul class="seat-list">
          <li v-for="seat in seats" :key="seat.seatId">
            <strong>{{ seat.seatNo ?? '待登记全局编号' }}</strong>
            <span>旧编号 {{ seat.legacySeatNo }} · {{ seat.powerSocketType }} · {{ seat.active ? '启用' : '停用' }}</span>
            <button :disabled="busy" @click="state.editSeat(seat)">修改座位</button>
          </li>
        </ul>
        <form v-if="seatId" @submit.prevent="state.saveSeat">
          <fieldset :disabled="busy || loading">
            <legend>修改座位 #{{ seatId }}</legend>
            <label>全局编号 <input v-model="seatForm.seatNo" required maxlength="64" /></label>
            <label>插座 <select v-model="seatForm.powerSocketType"><option>FIXED</option><option>RAIL</option><option>NONE</option></select></label>
            <label><input v-model="seatForm.active" type="checkbox" /> 启用座位</label>
            <button type="submit">保存座位</button>
          </fieldset>
        </form>
        <div v-if="seatId" class="seat-retirement">
          <h3>注销座位 #{{ seatId }}</h3>
          <p>注销后座位从当前查询中移除，页面不能恢复；旧编号、全局编号与历史记录保留且不复用。</p>
          <p>注销不会自动取消已有预约或工单；已有预约的后续处理与补偿需另行协调。</p>
          <label><input v-model="seatDeleteConfirmed" type="checkbox" :disabled="busy || loading" /> 确认注销座位 #{{ seatId }}</label>
          <button :disabled="!seatDeleteConfirmed || busy || loading" @click="state.deleteSeat">注销座位</button>
        </div>
        <form @submit.prevent="state.registerSeats">
          <label class="batch-label">批量登记座位 <textarea v-model="batch" :disabled="busy" rows="5" placeholder="LIB-A01,FIXED&#10;LIB-A02,RAIL" /></label>
          <p>每行：全局编号,插座类型（FIXED 固定 / RAIL 轨道 / NONE 无）。整批成功或全部回滚。</p>
          <button type="submit" :disabled="busy || loading">登记整批座位</button>
        </form>
      </template>
      <RoomLaunchPanel v-if="selected && editing && step === 'application'" :key="selected.roomId" :room="selected" />
      <p v-if="editing && !selected && (step === 'seats' || step === 'application')" role="status">请先保存新教室的基础信息，再配置座位与申请。</p>
    </template>
  </section>
</template>
<style scoped>
.space-admin { background: white; padding: 24px; border: 1px solid var(--csp-border); border-radius: 12px; }
.space-admin h1 { font-size: 19px; margin-top: 0; }
.space-admin button { border: 1px solid var(--csp-border); border-radius: 8px; background: #fff; color: var(--csp-accent); padding: 9px 14px; }
.space-admin input, .space-admin select, .space-admin textarea { border-color: var(--csp-border); border-radius: 8px; background: #fbfcfb; padding: 9px 12px; }
.space-admin li { padding: 14px 0; }
.space-admin fieldset { border-color: var(--csp-border); border-radius: 10px; background: #f8faf9; }
@media (max-width: 500px) { .space-admin { padding: 16px; } }
.space-admin { max-width: 1100px; margin: 0 auto; overflow-wrap: anywhere; }
.actions { display: flex; flex-wrap: wrap; gap: .5rem; }
.error { color: #b91c1c; }
fieldset { min-width: 0; border: 1px solid #cbd5e1; border-radius: 8px; padding: 1rem; }
label { display: inline-flex; flex-wrap: wrap; align-items: center; gap: .5rem; margin: .4rem; }
input, select, textarea { padding: .45rem; border: 1px solid #94a3b8; border-radius: 4px; max-width: 100%; min-width: 0; }
input[type=number] { width: 8rem; }
button { padding: .5rem .75rem; margin: .2rem; cursor: pointer; }
button:disabled { cursor: default; opacity: .6; }
ul { padding: 0; list-style: none; }
li { display: flex; flex-wrap: wrap; align-items: center; gap: .5rem; border-bottom: 1px solid #e2e8f0; padding: .6rem 0; }
form { margin: 1rem 0; }
.batch-label { display: flex; align-items: stretch; flex-direction: column; }
@media (max-width: 500px) { label { display: flex; } label > input:not([type=checkbox]), label > select { width: 100%; } }
</style>
