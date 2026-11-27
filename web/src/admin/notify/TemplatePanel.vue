<script setup lang="ts">
/**
 * 模板管理面板（管理端通知中心的一个 Tab）
 *
 * Owner: G3（P6）｜ 契约 contracts/d-notify.v1.yaml
 *
 * 复用后端 4 个模板操作：列表 / 详情 / 新建 / 修改。
 *
 * 为什么模板和消息记录放在同一页：改模板会立即影响后续发送（服务端不缓存），
 * 只有把两者并排看，管理者才能理解"我刚才改的模板会长成什么样"。
 */
import { onMounted, ref } from 'vue'
import { http } from '@/shared/api/http'
import { newRequestKey } from '@/shared/api/request-key'
import { describe, parseVariables, type Template } from './types'

interface TemplateForm {
  code: string
  name: string
  subject: string
  body: string
  variables: string
  enabled: boolean
}

const templates = ref<Template[]>([])
const loading = ref(false)
const editing = ref<Template | null>(null)
const formMode = ref<'create' | 'edit'>('create')
const form = ref<TemplateForm>(blankForm())

const error = ref('')
const notice = ref('')
const saving = ref(false)

/**
 * 幂等键：一次用户意图只生成一个（AGENTS.md R-12 / docs/02 §1.3）。
 *
 * 在打开表单时生成并保持到提交成功，双击或网络重试都复用同一个键，
 * 服务端按「同键重放返回首次结果」避免产生第二个模板。
 * 若在 submit() 里现生成，两次点击就是两个键、两条记录。
 */
const createKey = ref(newRequestKey())
const editKey = ref(newRequestKey())
let submittedIntent: string | undefined

function intentKey(mode: 'create' | 'edit', body: unknown): string {
  const intent = JSON.stringify([mode, form.value.code, body])
  const key = mode === 'create' ? createKey : editKey
  if (submittedIntent !== undefined && submittedIntent !== intent) key.value = newRequestKey()
  submittedIntent = intent
  return key.value
}

function blankForm(): TemplateForm {
  return { code: '', name: '', subject: '', body: '', variables: '', enabled: true }
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    templates.value = await http.get<Template[]>('/api/d/notify/v1/templates')
  } catch (e) {
    error.value = describe(e)
  } finally {
    loading.value = false
  }
}

function resetCreate() {
  formMode.value = 'create'
  editing.value = null
  form.value = blankForm()
  createKey.value = newRequestKey()
  submittedIntent = undefined
}

function startCreate() {
  if (saving.value) return
  resetCreate()
  error.value = ''
  notice.value = ''
}

function startEdit(template: Template) {
  if (saving.value) return
  formMode.value = 'edit'
  editing.value = template
  editKey.value = newRequestKey()
  submittedIntent = undefined
  form.value = {
    code: template.code,
    name: template.name,
    subject: template.subject,
    body: template.body,
    variables: template.variables.join(', '),
    enabled: template.enabled,
  }
  error.value = ''
  notice.value = ''
}

async function submit() {
  if (saving.value) return
  saving.value = true
  error.value = ''
  notice.value = ''
  try {
    const variables = parseVariables(form.value.variables)
    if (formMode.value === 'create') {
      const body = {
        code: form.value.code.trim(),
        name: form.value.name.trim(),
        subject: form.value.subject,
        body: form.value.body,
        variables,
      }
      const created = await http.post<Template>(
        '/api/d/notify/v1/templates',
        body,
        { idempotencyKey: intentKey('create', body) },
      )
      resetCreate()
      notice.value = `模板 ${created.code} 已创建`
    } else {
      // code 是身份，不放进请求体：服务端以路径参数为准
      const body = {
        name: form.value.name.trim(),
        subject: form.value.subject,
        body: form.value.body,
        variables,
        enabled: form.value.enabled,
      }
      const updated = await http.put<Template>(
        `/api/d/notify/v1/templates/${encodeURIComponent(form.value.code)}`,
        body,
        { idempotencyKey: intentKey('edit', body) },
      )
      editing.value = updated
      form.value.enabled = updated.enabled
      editKey.value = newRequestKey()
      submittedIntent = undefined
      notice.value = `模板 ${updated.code} 已更新（${updated.enabled ? '启用' : '停用'}），后续新消息立即生效；已受理的定时消息不受影响`
    }
    await load()
    if (error.value) error.value = `保存已成功，列表刷新失败，请稍后刷新：${error.value}`
  } catch (e) {
    error.value = describe(e)
  } finally {
    saving.value = false
  }
}

onMounted(load)

defineExpose({ reload: load })
</script>

