<script setup lang="ts">
// 占位页 —— RBAC 角色权限管理
//
// Owner: G2（P4）
// 路由: /admin/identity
//
// 实现时请遵循：
//   1. 后端调用统一走 @/shared/api/http（自动带 X-Request-Id 并统一展开错误结构）
//      ★ 写操作（POST/PUT/PATCH/DELETE）必须显式传 idempotencyKey，否则客户端直接抛错；
//        一次用户意图只生成一个键（打开表单时生成并 ref 住），不要每次点击现生成
//   2. 学生端页面必须响应式，375px 宽度下可用（REQ-M1-013）
//   3. 调用路径以 /api/<服务>/v1/... 开头（docs/02 §1.1）
</script>

<template>
  <section class="csp-card">
    <div class="csp-placeholder">
      <div class="csp-placeholder__title">RBAC 角色权限管理</div>
      <div>此页面尚未实现，等待 owner 填充。</div>
      <span class="csp-placeholder__owner">Owner：G2（P4）</span>
    </div>
  </section>
</template>
