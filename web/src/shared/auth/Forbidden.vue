<script setup lang="ts">
import { useRoute } from 'vue-router'
const route = useRoute()
</script>
<template>
  <section class="csp-card">
    <h1>当前账号无权访问此功能</h1>
    <p>所需权限：{{ route.query.permission || '该功能的操作权限' }}。</p>
    <p>如需调整权限，请联系平台身份管理员。</p>
    <router-link to="/student/seat">返回学生端</router-link> · <router-link to="/login">切换账号</router-link>
  </section>
</template>
