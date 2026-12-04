<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { resolvedColorScheme } from '../theme'
import UiIcon from '../UiIcon.vue'
import type { BotMiniAppBundle, BotMiniAppVersion } from '../bots/api'
import { lanApi, LanUnauthorizedError } from './lanApi'

const props = defineProps<{
  bundle: BotMiniAppBundle
}>()

const emit = defineEmits<{
  close: []
  editInChat: [appId: string, appName: string]
  sendFromApp: [prompt: string, appId: string]
  bundleUpdated: [bundle: BotMiniAppBundle]
  refresh: []
  unauthorized: []
}>()

const previewAppBundle = ref<BotMiniAppBundle | null>(null)
const appVersionsOpen = ref(false)
const appFrameRef = ref<HTMLIFrameElement | null>(null)
const appReloadNonce = ref(0)
const appPageError = ref('')
const appFlash = ref('')
const appLatestData = ref<unknown>(props.bundle.data)

const activeAppBundle = computed(() => previewAppBundle.value ?? props.bundle)
const shownAppVersion = computed(() => activeAppBundle.value.shownVersion ?? activeAppBundle.value.app.version ?? 1)
const isPreviewingOldApp = computed(
  () => !!previewAppBundle.value && shownAppVersion.value !== props.bundle.app.version,
)
const sortedAppVersions = computed<BotMiniAppVersion[]>(() =>
  [...(props.bundle.versions ?? [])].sort((a, b) => b.version - a.version),
)
const appFrameKey = computed(() => `${props.bundle.app.id}-${shownAppVersion.value}-${appReloadNonce.value}`)
const appFrameHtml = ref(activeAppBundle.value.html)
let lastSyncedDataJson = safeStringify(props.bundle.data)

function safeStringify(value: unknown): string {
  try {
    return JSON.stringify(value ?? null)
  } catch {
    return ''
  }
}

watch(appFrameKey, () => {
  appFrameHtml.value = activeAppBundle.value.html
  appPageError.value = ''
})

watch(
  () => props.bundle,
  (next, prev) => {
    appLatestData.value = next.data
    if (!prev || next.app.id !== prev.app.id || next.app.version !== prev.app.version) {
      previewAppBundle.value = null
      appVersionsOpen.value = false
      appPageError.value = ''
      lastSyncedDataJson = safeStringify(next.data)
      return
    }
    const serialized = safeStringify(next.data)
    if (serialized && serialized === lastSyncedDataJson) return
    lastSyncedDataJson = serialized
    pushDataToAppFrame(next.data)
  },
)

function flashApp(message: string) {
  appFlash.value = message
  setTimeout(() => {
    if (appFlash.value === message) appFlash.value = ''
  }, 2000)
}

function handleAuth(err: unknown): boolean {
  if (err instanceof LanUnauthorizedError) {
    emit('unauthorized')
    return true
  }
  return false
}

function formatTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function pushDataToAppFrame(data: unknown) {
  appFrameRef.value?.contentWindow?.postMessage({ source: 'harness-host', type: 'data', data }, '*')
}

function pushThemeToAppFrame() {
  appFrameRef.value?.contentWindow?.postMessage({ source: 'harness-host', type: 'theme', scheme: resolvedColorScheme.value }, '*')
}

function onAppFrameLoad() {
  pushDataToAppFrame(appLatestData.value)
  pushThemeToAppFrame()
}

watch(resolvedColorScheme, () => { pushThemeToAppFrame() })

async function selectAppVersion(version: number) {
  appVersionsOpen.value = false
  appPageError.value = ''
  if (version === props.bundle.app.version) {
    previewAppBundle.value = null
    return
  }
  try {
    previewAppBundle.value = await lanApi.miniAppVersion(props.bundle.app.id, version)
  } catch (err) {
    if (!handleAuth(err)) flashApp(err instanceof Error ? err.message : '加载版本失败')
  }
}

async function restorePreviewAppVersion() {
  if (!previewAppBundle.value) return
  try {
    await lanApi.restoreMiniApp(props.bundle.app.id, shownAppVersion.value)
    previewAppBundle.value = null
    const fresh = await lanApi.miniApp(props.bundle.app.id)
    appLatestData.value = fresh.data
    emit('bundleUpdated', fresh)
    flashApp('已恢复为新版本')
    emit('refresh')
  } catch (err) {
    if (!handleAuth(err)) flashApp(err instanceof Error ? err.message : '恢复失败')
  }
}

function askBotToFixMiniApp() {
  const app = props.bundle.app
  const err = appPageError.value
  appPageError.value = ''
  const prompt = `我当前打开的小程序《${app.name}》v${shownAppVersion.value} 页面出现脚本报错：${err}。请帮我排查并修复后发布新版本。`
  emit('sendFromApp', prompt, app.id)
  flashApp('已请求 Bot 修复')
}

