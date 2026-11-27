<script setup lang="ts">
withDefaults(defineProps<{ name?: string }>(), { name: 'grid' })
const paths: Record<string, string> = {
  grid: 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
  calendar: 'M5 5h14v16H5z M8 2v6 M16 2v6 M5 10h14 M9 14h2 M14 14h2 M9 17h2',
  list: 'M8 6h13 M8 12h13 M8 18h13 M3 6h1 M3 12h1 M3 18h1',
  room: 'M4 21V3h12v18 M2 21h20 M16 6h4v15 M11 12h1',
  tool: 'M14 4a6 6 0 0 0-7 7L2 16l6 6 5-5a6 6 0 0 0 7-7l-4 4-4-4z',
  bell: 'M5 17h14l-2-3V9a5 5 0 0 0-10 0v5z M10 21h4',
  shield: 'M12 2l8 4v6c0 5-8 10-8 10S4 17 4 12V6z M8 12l3 3 5-6',
  chart: 'M4 3v18h17 M8 16v-5 M13 16V6 M18 16v-8',
  history: 'M3 11a9 9 0 1 1 3 8 M3 4v7h7 M12 7v6l4 2',
  user: 'M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a8 8 0 0 1 16 0v2',
  menu: 'M4 6h16 M4 12h16 M4 18h16',
}
</script>
<template>
  <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="paths[name] || paths.grid" /></svg>
</template>