<template>
  <div class="templates">
    <div class="templates__list">
      <div class="templates__bar">
        <span class="muted">共 {{ templates.length }} 个模板</span>
        <button class="csp-btn" :disabled="saving" @click="startCreate">新建模板</button>
      </div>

      <p v-if="error" class="banner banner--error">{{ error }}</p>
      <p v-if="notice" class="banner banner--ok">{{ notice }}</p>

      <p v-if="loading" class="muted">加载中…</p>
      <table v-else class="table">
        <thead>
          <tr>
            <th>模板码</th>
            <th>名称</th>
            <th>变量</th>
            <th>启用</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="t in templates" :key="t.code" :class="{ 'row--active': editing?.code === t.code }">
            <td class="mono">{{ t.code }}</td>
            <td class="ellipsis" :title="t.name">{{ t.name }}</td>
            <td class="mono ellipsis" :title="t.variables.join(', ')">
              {{ t.variables.join(', ') || '—' }}
            </td>
            <td>{{ t.enabled ? '是' : '否' }}</td>
            <td class="actions"><button class="link" :disabled="saving" @click="startEdit(t)">编辑</button></td>
          </tr>
        </tbody>
      </table>
    </div>

    <form class="editor" @submit.prevent="submit">
      <h3 class="editor__title">{{ formMode === 'create' ? '新建模板' : `编辑 ${form.code}` }}</h3>
      <fieldset class="editor__fields" :disabled="saving">

      <label class="field">
        <span>模板码</span>
        <input
          v-model="form.code"
          class="input"
          :disabled="formMode === 'edit'"
          pattern="^[A-Z][A-Z0-9_]{2,63}$"
          placeholder="SEAT_REMIND_BEFORE"
          required
        />
      </label>

      <label class="field">
        <span>名称</span>
        <input v-model="form.name" class="input" maxlength="100" required />
      </label>

      <label class="field">
        <span>标题模板</span>
        <input v-model="form.subject" class="input" maxlength="200" required />
      </label>

      <label class="field">
        <span>正文模板</span>
        <textarea v-model="form.body" class="textarea" rows="5" maxlength="4000" required></textarea>
      </label>

      <label class="field">
        <span>变量清单（逗号分隔，缺失即拒发）</span>
        <input v-model="form.variables" class="input" placeholder="roomName, seatNo, timeFrom, timeTo" />
      </label>

      <div class="editor__actions">
        <button class="csp-btn" type="submit">{{ saving ? '保存中…' : formMode === 'create' ? '创建' : '保存' }}</button>
        <button v-if="formMode === 'edit'" class="csp-btn" type="button" @click="startCreate">取消</button>
      </div>
      <label v-if="formMode === 'edit'" class="hint">
        <input v-model="form.enabled" type="checkbox" />
        启用模板（停用后拒绝新消息，已受理的定时消息继续投递）
      </label>
      </fieldset>

      <p class="hint">
        变量用 <code>${变量名}</code> 占位。改动保存后立即影响后续发送——发送链路每次从数据库读模板，不缓存。
      </p>
    </form>
  </div>
</template>

<style scoped>
.templates {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 380px);
  gap: 1rem;
  align-items: start;
}

@media (max-width: 960px) {
  .templates {
    grid-template-columns: 1fr;
  }
}

.templates__bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.5rem;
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

.row--active {
  background: var(--csp-accent-weak);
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

.editor {
  padding: 0.85rem;
  border: 1px solid var(--csp-border);
  border-radius: var(--csp-radius);
  background: var(--csp-surface);
}

.editor__title {
  margin: 0 0 0.75rem;
  font-size: 14px;
  font-weight: 500;
}

.editor__fields {
  min-width: 0;
  padding: 0;
  margin: 0;
  border: 0;
}

.field {
  display: block;
  margin-bottom: 0.6rem;
}

.field > span {
  display: block;
  font-size: 12px;
  color: var(--csp-text-muted);
  margin-bottom: 0.2rem;
}

.input,
.textarea {
  width: 100%;
  padding: 5px 9px;
  border: 1px solid var(--csp-border);
  border-radius: var(--csp-radius);
  background: var(--csp-bg);
  font-size: 13px;
  font-family: inherit;
  color: var(--csp-text);
}

.textarea {
  resize: vertical;
}

.editor__actions {
  display: flex;
  gap: 0.5rem;
  margin-top: 0.35rem;
}

.hint {
  margin: 0.6rem 0 0;
  font-size: 12px;
  color: var(--csp-text-muted);
  line-height: 1.6;
}

.hint code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  background: rgba(0, 0, 0, 0.05);
  padding: 0 3px;
  border-radius: 3px;
}
</style>