async function onWindowMessage(event: MessageEvent) {
  if (!appFrameRef.value || event.source !== appFrameRef.value.contentWindow) return
  const msg = event.data as { source?: string; id?: string; action?: string; payload?: unknown } | null
  if (!msg || msg.source !== 'harness-mini-app') return

  if (msg.action === 'error') {
    appPageError.value = String(msg.payload || '脚本错误').slice(0, 260)
    return
  }
  if (!msg.id) return
  const reply = (result?: unknown, error?: string) => {
    appFrameRef.value?.contentWindow?.postMessage({ source: 'harness-host', id: msg.id, result, error }, '*')
  }
  try {
    if (msg.action === 'getData') {
      reply(appLatestData.value)
    } else if (msg.action === 'setData') {
      const nextData = msg.payload ?? {}
      await lanApi.saveMiniAppData(props.bundle.app.id, nextData)
      appLatestData.value = nextData
      lastSyncedDataJson = safeStringify(nextData)
      flashApp('数据已保存')
      reply({ ok: true })
    } else if (msg.action === 'sendMessage') {
      const text = typeof msg.payload === 'string' ? msg.payload.trim() : ''
      if (!text) {
        reply(undefined, '消息不能为空')
        return
      }
      await lanApi.postMessage(props.bundle.app.botId, {
        requestId: crypto.randomUUID ? crypto.randomUUID() : `${Date.now()}-${Math.random()}`,
        content: text,
        viewingMiniAppId: props.bundle.app.id,
        fromMiniApp: true,
      })
      flashApp('已发给 Bot')
      reply({ ok: true })
      emit('refresh')
    } else {
      reply(undefined, '不支持的操作')
    }
  } catch (err) {
    if (handleAuth(err)) {
      reply(undefined, '设备连接已失效')
    } else {
      reply(undefined, err instanceof Error ? err.message : '执行失败')
    }
  }
}

onMounted(() => {
  window.addEventListener('message', onWindowMessage)
})

onUnmounted(() => {
  window.removeEventListener('message', onWindowMessage)
})
</script>

<template>
  <div class="phone-app-modal" role="dialog" :aria-label="bundle.app.name">
    <header class="phone-header">
      <button type="button" class="phone-icon-btn" aria-label="关闭小程序" @click="emit('close')">
        <UiIcon name="close" :size="17" />
      </button>
      <div class="phone-header-title">
        <div class="phone-header-copy">
          <strong>{{ bundle.app.name }}</strong>
          <small>
            v{{ shownAppVersion }}
            <template v-if="appFlash"> · {{ appFlash }}</template>
            <template v-else-if="isPreviewingOldApp"> · 正在预览历史版本</template>
          </small>
        </div>
      </div>
      <button
        type="button"
        class="phone-icon-btn"
        title="在聊天中让 Bot 改版"
        @click="emit('editInChat', bundle.app.id, bundle.app.name)"
      >
        <UiIcon name="chat" :size="16" />
      </button>
      <button type="button" class="phone-icon-btn" title="版本历史" @click="appVersionsOpen = !appVersionsOpen">
        <UiIcon name="clock" :size="16" />
      </button>
      <button type="button" class="phone-icon-btn" title="重新加载" @click="appReloadNonce += 1; appPageError = ''">
        <UiIcon name="refresh" :size="16" />
      </button>
      <a
        class="phone-icon-btn"
        :href="lanApi.miniAppExportUrl(bundle.app.id, shownAppVersion)"
        :download="`${bundle.app.name}-v${shownAppVersion}.html`"
        title="导出离线 HTML"
      >
        <UiIcon name="download" :size="16" />
      </a>
    </header>

    <div v-if="isPreviewingOldApp" class="miniapp-preview-bar">
      <span>历史版本 v{{ shownAppVersion }}</span>
      <div class="miniapp-preview-actions">
        <button type="button" class="is-primary" @click="restorePreviewAppVersion">恢复此版</button>
        <button type="button" @click="previewAppBundle = null">返回最新</button>
      </div>
    </div>

    <div class="phone-app-stage">
      <iframe
        :key="appFrameKey"
        ref="appFrameRef"
        class="phone-app-frame"
        sandbox="allow-scripts allow-forms allow-modals allow-downloads allow-popups allow-popups-to-escape-sandbox"
        referrerpolicy="no-referrer"
        :title="bundle.app.name"
        :srcdoc="appFrameHtml"
        @load="onAppFrameLoad"
      ></iframe>

      <div v-if="appPageError" class="miniapp-error-banner" role="alert">
        <span class="miniapp-error-text">{{ appPageError }}</span>
        <button type="button" class="miniapp-error-fix" @click="askBotToFixMiniApp">让 Bot 修复</button>
        <button type="button" class="miniapp-error-close" aria-label="忽略" @click="appPageError = ''">
          <UiIcon name="close" :size="12" />
        </button>
      </div>

      <div v-if="appVersionsOpen" class="miniapp-sheet-scrim" @click.self="appVersionsOpen = false">
        <div class="miniapp-sheet">
          <header class="miniapp-sheet-head">
            <strong>历史版本（共 {{ Math.max(1, sortedAppVersions.length) }} 版）</strong>
            <button type="button" class="icon-button" @click="appVersionsOpen = false">
              <UiIcon name="close" :size="13" />
            </button>
          </header>
          <div class="miniapp-versions-list">
            <button
              v-for="ver in sortedAppVersions"
              :key="ver.version"
              type="button"
              class="miniapp-version-row"
              :class="{ 'is-current': ver.version === shownAppVersion }"
              @click="selectAppVersion(ver.version)"
            >
              <span class="miniapp-ver">v{{ ver.version }}</span>
              <div class="miniapp-version-meta">
                <strong>{{ ver.changeSummary || `版本 v${ver.version}` }}</strong>
                <small>{{ formatTime(ver.createdAt) }}</small>
              </div>
              <span v-if="ver.version === bundle.app.version" class="miniapp-latest-tag">最新</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
