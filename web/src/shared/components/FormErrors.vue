<script setup lang="ts">
import type { FieldIssue } from '@/shared/forms/validation'
defineProps<{ issues: FieldIssue[] }>()
function focus(id: string) { document.getElementById(id)?.focus() }
</script>
<template>
  <div v-if="issues.length" class="form-errors" role="alert" tabindex="-1">
    <strong>请检查以下内容</strong>
    <ul><li v-for="issue in issues" :key="issue.id">
      <a :href="`#${issue.id}`" @click.prevent="focus(issue.id)">{{ issue.label }}：{{ issue.message }}</a>
    </li></ul>
  </div>
</template>
