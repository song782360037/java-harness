<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  browserBridge,
  embeddedBrowserState,
  interruptBrowserControl,
  type EmbeddedBrowserTab,
} from './browserControl'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  width: number
  occluded: boolean
}>()

const emit = defineEmits<{
  close: []
  'update:width': [value: number]
  openSettings: []
}>()

const MIN_WIDTH = 380
const bridge = browserBridge()
const state = embeddedBrowserState
const viewportSlot = ref<HTMLElement>()
const addressInput = ref('')
const addressFocused = ref(false)
const handoffNote = ref('')
const busyAction = ref(false)
const dragPreview = ref('')
const dragging = ref(false)
let dragStartX = 0
let dragStartWidth = 0
let resizeObserver: ResizeObserver | null = null
let boundsRaf = 0

const activeTab = computed<EmbeddedBrowserTab | null>(
  () => state.value.tabs.find(tab => tab.id === state.value.activeTabId) ?? state.value.tabs[0] ?? null,
)
const isBlankWelcome = computed(() => {
  if (!bridge) return false
  const tab = activeTab.value
  return !tab || (!tab.loading && (!tab.url || tab.url === 'about:blank'))
})
const effectiveOccluded = computed(() => props.occluded || isBlankWelcome.value)

watch(
  () => activeTab.value?.url,
  url => {
    if (!addressFocused.value) {
      addressInput.value = !url || url === 'about:blank' ? '' : url
    }
  },
  { immediate: true },
)

function maxPanelWidth(): number {
  return Math.max(MIN_WIDTH, Math.round(window.innerWidth * 0.65))
}

function scheduleBoundsSync() {
  if (!bridge || dragging.value) return
  if (boundsRaf) cancelAnimationFrame(boundsRaf)
  boundsRaf = requestAnimationFrame(() => {
    boundsRaf = 0
    syncBoundsNow()
  })
}

function syncBoundsNow() {
  if (!bridge || !viewportSlot.value) return
  const rect = viewportSlot.value.getBoundingClientRect()
  if (rect.width <= 0 || rect.height <= 0) return
  void bridge.setBounds({
    x: Math.round(rect.left),
    y: Math.round(rect.top),
    width: Math.round(rect.width),
    height: Math.round(rect.height),
  })
}

watch(
  effectiveOccluded,
  value => {
    if (!bridge) return
    void bridge.setOccluded(value)
    if (!value) {
      void nextTick(scheduleBoundsSync)
    }
  },
  { immediate: true },
)

watch(() => props.width, () => scheduleBoundsSync())

async function startResize(event: PointerEvent) {
  dragging.value = true
  dragStartX = event.clientX
  dragStartWidth = props.width
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
  if (bridge && !effectiveOccluded.value) {
    try {
      const res = await bridge.setDragging(true)
      dragPreview.value = res?.preview || ''
    } catch { /* ignore */ }
  }
}

function onResizeMove(event: PointerEvent) {
  if (!dragging.value) return
  const next = Math.max(MIN_WIDTH, Math.min(maxPanelWidth(), dragStartWidth + (dragStartX - event.clientX)))
  emit('update:width', Math.round(next))
}

async function stopResize(event: PointerEvent) {
  if (!dragging.value) return
  dragging.value = false
  try { (event.currentTarget as HTMLElement).releasePointerCapture(event.pointerId) } catch { /* ignore */ }
  await nextTick()
  syncBoundsNow()
  if (bridge) {
    await bridge.setDragging(false).catch(() => {})
  }
  dragPreview.value = ''
}

async function navigateTo(raw?: string) {
  if (!bridge) return
  const target = (raw ?? addressInput.value).trim()
  if (!target) return
  busyAction.value = true
  try {
    await bridge.navigate({ tabId: activeTab.value?.id, url: target })
    addressFocused.value = false
    await nextTick()
    syncBoundsNow()
  } finally {
    busyAction.value = false
  }
}

async function openNewTab(url = 'about:blank') {
  if (!bridge) return
  await bridge.openTab({ url })
  await nextTick()
  scheduleBoundsSync()
}

async function selectTab(tabId: string) {
  if (!bridge) return
  await bridge.focusTab(tabId)
  await nextTick()
  scheduleBoundsSync()
}

async function closeTab(tabId: string) {
  if (!bridge) return
  await bridge.closeTab(tabId)
}

async function takeOverCurrent() {
  if (!bridge || !activeTab.value) return
  await bridge.takeOver(activeTab.value.id)
}

async function stopAiBrowser() {
  await interruptBrowserControl().catch(() => {})
  if (bridge && activeTab.value) {
    await bridge.takeOver(activeTab.value.id).catch(() => {})
  }
}

