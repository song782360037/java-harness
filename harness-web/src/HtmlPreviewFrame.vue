<script setup lang="ts">
import { computed } from 'vue'
import { HTML_PREVIEW_SANDBOX, prepareHtmlForPreview } from './htmlPreview'

const props = defineProps<{
  html: string
  title?: string
  reloadKey?: number
}>()

const srcdoc = computed(() => prepareHtmlForPreview(props.html))
</script>

<template>
  <iframe
    :key="reloadKey ?? 0"
    class="html-preview-frame"
    :sandbox="HTML_PREVIEW_SANDBOX"
    referrerpolicy="no-referrer"
    :title="title || 'HTML 预览'"
    :srcdoc="srcdoc"
  ></iframe>
</template>

<style scoped>
.html-preview-frame {
  display: block;
  width: 100%;
  height: 100%;
  border: none;
  background: #ffffff;
}
</style>
