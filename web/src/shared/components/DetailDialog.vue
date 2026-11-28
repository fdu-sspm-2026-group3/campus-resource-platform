<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
defineProps<{ title: string }>()
const emit = defineEmits<{ close: [] }>()
const element = ref<HTMLDialogElement | null>(null)
let trigger: HTMLElement | null = null
onMounted(() => {
  trigger = document.activeElement instanceof HTMLElement ? document.activeElement : null
  element.value?.showModal()
})
onBeforeUnmount(() => { element.value?.close(); trigger?.focus() })
function outside(event: MouseEvent) {
  const dialog = element.value
  if (!dialog || event.target !== dialog) return
  const bounds = dialog.getBoundingClientRect()
  if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) emit('close')
}
</script>
<template>
  <dialog ref="element" class="csp-detail-dialog" :aria-label="title"
    @cancel.prevent="emit('close')" @click="outside">
    <header><h2>{{ title }}</h2><button class="csp-btn" type="button" autofocus @click="emit('close')">关闭详情</button></header>
    <slot />
  </dialog>
</template>
<style>
.csp-detail-dialog { width: min(900px, calc(100vw - 24px)); max-height: calc(100dvh - 32px); overflow: auto;
  box-sizing: border-box; border: 1px solid var(--csp-border); border-radius: 18px; padding: 1.25rem; color: var(--csp-text); background: #fff; }
.csp-detail-dialog::backdrop { background: rgb(15 23 42 / 45%); backdrop-filter: blur(3px); }
.csp-detail-dialog > header { display: flex; align-items: center; justify-content: space-between; gap: 1rem;
  position: sticky; top: -1.25rem; background: white; padding: .7rem 0; z-index: 1; }
.csp-detail-dialog > header h2 { margin: 0; font-size: 1.15rem; }
</style>
