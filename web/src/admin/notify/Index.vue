<script setup lang="ts">
/**
 * 通知中心（管理端）
 *
 * Owner: G3（P6）｜ 路由: /admin/notify
 * 后端：d-notify，契约 contracts/d-notify.v1.yaml
 *
 * 本页由两个面板组成，覆盖 d-notify 的全部 9 个契约操作：
 *   MessagePanel  —— 消息列表 / 详情 / 取消未发送的定时通知
 *   TemplatePanel —— 模板列表 / 详情 / 新建 / 修改
 * 页面顶部另行展示渠道可用性（GET /channels），供判断哪个 channel 真的能用。
 *
 * 为什么把模板与消息放同一页：模板修改立即影响后续发送（服务端不缓存），
 * 并排看才能理解"改了模板之后发出去的是什么"。
 */
import { onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { http } from '@/shared/api/http'
import MessagePanel from './MessagePanel.vue'
import TemplatePanel from './TemplatePanel.vue'
import type { ChannelInfo } from './types'

const tab = ref<'messages' | 'templates'>('messages')
const route = useRoute()
watch(() => [route?.query.bizKey, route?.query.businessKind], filters => {
  if (filters.some(value => typeof value === 'string')) tab.value = 'messages'
})
const channels = ref<ChannelInfo[]>([])

async function loadChannels() {
  try {
    channels.value = await http.get<ChannelInfo[]>('/api/d/notify/v1/channels')
  } catch {
    // 渠道列表只用于提示，取不到不阻断页面主流程
    channels.value = []
  }
}

onMounted(loadChannels)
</script>

<template>
  <section class="csp-card">
    <div class="head">
      <h2 class="head__title">通知中心</h2>
      <div v-if="channels.length" class="chips">
        <span class="chips__label">渠道可用性</span>
        <span
          v-for="c in channels"
          :key="c.channel"
          class="chip"
          :class="c.enabled ? 'chip--ok' : 'chip--off'"
          :title="c.enabled ? '可用' : '未启用或尚未实现'"
        >
          {{ c.channel }}<span class="chip__pri">·{{ c.priority }}</span>
        </span>
      </div>
    </div>

    <nav class="tabs">
      <button
        class="tabs__btn"
        :class="{ 'tabs__btn--on': tab === 'messages' }"
        @click="tab = 'messages'"
      >
        发送记录
      </button>
      <button
        class="tabs__btn"
        :class="{ 'tabs__btn--on': tab === 'templates' }"
        @click="tab = 'templates'"
      >
        模板管理
      </button>
    </nav>

    <!-- v-show 而非 v-if：切换 Tab 不丢失已加载的数据与筛选状态 -->
    <MessagePanel v-show="tab === 'messages'" />
    <TemplatePanel v-show="tab === 'templates'" />
  </section>
</template>

<style scoped>
.head {
  display: flex;
  align-items: center;
  gap: 1rem;
  flex-wrap: wrap;
  margin-bottom: 0.75rem;
}

.head__title {
  margin: 0;
  font-size: 16px;
  font-weight: 500;
}

.chips {
  display: flex;
  align-items: center;
  gap: 0.375rem;
  margin-left: auto;
  flex-wrap: wrap;
}

.chips__label {
  font-size: 12px;
  color: var(--csp-text-muted);
}

.chip {
  padding: 1px 7px;
  border-radius: 10px;
  font-size: 12px;
  border: 1px solid var(--csp-border);
}

.chip--ok {
  background: var(--csp-success-weak);
  color: var(--csp-success);
  border-color: transparent;
}

.chip--off {
  color: var(--csp-text-muted);
  text-decoration: line-through;
}

.chip__pri {
  opacity: 0.65;
}

.tabs {
  display: flex;
  gap: 0.25rem;
  border-bottom: 1px solid var(--csp-border);
  margin-bottom: 0.75rem;
}

.tabs__btn {
  padding: 0.4rem 0.9rem;
  border: none;
  background: none;
  font-size: 14px;
  color: var(--csp-text-muted);
  cursor: pointer;
  border-bottom: 2px solid transparent;
}

.tabs__btn--on {
  color: var(--csp-accent);
  border-bottom-color: var(--csp-accent);
}
</style>
