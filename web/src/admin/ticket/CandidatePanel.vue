<script setup lang="ts">
import { watch } from 'vue'
import { useTicketCloseout } from './closeout'
const props = defineProps<{ ticketId: number; reassign: boolean }>()
const emit = defineEmits<{ (event: 'changed'): void }>()
const model = useTicketCloseout()
const { candidates, selectedCandidate, busy, error, notice, canDispatch } = model
watch(() => props.ticketId, id => { void model.loadCandidates(id) }, { immediate: true })
async function submit(auto = false) {
  const success = auto ? await model.autoDispatch(props.ticketId, props.reassign)
    : await model.dispatchCandidate(props.ticketId, props.reassign)
  if (success) emit('changed')
}
</script>
<template>
  <section>
    <h4>类别与教室匹配推荐</h4>
    <button class="ta__button" :disabled="busy" @click="model.loadCandidates(ticketId)">刷新候选</button>
    <p class="ta__hint">请选择明确候选；唯一候选可明确请求自动派单。人工用户 ID 派单仍可使用。</p>
    <div class="ta__form">
      <label>维修候选
        <select v-model="selectedCandidate">
          <option value="">请选择人员</option>
          <option v-for="row in candidates" :key="row.userId" :value="String(row.userId)">用户 {{ row.userId }}</option>
        </select>
      </label>
      <button class="ta__button" :disabled="busy || !canDispatch || !selectedCandidate" @click="submit()">确认选择派单</button>
      <button class="ta__button" :disabled="busy || !canDispatch || candidates.length !== 1" @click="submit(true)">明确按唯一候选派单</button>
    </div>
    <p v-if="error" class="ta__error">{{ error }}</p>
    <p v-if="notice" class="ta__ok">{{ notice }}</p>
  </section>
</template>
