<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { ROOT, describe, query } from './ui'
import Pager from './Pager.vue'
import type { AuditEntry, IdentityChange, Page } from './types'
const props = defineProps<{ mode: 'audit' | 'changes' }>()
const rows = ref<(AuditEntry | IdentityChange)[]>([]), page = ref(0), total = ref(0), loading = ref(false), error = ref('')
const service = ref(''), actor = ref(''), resourceType = ref(''), resourceId = ref(''), from = ref(''), to = ref(''), kind = ref('')
function instant(value: string) { return value ? new Date(value).toISOString() : undefined }
async function load(next = 0) {
  loading.value = true; error.value = ''; page.value = next
  try {
    if (props.mode === 'audit' && from.value && to.value && new Date(from.value) >= new Date(to.value)) throw new Error('结束时间须晚于开始时间。')
    const filters = props.mode === 'audit'
      ? { service: service.value, actorId: actor.value, resourceType: resourceType.value, resourceId: resourceId.value, from: instant(from.value), to: instant(to.value), page: next }
      : { resourceKind: kind.value, resourceId: resourceId.value, page: next }
    const result = await http.get<Page<AuditEntry | IdentityChange>>(ROOT + (props.mode === 'audit' ? '/audit-events' : '/admin/changes') + query(filters))
    rows.value = result.items; total.value = result.total
  } catch (failure) { error.value = describe(failure) }
  finally { loading.value = false }
}
function isAudit(row: AuditEntry | IdentityChange): row is AuditEntry { return 'eventId' in row }
onMounted(() => load())
</script>
<template>
  <section>
    <h2>{{ mode === 'audit' ? '操作审计' : '变更记录' }}</h2>
    <form class="form" @submit.prevent="load()"><fieldset :disabled="loading">
      <template v-if="mode === 'audit'">
        <label>服务<select v-model="service"><option value="">全部服务</option><option v-for="s in ['m1-seat','m2-room','m3-ticket','d-space','d-notify']" :key="s">{{ s }}</option></select></label>
        <label>操作人编号<input v-model="actor" type="number" min="1" step="1" /></label>
        <label>开始时间<input v-model="from" type="datetime-local" /></label><label>结束时间（不含该时刻）<input v-model="to" type="datetime-local" /></label>
        <label>资源类型<input v-model="resourceType" /></label>
      </template>
      <label v-else>变更对象<select v-model="kind"><option value="">全部对象</option><option value="users">用户</option><option value="departments">院系</option><option value="roles">角色及授权</option><option value="permissions">权限</option><option value="service-accounts">服务账号</option></select></label>
      <label>资源编号<input v-model="resourceId" :type="mode === 'changes' ? 'number' : 'text'" min="1" step="1" /></label>
    </fieldset><div class="actions"><button :disabled="loading">查询</button></div></form>
    <p v-if="error" class="error" role="alert">{{ error }}</p><p v-if="loading" role="status">正在加载记录…</p>
    <div class="table-scroll" tabindex="0" aria-label="数据表格，可横向滚动"><table><thead><tr><th>时间</th><th>来源 / 操作人</th><th>操作 / 对象</th><th>变更内容</th></tr></thead><tbody><tr v-for="row in rows" :key="isAudit(row) ? row.eventId : row.id">
      <td>{{ isAudit(row) ? row.occurredAt : row.createdAt }}</td>
      <td>{{ isAudit(row) ? row.service : '身份管理' }}<br /><span class="muted">{{ row.actorId ?? '系统' }}</span></td>
      <td>{{ row.action }}<br /><span class="muted">{{ isAudit(row) ? row.resourceType : row.resourceKind }} · {{ row.resourceId }}</span></td>
      <td><details><summary>查看前后变化</summary><strong>变更前</strong><pre>{{ JSON.stringify(row.before ?? null, null, 2) }}</pre><strong>变更后</strong><pre>{{ JSON.stringify(row.after ?? null, null, 2) }}</pre></details></td>
    </tr><tr v-if="!loading && !rows.length"><td colspan="4">没有匹配的记录</td></tr></tbody></table></div>
    <Pager :page="page" :total="total" :busy="loading" @change="load" />
  </section>
</template>