async function resolveHandoff(resumed: boolean) {
  if (!bridge || !activeTab.value) return
  const note = handoffNote.value.trim()
  handoffNote.value = ''
  await bridge.resolveHandoff({
    handoffId: activeTab.value.handoffId || activeTab.value.id,
    resumed,
    note,
  })
}

function quickOpen(url: string) {
  addressInput.value = url
  void navigateTo(url)
}

onMounted(async () => {
  if (!bridge) return
  await bridge.setPanelOpen(true).catch(() => {})
  await bridge.setOccluded(effectiveOccluded.value).catch(() => {})
  if (viewportSlot.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => scheduleBoundsSync())
    resizeObserver.observe(viewportSlot.value)
  }
  window.addEventListener('resize', scheduleBoundsSync)
  await nextTick()
  scheduleBoundsSync()
})

onUnmounted(() => {
  if (boundsRaf) cancelAnimationFrame(boundsRaf)
  resizeObserver?.disconnect()
  resizeObserver = null
  window.removeEventListener('resize', scheduleBoundsSync)
  if (bridge) {
    void bridge.setPanelOpen(false).catch(() => {})
  }
})
</script>

<template>
  <aside class="browser-panel" :style="{ width: `${width}px` }" aria-label="内置浏览器">
    <div
      class="browser-resize-handle"
      role="separator"
      aria-orientation="vertical"
      aria-label="调整内置浏览器宽度"
      @pointerdown="startResize"
      @pointermove="onResizeMove"
      @pointerup="stopResize"
      @pointercancel="stopResize"
    />

    <header class="browser-tabbar">
      <div class="browser-tabs" role="tablist" aria-label="浏览器标签页">
        <button
          v-for="tab in state.tabs"
          :key="tab.id"
          type="button"
          role="tab"
          class="browser-tab"
          :class="{
            active: tab.id === activeTab?.id,
            'is-ai': tab.controlState === 'AI_DRIVING',
            'is-waiting': tab.controlState === 'WAITING_USER',
          }"
          :aria-selected="tab.id === activeTab?.id"
          :title="`${tab.title || '新标签页'}\n${tab.url}`"
          @click="selectTab(tab.id)"
        >
          <span
            v-if="tab.controlState === 'AI_DRIVING' || tab.controlState === 'WAITING_USER'"
            class="browser-tab-dot"
            :class="{ waiting: tab.controlState === 'WAITING_USER' }"
            aria-hidden="true"
          />
          <img v-else-if="tab.favicon" :src="tab.favicon" class="browser-tab-favicon" alt="" />
          <UiIcon v-else name="globe" :size="13" />
          <span class="browser-tab-title">{{ tab.title || '新标签页' }}</span>
          <span
            v-if="tab.openedBy === 'ai'"
            class="browser-tab-badge"
            title="由 AI 打开的标签页"
          >AI</span>
          <span
            class="browser-tab-close"
            role="button"
            tabindex="-1"
            aria-label="关闭标签页"
            @click.stop="closeTab(tab.id)"
          >
            <UiIcon name="close" :size="11" />
          </span>
        </button>
        <button
          v-if="bridge"
          type="button"
          class="icon-button browser-new-tab"
          aria-label="新建标签页"
          title="新建标签页"
          @click="openNewTab()"
        >
          <UiIcon name="plus" :size="14" />
        </button>
      </div>
      <div class="browser-window-actions">
        <button
          type="button"
          class="icon-button"
          aria-label="内置浏览器设置"
          title="内置浏览器设置"
          @click="emit('openSettings')"
        >
          <UiIcon name="settings" :size="14" />
        </button>
        <button
          type="button"
          class="icon-button"
          aria-label="收起内置浏览器"
          title="收起内置浏览器（保持后台运行）"
          @click="emit('close')"
        >
          <UiIcon name="close" :size="15" />
        </button>
      </div>
    </header>

    <div class="browser-toolbar">
      <div class="browser-nav-buttons">
        <button
          type="button"
          class="icon-button"
          :disabled="!bridge || !activeTab?.canGoBack"
          aria-label="后退"
          title="后退"
          @click="bridge?.goBack(activeTab?.id)"
        >
          <UiIcon name="back" :size="14" />
        </button>
        <button
          type="button"
          class="icon-button browser-forward-btn"
          :disabled="!bridge || !activeTab?.canGoForward"
          aria-label="前进"
          title="前进"
          @click="bridge?.goForward(activeTab?.id)"
        >
          <UiIcon name="back" :size="14" />
        </button>
        <button
          type="button"
          class="icon-button"
          :disabled="!bridge || !activeTab"
          :aria-label="activeTab?.loading ? '停止加载' : '刷新'"
          :title="activeTab?.loading ? '停止加载' : '刷新'"
          @click="bridge?.reload(activeTab?.id)"
        >
          <UiIcon :name="activeTab?.loading ? 'close' : 'refresh'" :size="14" />
        </button>
      </div>

      <form class="browser-address-form" @submit.prevent="navigateTo()">
        <input
          v-model="addressInput"
          type="text"
          class="browser-address-input"
          :disabled="!bridge"
          placeholder="输入网址、localhost:端口、file:/// 本地 HTML 或搜索词…"
          spellcheck="false"
          @focus="addressFocused = true; ($event.target as HTMLInputElement).select()"
          @blur="addressFocused = false"
        />
      </form>

      <div class="browser-tool-actions">
        <button
          type="button"
          class="icon-button"
          :disabled="!bridge || !activeTab"
          aria-label="打开开发者工具"
          title="开发者工具（DevTools）"
          @click="bridge?.openDevTools(activeTab?.id)"
        >
          <UiIcon name="code" :size="14" />
        </button>
        <button
          type="button"
          class="icon-button"
          :disabled="!bridge || !activeTab || !/^https?:\/\//i.test(activeTab.url)"
          aria-label="在系统默认浏览器中打开"
          title="在外部浏览器中打开"
          @click="bridge?.openExternal(activeTab?.id)"
        >
          <UiIcon name="external" :size="14" />
        </button>
      </div>
    </div>

    <div
      v-if="activeTab?.controlState === 'AI_DRIVING'"
      class="browser-control-bar is-driving"
      role="status"
      aria-live="polite"
    >
      <div class="browser-control-copy">
        <span class="browser-live-dot" aria-hidden="true" />
        <strong>AI 正在操作当前标签页</strong>
        <span v-if="activeTab.activeAction" class="browser-control-action">{{ activeTab.activeAction }}</span>
      </div>
      <div class="browser-control-actions">
        <button type="button" class="browser-bar-btn" @click="takeOverCurrent">接管</button>
        <button type="button" class="browser-bar-btn is-danger" @click="stopAiBrowser">停止</button>
      </div>
    </div>

    <div
      v-else-if="activeTab?.controlState === 'WAITING_USER'"
      class="browser-control-bar is-waiting"
      role="status"
      aria-live="polite"
    >
      <div class="browser-handoff-copy">
        <div class="browser-control-copy">
          <UiIcon name="shield" :size="14" />
          <strong>AI 请求你协助操作</strong>
        </div>
        <p class="browser-handoff-reason">{{ activeTab.handoffReason }}</p>
      </div>
      <div class="browser-handoff-controls">
        <input
          v-model="handoffNote"
          type="text"
          class="browser-handoff-note"
          placeholder="可选：补充说明（如已登录）"
          @keydown.enter.prevent="resolveHandoff(true)"
        />
        <button type="button" class="browser-bar-btn is-primary" @click="resolveHandoff(true)">我已完成，交还 AI</button>
        <button type="button" class="browser-bar-btn" @click="resolveHandoff(false)">取消</button>
      </div>
    </div>

    <div
      v-else-if="activeTab?.controlState === 'USER_TOOK_OVER'"
      class="browser-control-bar is-takeover"
      role="status"
    >
      <div class="browser-control-copy">
        <UiIcon name="check" :size="14" />
        <span>你已接管当前标签页，AI 操作已停止</span>
      </div>
    </div>

    <div ref="viewportSlot" class="browser-viewport-slot">
      <img v-if="dragging && dragPreview" :src="dragPreview" class="browser-drag-preview" alt="" />
      <div v-else-if="!bridge" class="browser-empty-state">
        <UiIcon name="globe" :size="28" />
        <h3>桌面客户端专属内置浏览器</h3>
        <p>内置 Chromium 浏览器与原生 CDP 自动化运行在 Electron 桌面端中。使用 Java Harness 桌面客户端启动后即可在右侧分屏实时浏览并与 AI 协同操作。</p>
      </div>
      <div v-else-if="isBlankWelcome" class="browser-empty-state">
        <UiIcon name="globe" :size="28" />
        <h3>AI / 人机共享内置浏览器</h3>
        <p>独立持久化登录态，支持与 AI 并行浏览、预览本地 <code>file://</code> HTML、调试 <code>localhost</code> 开发服务，点击页面可随时接管。</p>
        <div class="browser-quick-links">
          <button type="button" @click="quickOpen('http://localhost:5173')">localhost:5173</button>
          <button type="button" @click="quickOpen('http://localhost:3000')">localhost:3000</button>
          <button type="button" @click="quickOpen('https://github.com')">GitHub</button>
        </div>
      </div>
    </div>
  </aside>
</template>
