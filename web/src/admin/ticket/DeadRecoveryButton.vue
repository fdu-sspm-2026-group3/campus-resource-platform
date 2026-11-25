<script setup lang="ts">
import { useTicketCloseout } from './closeout'
import type { OutboxEntry } from './ticketAdminApi'
defineProps<{ row: OutboxEntry }>()
const model = useTicketCloseout()
const { reason, busy, error, notice } = model
</script>
<template>
  <div v-if="model.canManage.value && row.status === 'DEAD'">
    <label>处置原因（5–500字）<input v-model="reason" maxlength="500" /></label>
    <button class="ta__button" :disabled="busy" @click="model.recover('BUSINESS', row)">恢复原外发</button>
    <p v-if="error" class="ta__error">{{ error }}</p>
    <p v-if="notice" class="ta__ok">{{ notice }}</p>
  </div>
</template>
