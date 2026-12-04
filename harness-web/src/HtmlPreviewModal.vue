<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import HtmlPreviewFrame from './HtmlPreviewFrame.vue'
import { downloadHtmlFile } from './htmlPreview'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  html: string
  title?: string
}>()

const emit = defineEmits<{
  close: []
}>()

const mode = ref<'preview' | 'source'>('preview')
const reloadKey = ref(0)
const copied = ref(false)
let copyTimer: ReturnType<typeof setTimeout> | undefined

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    emit('close')
  }
}

async function copyHtml() {
  try {
    await navigator.clipboard.writeText(props.html)
    copied.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copied.value = false }, 1600)
  } catch { /* ignore */ }
}

onMounted(() => window.addEventListener('keydown', onKeydown, true))
onUnmounted(() => {
  window.removeEventListener('keydown', onKeydown, true)
  clearTimeout(copyTimer)
})
</script>

<template>
  <Teleport to="body">
    <div class="html-preview-scrim" role="dialog" aria-modal="true" :aria-label="title || 'HTML 预览'" @click.self="emit('close')">
      <div class="html-preview-dialog">
        <header class="html-preview-head">
          <div class="html-preview-title">
            <UiIcon name="globe" :size="15" />
            <strong>{{ title || 'HTML 预览' }}</strong>
          </div>
          <div class="html-preview-actions">
            <button
              type="button"
              class="html-preview-btn"
              :class="{ active: mode === 'preview' }"
              @click="mode = mode === 'preview' ? 'source' : 'preview'"
            >
              {{ mode === 'preview' ? '查看源码' : '页面预览' }}
            </button>
            <button
              v-if="mode === 'preview'"
              type="button"
              class="html-preview-btn"
              title="重新加载预览"
              @click="reloadKey += 1"
            >
              <UiIcon name="refresh" :size="12" />
              <span>重载</span>
            </button>
            <button type="button" class="html-preview-btn" @click="copyHtml">
              <UiIcon :name="copied ? 'check' : 'copy'" :size="12" />
              <span>{{ copied ? '已复制' : '复制' }}</span>
            </button>
            <button
              type="button"
              class="html-preview-btn"
              @click="downloadHtmlFile(title || 'preview.html', html)"
            >
              <UiIcon name="download" :size="12" />
              <span>下载</span>
            </button>
            <button type="button" class="icon-button" aria-label="关闭预览" title="关闭" @click="emit('close')">
              <UiIcon name="close" :size="15" />
            </button>
          </div>
        </header>
        <div v-if="mode === 'preview'" class="html-preview-stage">
          <HtmlPreviewFrame :html="html" :title="title || 'HTML 预览'" :reload-key="reloadKey" />
        </div>
        <pre v-else class="html-preview-source"><code>{{ html }}</code></pre>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.html-preview-scrim {
  position: fixed;
  inset: 0;
  z-index: 260;
  background: var(--scrim);
  backdrop-filter: blur(3px);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
}
.html-preview-dialog {
  width: min(1040px, calc(100vw - 32px));
  height: min(760px, calc(100vh - 48px));
  display: flex;
  flex-direction: column;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
  color: var(--text);
  box-shadow: var(--popover-shadow);
  overflow: hidden;
}
.html-preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px 8px 14px;
  border-bottom: 0.5px solid var(--border);
  background: var(--subtle);
  flex-shrink: 0;
}
.html-preview-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  font-size: var(--font-caption);
}
.html-preview-title strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 560;
}
.html-preview-actions {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}
.html-preview-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 26px;
  height: 26px;
  padding: 0 9px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--surface);
  color: var(--muted);
  font-size: var(--font-caption);
  cursor: pointer;
}
.html-preview-btn:hover {
  color: var(--text);
  border-color: var(--border-strong);
  background: var(--hover);
}
.html-preview-btn.active {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, var(--border));
  background: var(--accent-soft);
}
.html-preview-stage {
  flex: 1;
  min-height: 0;
  background: #ffffff;
}
.html-preview-source {
  flex: 1;
  min-height: 0;
  margin: 0;
  padding: 14px 16px;
  overflow: auto;
  background: var(--code-bg);
  color: var(--text);
  font: var(--font-caption)/1.65 var(--font-mono);
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
