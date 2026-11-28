<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
const props = defineProps<{ modelValue: string | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: string | null] }>()
const error = ref(''), source = ref<HTMLImageElement | null>(null), zoom = ref(1), x = ref(50), y = ref(50)
let revision = 0
let sourceURL = ''
function releaseSource() { if (sourceURL) URL.revokeObjectURL(sourceURL); sourceURL = ''; source.value = null }
onBeforeUnmount(() => { revision++; releaseSource() })
async function choose(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0], run = ++revision
  error.value = ''; releaseSource()
  if (!file) return
  if (!['image/png', 'image/jpeg'].includes(file.type) || file.size > 2 * 1024 * 1024) {
    error.value = '请选择不超过2MB的PNG或JPEG图片。'; return
  }
  const url = URL.createObjectURL(file), image = new Image()
  try {
    image.src = url; await image.decode()
    if (run !== revision) return
    sourceURL = url; source.value = image; zoom.value = 1; x.value = y.value = 50
  } catch { error.value = '图片无法读取，请换一张。' }
  finally { if (sourceURL !== url) URL.revokeObjectURL(url) }
}
function crop() {
  const image = source.value
  if (!image) return
  try {
    const edge = Math.min(image.naturalWidth, image.naturalHeight) / zoom.value
    const canvas = document.createElement('canvas'); canvas.width = canvas.height = 256
    const context = canvas.getContext('2d')
    if (!context) throw new Error()
    context.drawImage(image, (image.naturalWidth - edge) * x.value / 100,
      (image.naturalHeight - edge) * y.value / 100, edge, edge, 0, 0, 256, 256)
    const result = canvas.toDataURL('image/jpeg', .82)
    if (result.length > 136560) throw new Error()
    emit('update:modelValue', result); releaseSource(); error.value = ''
  } catch { error.value = '裁剪失败或图片仍过大，请换一张图片。' }
}
</script>
<template>
  <section class="account-avatar-editor">
    <h3>头像（可选）</h3>
    <img v-if="props.modelValue" :src="props.modelValue" alt="当前头像" class="account-avatar" @error="error = '头像无法显示，可移除后重新上传。'" />
    <label>选择头像<input type="file" accept="image/png,image/jpeg" @change="choose" /><small>PNG/JPEG，不超过2MB；裁剪后保存256×256头像。</small></label>
    <div v-if="source" class="avatar-crop">
      <img :src="source.src" alt="待裁剪图片" class="account-avatar" />
      <label>放大<input v-model.number="zoom" type="range" min="1" max="3" step=".1" /></label>
      <label>水平位置<input v-model.number="x" type="range" min="0" max="100" /></label>
      <label>垂直位置<input v-model.number="y" type="range" min="0" max="100" /></label>
      <button type="button" class="csp-btn" @click="crop">应用裁剪</button>
    </div>
    <button v-if="props.modelValue" type="button" class="csp-btn" @click="emit('update:modelValue', null)">移除头像，使用首字头像</button>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>
