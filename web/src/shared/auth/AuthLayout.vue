<script setup lang="ts">
defineProps<{ registering?: boolean }>()
</script>
<template>
  <div class="auth-layout">
    <aside class="auth-story">
      <RouterLink to="/" class="auth-brand"><span class="auth-brand-mark">C</span><span>校园资源<span class="auth-brand-sub">CAMPUS SPACE</span></span></RouterLink>
      <div class="auth-story-copy">
        <span class="auth-eyebrow">让校园生活，从容一点</span>
        <h1>留一处专注，<br />让每个计划<br /><em>都有空间。</em></h1>
        <p>找一个自习座位，申请一间教室，<br />让报修与进度都触手可及。</p>
        <div class="auth-features"><span>01 / 自习预约</span><span>02 / 教室申请</span><span>03 / 校园报修</span></div>
      </div>
      <div class="auth-space" aria-hidden="true"><div class="auth-space-window"></div><div class="auth-space-desk"></div><div class="auth-space-seat"></div><span>YOUR NEXT GOOD IDEA STARTS HERE.</span></div>
    </aside>
    <section class="auth-form-side">
      <div class="auth-top"><span>{{ registering ? '已经有账号？' : '第一次来到这里？' }}</span><RouterLink :to="registering ? '/login' : '/register'">{{ registering ? '立即登录' : '创建账号' }} <span aria-hidden="true">↗</span></RouterLink></div>
      <div class="auth-form-card"><slot /></div>
      <p class="auth-foot">校园资源服务平台 · 让学习与协作更简单</p>
    </section>
  </div>
</template>
