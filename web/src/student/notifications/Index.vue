<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { identitySession } from '@/shared/auth/session'
import { useNotifications } from './model'
import { notificationPath } from '@/shared/api/notifications'
import RoomLabel from '@/shared/components/RoomLabel.vue'
import { approvalMessage } from './approval-message'
import { ticketMessageTitle } from './ticket-message'
import './notifications.css'
const { items, total, unreadCount, page, unreadOnly, loading, saving, reading, channels, available,
  error, notice, preferenceError, channelError, preferencesLoaded, deliveryEmail, addressError, addressLoaded,
  addressSaving, load, read, savePreferences, saveDeliveryAddress, choosePage, filterUnread } = useNotifications()
const emailEnabled = computed(() => available.value.some(channel => channel.channel === 'EMAIL' && channel.enabled))
const messages = computed(() => items.value.map(item => {
  const approval = approvalMessage(item)
  return { item, approval, title: approval?.title ?? ticketMessageTitle(item) ?? item.subject }
}))
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' })
const targetPath = (target: Parameters<typeof notificationPath>[0]) =>
  notificationPath(target, identitySession.profile.value?.permissions ?? [])
onMounted(() => { void load() })
</script>

<template>
  <main class="notification-center">
    <header>
      <h2>我的通知</h2>
      <p>查看发给你的通知。未读 {{ unreadCount }} 条。</p>
      <p>已读不代表审批、签到或维修已完成，请进入相关业务查看当前进度。</p>
    </header>
    <p v-if="!identitySession.profile.value" role="status">请登录后查看通知。</p>
    <div class="notification-toolbar">
      <label><input v-model="unreadOnly" type="checkbox" @change="filterUnread">只看未读</label>
      <button type="button" :disabled="loading" @click="load">刷新通知</button>
    </div>
    <p v-if="error" role="alert" class="notification-error">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="loading" role="status">正在加载通知…</p>
    <p v-else-if="!items.length && !error">{{ unreadOnly ? '没有未读通知。' : '暂无通知，有业务进度时会在这里显示。' }}
      <button v-if="unreadOnly" type="button" @click="unreadOnly = false; filterUnread()">查看全部通知</button>
      <RouterLink v-else to="/student/home">返回工作台</RouterLink></p>
    <ol class="notification-list">
      <li v-for="{ item, approval, title } in messages" :key="item.messageId">
        <article :aria-label="title">
          <h2>{{ title }}</h2>
          <p v-if="approval" class="notification-body">
            申请 #{{ item.businessTarget?.id }} · <RoomLabel :room-id="approval.roomId" /><br />{{ approval.time }}
          </p>
          <p v-else class="notification-body">{{ item.body }}</p>
          <p class="notification-meta">
            {{ time(item.createdAt) }} · {{ item.readAt ? '已读' : '未读' }} ·
            {{ item.channel === 'EMAIL' ? '邮件' : '站内通知' }}
          </p>
          <p v-if="item.status === 'FAILED'">外部渠道投递未成功，你仍可在此查看通知。</p>
          <RouterLink v-if="targetPath(item.businessTarget)" :to="targetPath(item.businessTarget)!" class="csp-btn csp-btn-primary">查看相关业务 →</RouterLink>
          <button v-if="!item.readAt" type="button" :disabled="reading.includes(item.messageId)"
            @click="read(item)">{{ reading.includes(item.messageId) ? '正在标记…' : '标记已读' }}</button>
        </article>
      </li>
    </ol>
    <nav aria-label="通知分页" class="notification-toolbar">
      <button type="button" :disabled="loading || page === 0" @click="choosePage(page - 1)">上一页</button>
      <span>第 {{ page + 1 }} 页 · 共 {{ total }} 条</span>
      <button type="button" :disabled="loading || (page + 1) * 20 >= total" @click="choosePage(page + 1)">下一页</button>
    </nav>
    <section class="notification-preferences" aria-labelledby="notify-preference-title">
      <h2 id="notify-preference-title">渠道偏好</h2>
      <label for="notify-email">通知接收邮箱</label>
      <input id="notify-email" v-model="deliveryEmail" type="email" autocomplete="email" maxlength="254"
        :disabled="addressSaving || !addressLoaded" :aria-invalid="!!addressError" aria-describedby="notify-email-help">
      <p id="notify-email-help">通知邮箱独立设置，个人中心的邮箱不会自动用于接收通知。
        <span v-if="emailEnabled">要收邮件提醒，请填写可收信的地址，再选择并保存“邮件优先”。清空地址后，自动提醒将改走其他可用渠道。</span>
        <span v-else-if="channelError">暂时读不到邮件渠道状态，请先在站内查看通知。</span>
        <span v-else-if="available.length">邮件提醒当前未启用，请在站内查看通知；也可以先保存地址。</span>
        <span v-else>请先在站内查看通知。</span>
        此地址未经验证，不用于登录或找回密码。</p>
      <p v-if="addressError" role="alert" class="notification-error">{{ addressError }}</p>
      <button type="button" :disabled="addressSaving || !addressLoaded" @click="saveDeliveryAddress">
        {{ addressSaving ? '正在保存…' : '保存通知邮箱' }}
      </button>
      <p v-if="preferenceError" role="alert" class="notification-error">偏好加载失败：{{ preferenceError }} <button @click="load">重新加载</button></p>
      <p v-if="channelError" role="alert" class="notification-error">渠道状态暂不可用：{{ channelError }}</p>
      <p>设置自动通知的优先顺序。不可用渠道会跳过，投递失败时使用后备渠道。</p>
      <label for="notify-preference">优先渠道</label>
      <select id="notify-preference" :disabled="saving || !preferencesLoaded"
        :value="channels[0] ?? 'DEFAULT'"
        @change="channels = ($event.target as HTMLSelectElement).value === 'DEFAULT' ? []
          : ($event.target as HTMLSelectElement).value === 'EMAIL' ? ['EMAIL', 'LOG'] : ['LOG', 'EMAIL']">
        <option value="DEFAULT">使用默认顺序</option>
        <option value="LOG">站内通知优先</option>
        <option v-if="emailEnabled || channels[0] === 'EMAIL'" value="EMAIL" :disabled="!emailEnabled">
          {{ emailEnabled ? '邮件优先' : '邮件优先（当前不可用）' }}
        </option>
      </select>
      <p v-if="emailEnabled">邮件投递失败时仍可在站内查看通知。</p>
      <button type="button" :disabled="saving || !preferencesLoaded || !identitySession.profile.value" @click="savePreferences">
        {{ saving ? '正在保存…' : '保存偏好' }}
      </button>
    </section>
  </main>
</template>
