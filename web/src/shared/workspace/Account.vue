<script setup lang="ts">
import { identitySession } from '@/shared/auth/session'
import { workspaces } from '@/shared/auth/policy'
const profile = identitySession.profile
</script>
<template>
  <section v-if="profile" class="csp-card account-page">
    <h2>{{ profile.displayName }}</h2><p>登录账号：{{ profile.username }}</p>
    <p>院系资料：{{ profile.departmentId ? '已登记' : '待管理员核验' }}</p>
    <p>可用工作台：{{ workspaces(profile).map(v => v.label).join('、') }}</p>
    <div class="csp-callout"><strong>校园身份与权限</strong><p>自主注册开通普通学生账号。院系与教师、审批、维修等权限由校园管理员核验后配置，请联系项目管理员提供账号和院系证明。</p></div>
    <h3>登录帮助</h3><p>忘记密码或账号信息有误时，请联系管理员核验并处理。当前系统未接入学校统一身份认证和自助找回。</p>
    <RouterLink to="/student/notifications" class="csp-btn">查看我的通知</RouterLink>
  </section>
</template>
