<script setup lang="ts">
import { onMounted } from 'vue'
import { useTicketCloseout } from './closeout'
import { categoryLabels, type FaultCategory } from './ticketAdminApi'
import PersonPicker from '@/shared/components/PersonPicker.vue'
import RoomPicker from '@/shared/components/RoomPicker.vue'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import PersonLabel from '@/shared/components/PersonLabel.vue'
const model = useTicketCloseout()
const { canManage, coverages, audits, userId, roomIds, categories, enabled, busy, error, notice } = model
const allCategories = Object.keys(categoryLabels) as FaultCategory[]
onMounted(() => { void model.loadCoverage(); void model.loadAudit() })
</script>

<template>
  <section v-if="canManage" class="ta__panel">
    <h2>维修服务覆盖</h2>
    <p class="ta__hint">选择当前合格维修人员与服务教室；保存时服务再次确认维修资格。</p>
    <div class="ta__form">
      <label>维修人员 <PersonPicker :model-value="userId" permission="TICKET_REPAIR" @update:model-value="userId = String($event)" /></label>
      <label>选择服务教室 <RoomPicker v-model="roomIds" multiple /></label>
      <label><input v-model="enabled" type="checkbox" /> 启用推荐</label>
      <label>服务类别
        <select v-model="categories" multiple>
          <option v-for="category in allCategories" :key="category" :value="category">{{ categoryLabels[category] }}</option>
        </select>
      </label>
      <button class="ta__button" :disabled="busy" @click="model.saveCoverage">保存覆盖</button>
      <button class="ta__button" @click="model.loadCoverage">刷新覆盖</button>
    </div>
    <ul>
      <li v-for="row in coverages" :key="row.userId">
        <PersonLabel :person-id="row.userId" permission="TICKET_REPAIR" /> · {{ row.enabled ? '启用' : '停用' }} ·
        {{ row.categories.map(c => categoryLabels[c]).join('、') }} ·
        <span v-for="room in row.roomIds" :key="room"><RoomLabel :room-id="room" /> </span>
        <button class="ta__link" @click="model.edit(row)">编辑</button>
      </li>
    </ul>
    <h2>集中审计待发</h2>
    <button class="ta__button" @click="model.loadAudit">刷新审计</button>
    <p class="ta__hint">可靠接收后从待发列表移除；待发不影响已保存的工单。</p>
    <label>审计处置原因（5–500字） <input v-model="model.reason.value" maxlength="500" /></label>
    <ul>
      <li v-for="row in audits" :key="row.id">
        {{ row.eventId }} · {{ row.status }} · 尝试 {{ row.attempts }} · {{ row.lastError }}
        <button v-if="row.status === 'DEAD'" class="ta__button" :disabled="busy"
          @click="model.recover('AUDIT', row)">恢复原审计事件</button>
      </li>
    </ul>
    <p v-if="error" class="ta__error">{{ error }}</p>
    <p v-if="notice" class="ta__ok">{{ notice }}</p>
  </section>
</template>
