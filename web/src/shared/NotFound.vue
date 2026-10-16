<script setup lang="ts">
import { useRoute } from 'vue-router'

const route = useRoute()
</script>

<template>
  <div class="csp-placeholder">
    <div class="csp-placeholder__title">页面不存在</div>
    <div>路径：{{ route.fullPath }}</div>
    <router-link to="/student/seat" class="csp-btn" style="display: inline-block; margin-top: 1rem">
      返回学生端首页
    </router-link>
  </div>
</template>
