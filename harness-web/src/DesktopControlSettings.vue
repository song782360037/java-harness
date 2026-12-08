<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  DEFAULT_SENSITIVE_APP_BLOCKLIST,
  MAX_IMAGE_EDGE,
  MAX_RECENT_SCREENSHOTS,
  MIN_IMAGE_EDGE,
  MIN_RECENT_SCREENSHOTS,
  checkDesktopDriver,
  createStatusPoller,
  desktopControlShortcut,
  desktopControlStatus,
  driverSourceLabel,
  formatDesktopControlError,
  formatOsLabel,
  formatShortcutDisplay,
  getDesktopEmergencyShortcut,
  installDesktopDriver,
  isLinuxWayland,
  isMacOs,
  normalizeAppList,
  normalizeDesktopControlSettings,
  openDesktopSystemPermission,
  refreshDesktopControlStatus,
  saveDesktopControlSettings,
  triggerDesktopEmergencyStop,
  type DesktopControlSettings,
  type DesktopControlStatus,
  type EmergencyShortcutInfo,
  type SystemPermissionKind,
} from './desktopControl'
import SettingsLoading from './SettingsLoading.vue'
import UiIcon from './UiIcon.vue'

const emit = defineEmits<{ busy: [value: boolean] }>()

const status = ref<DesktopControlStatus | null>(desktopControlStatus.value)
const draft = ref<DesktopControlSettings>(
  normalizeDesktopControlSettings(desktopControlStatus.value?.settings),
)
const shortcut = ref<EmergencyShortcutInfo | null>(desktopControlShortcut.value)

const loaded = ref(false)
const busyAction = ref<'' | 'load' | 'save' | 'toggle' | 'install' | 'check' | 'estop'>('')
const error = ref('')
const conflict = ref(false)
const notice = ref('')
const permissionNote = ref('')
const copiedPath = ref(false)
const newBlockedApp = ref('')
const newAllowedApp = ref('')

let copyTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false

const locked = computed(() => busyAction.value !== '')
watch(locked, value => emit('busy', value))

const normalizedDraft = computed(() => normalizeDesktopControlSettings(draft.value))
const dirty = computed(() => {
  if (!status.value) return false
  return JSON.stringify(normalizedDraft.value) !== JSON.stringify(status.value.settings)
})

const shortcutDisplay = computed(() =>
  shortcut.value?.accelerator
    ? formatShortcutDisplay(shortcut.value.accelerator, status.value?.health.os)
    : '',
)

const isMac = computed(() => isMacOs(status.value?.health.os))
const isWayland = computed(() =>
  isLinuxWayland(status.value?.health.os, status.value?.health.sessionType),
)

const hasHealthIssue = computed(() => {
  const health = status.value?.health
  if (!health) return false
  return !health.available || !health.accessibilityGranted || !health.screenCaptureGranted
})

const driverBadge = computed(() => {
  const driver = status.value?.driver
  if (!driver) return { label: '未知', tone: '' }
  if (driver.downloading) return { label: `下载中 ${driver.downloadProgress}%`, tone: 'is-info' }
  if (driver.installed) return { label: '已安装', tone: 'is-success' }
  return { label: '未安装', tone: 'is-warning' }
})

const statusPoller = createStatusPoller({
  intervalMs: 1000,
  shouldContinue: current => current.driver.downloading || current.activeControl.active,
  isPaused: () => busyAction.value !== '',
  onStatus: latest => {
    if (!disposed) applyServerStatus(latest, !dirty.value)
  },
})

function applyServerStatus(next: DesktopControlStatus, syncDraft = true) {
  const wasDownloading = Boolean(status.value?.driver.downloading)
  status.value = next
  desktopControlStatus.value = next
  if (syncDraft) {
    draft.value = normalizeDesktopControlSettings(next.settings)
    conflict.value = false
  }
  if (wasDownloading && !next.driver.downloading) {
    if (next.driver.downloadError) {
      if (notice.value === '正在下载驱动…') notice.value = ''
    } else if (next.driver.installed) {
      notice.value = '驱动已就绪'
    }
  }
  statusPoller.sync(next)
}

async function load(syncDraft = true) {
  if (busyAction.value) return
  busyAction.value = 'load'
  error.value = ''
  if (syncDraft) conflict.value = false
  try {
    const [latest, sc] = await Promise.all([
      refreshDesktopControlStatus(),
      getDesktopEmergencyShortcut(),
    ])
    if (disposed) return
    shortcut.value = sc
    desktopControlShortcut.value = sc
    applyServerStatus(latest, syncDraft)
    loaded.value = true
  } catch (cause) {
    if (!disposed) {
      error.value = formatDesktopControlError(cause, '读取桌面控制状态失败').message
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function toggleMasterEnabled(nextEnabled: boolean) {
  if (locked.value || !status.value) return
  if (dirty.value) {
    draft.value = { ...draft.value, enabled: nextEnabled }
    return
  }
  busyAction.value = 'toggle'
  error.value = ''
  notice.value = ''
  conflict.value = false
  try {
    const next = await saveDesktopControlSettings({
      ...status.value.settings,
      enabled: nextEnabled,
    })
    if (!disposed) {
      applyServerStatus(next, true)
      notice.value = next.settings.enabled ? '已启用' : '已停用'
    }
  } catch (cause) {
    if (!disposed) {
      const formatted = formatDesktopControlError(cause, '切换失败')
      error.value = formatted.message
      conflict.value = formatted.isConflict
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function saveSettings() {
  if (locked.value || !dirty.value) return
  busyAction.value = 'save'
  error.value = ''
  notice.value = ''
  conflict.value = false
  try {
    const updated = await saveDesktopControlSettings(draft.value)
    if (!disposed) {
      applyServerStatus(updated, true)
      notice.value = '已保存'
    }
  } catch (cause) {
    if (!disposed) {
      const formatted = formatDesktopControlError(cause, '保存失败')
      error.value = formatted.message
      conflict.value = formatted.isConflict
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

function resetDraft() {
  if (!status.value || locked.value) return
  draft.value = normalizeDesktopControlSettings(status.value.settings)
  conflict.value = false
  error.value = ''
  notice.value = ''
}

async function installDriver() {
  if (locked.value) return
  busyAction.value = 'install'
  error.value = ''
  notice.value = ''
  try {
    const updated = await installDesktopDriver()
    if (!disposed) {
      applyServerStatus(updated, !dirty.value)
      if (!updated.driver.downloadError) {
        if (updated.driver.downloading) {
          notice.value = '正在下载驱动…'
        } else if (updated.driver.installed) {
          notice.value = '驱动已就绪'
        }
      }
    }
  } catch (cause) {
    if (!disposed) {
      error.value = formatDesktopControlError(cause, '安装驱动失败').message
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function checkDriver() {
  if (locked.value) return
  busyAction.value = 'check'
  error.value = ''
  notice.value = ''
  try {
    const updated = await checkDesktopDriver()
    if (!disposed) {
      applyServerStatus(updated, !dirty.value)
      notice.value = updated.health.available ? '自检通过' : updated.health.message || '自检完成，存在待处理项'
    }
  } catch (cause) {
    if (!disposed) {
      error.value = formatDesktopControlError(cause, '自检失败').message
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function emergencyStop() {
  if (locked.value) return
  busyAction.value = 'estop'
  error.value = ''
  notice.value = ''
  try {
    const result = await triggerDesktopEmergencyStop()
    const latest = await refreshDesktopControlStatus().catch(() => null)
    if (!disposed) {
      if (latest) applyServerStatus(latest, !dirty.value)
      const count = result.stoppedRunIds.length
      notice.value = count > 0 ? `已急停 ${count} 个任务` : '已发送急停信号'
    }
  } catch (cause) {
    if (!disposed) {
      error.value = formatDesktopControlError(cause, '紧急停止失败').message
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function openPermission(kind: SystemPermissionKind) {
  permissionNote.value = ''
  const result = await openDesktopSystemPermission(kind)
  if (!disposed) permissionNote.value = result.message
}

async function copyExecutablePath() {
  const path = status.value?.driver.executablePath
  if (!path) return
  try {
    await navigator.clipboard.writeText(path)
    copiedPath.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedPath.value = false }, 1600)
  } catch {
    // 忽略剪贴板权限错误
  }
}

function addBlockedApp() {
  const candidate = newBlockedApp.value.trim()
  if (!candidate) return
  draft.value = {
    ...draft.value,
    sensitiveAppBlocklist: normalizeAppList([...draft.value.sensitiveAppBlocklist, candidate]),
  }
  newBlockedApp.value = ''
}

function removeBlockedApp(target: string) {
  draft.value = {
    ...draft.value,
    sensitiveAppBlocklist: draft.value.sensitiveAppBlocklist.filter(item => item !== target),
  }
}

function restoreDefaultBlocklist() {
  draft.value = {
    ...draft.value,
    sensitiveAppBlocklist: normalizeAppList([
      ...DEFAULT_SENSITIVE_APP_BLOCKLIST,
      ...draft.value.sensitiveAppBlocklist,
    ]),
  }
}

function addAllowedApp() {
  const candidate = newAllowedApp.value.trim()
  if (!candidate) return
  draft.value = {
    ...draft.value,
    allowedApps: normalizeAppList([...draft.value.allowedApps, candidate]),
  }
  newAllowedApp.value = ''
}

function removeAllowedApp(target: string) {
  draft.value = {
    ...draft.value,
    allowedApps: draft.value.allowedApps.filter(item => item !== target),
  }
}

onMounted(() => {
  void load(true)
})

onUnmounted(() => {
  disposed = true
  statusPoller.stop()
  clearTimeout(copyTimer)
})
</script>

<template>
  <section class="dc-settings" aria-label="桌面控制">
    <section
      v-if="status?.activeControl.active"
      class="dc-active-alert"
      role="alert"
      aria-label="正在操控本机桌面"
    >
      <div class="dc-active-alert-copy">
        <span class="desktop-live-dot" aria-hidden="true"></span>
        <div class="dc-active-alert-line">
          <strong>正在操控 {{ status.activeControl.targetApp || '本机桌面' }}</strong>
          <span v-if="status.activeControl.targetWindowTitle" class="dc-active-window">{{ status.activeControl.targetWindowTitle }}</span>
          <span v-if="status.activeControl.action" class="dc-pill">{{ status.activeControl.action }}</span>
        </div>
      </div>
      <div class="dc-active-alert-actions">
        <kbd v-if="shortcutDisplay" class="dc-shortcut-kbd">{{ shortcutDisplay }}</kbd>
        <button type="button" class="dc-estop-button" :disabled="busyAction === 'estop'" @click="emergencyStop">
          <UiIcon name="stop" :size="14" />
          <span>{{ busyAction === 'estop' ? '急停中…' : '紧急停止' }}</span>
        </button>
      </div>
    </section>

    <div v-if="conflict" class="dc-conflict-banner" role="alert">
      <span>{{ error }}</span>
      <button type="button" :disabled="locked" @click="load(true)">加载最新</button>
    </div>
    <p v-else-if="error && error !== status?.driver.downloadError" role="alert" class="dialog-error">
      {{ error }}
      <button type="button" :disabled="locked" @click="load(!dirty)">重试</button>
    </p>

    <SettingsLoading v-if="!loaded && !error" label="正在读取桌面控制" />

    <form v-else-if="loaded && status" class="dc-form" @submit.prevent="saveSettings">
      <!-- 总开关与急停快捷键 -->
      <section class="general-settings dc-general-card" aria-label="桌面控制开关">
        <div class="preference-row">
          <div class="preference-copy">
            <label for="dc-enabled-toggle">启用桌面控制</label>
          </div>
          <div class="dc-row-controls">
            <button
              class="icon-button"
              type="button"
              aria-label="刷新状态"
              title="刷新状态"
              :disabled="locked"
              @click="load(!dirty)"
            >
              <UiIcon name="refresh" :size="16" />
            </button>
            <input
              id="dc-enabled-toggle"
              type="checkbox"
              :checked="draft.enabled"
              :disabled="locked"
              @change="toggleMasterEnabled(($event.target as HTMLInputElement).checked)"
            />
          </div>
        </div>
        <div v-if="shortcut" class="preference-row">
          <div class="preference-copy">
            <label>全局急停快捷键</label>
          </div>
          <div class="dc-row-controls">
            <kbd v-if="shortcutDisplay" class="dc-shortcut-kbd">{{ shortcutDisplay }}</kbd>
            <span class="dc-pill" :class="shortcut.registered ? 'is-success' : 'is-warning'">
              {{ shortcut.registered ? '已注册' : '被占用' }}
            </span>
            <button
              v-if="status.settings.enabled"
              type="button"
              class="dc-compact-btn"
              :disabled="locked"
              @click="emergencyStop"
            >
              急停
            </button>
          </div>
        </div>
      </section>

      <!-- 驱动状态与安装 -->
      <section class="dc-card" aria-labelledby="dc-driver-heading">
        <header class="dc-card-header">
          <div class="dc-card-title">
            <h2 id="dc-driver-heading">驱动</h2>
            <span class="dc-pill" :class="driverBadge.tone">{{ driverBadge.label }}</span>
          </div>
          <div class="dc-card-actions">
            <button type="button" :disabled="locked || status.driver.downloading" @click="checkDriver">
              <UiIcon name="refresh" :size="14" />
              <span>{{ busyAction === 'check' ? '自检中…' : '自检' }}</span>
            </button>
            <button
              type="button"
              class="primary"
              :disabled="locked || status.driver.downloading || !status.driver.downloadSupported"
              :title="!status.driver.downloadSupported ? '当前平台不支持自动下载' : undefined"
              @click="installDriver"
            >
              <UiIcon name="download" :size="14" />
              <span>{{ busyAction === 'install' || status.driver.downloading ? '安装中…' : status.driver.installed ? '更新驱动' : '安装驱动' }}</span>
            </button>
          </div>
        </header>

        <div class="dc-card-body">
          <div class="dc-meta-grid">
            <div class="dc-meta-cell">
              <span class="dc-meta-label">版本</span>
              <div class="dc-meta-value">
                <span>{{ status.driver.version || '未安装' }}</span>
                <span
                  v-if="status.driver.expectedVersion && status.driver.expectedVersion !== status.driver.version"
                  class="dc-pill"
                >
                  {{ status.driver.expectedVersion }}
                </span>
              </div>
            </div>
            <div class="dc-meta-cell">
              <span class="dc-meta-label">来源</span>
              <div class="dc-meta-value">
                <span>{{ driverSourceLabel(status.driver.source) }}</span>
              </div>
            </div>
            <div class="dc-meta-cell dc-meta-path">
              <span class="dc-meta-label">路径</span>
              <div class="dc-meta-value">
                <code :title="status.driver.executablePath || undefined">{{ status.driver.executablePath || '—' }}</code>
                <button
                  v-if="status.driver.executablePath"
                  type="button"
                  class="icon-button dc-copy-btn"
                  :aria-label="copiedPath ? '已复制路径' : '复制路径'"
                  :title="copiedPath ? '已复制' : '复制路径'"
                  @click="copyExecutablePath"
                >
                  <UiIcon :name="copiedPath ? 'check' : 'copy'" :size="14" />
                </button>
              </div>
            </div>
          </div>

          <div
            v-if="status.driver.downloading"
            class="dc-progress-wrap"
            role="progressbar"
            aria-label="驱动下载进度"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-valuenow="status.driver.downloadProgress"
          >
            <div class="dc-progress-head">
              <span class="dc-progress-label">
                <span class="loading-indicator" aria-hidden="true"></span>
                <span>正在下载驱动 · {{ status.driver.downloadProgress }}%</span>
              </span>
            </div>
            <div class="dc-progress-track">
              <div class="dc-progress-fill" :style="{ width: `${status.driver.downloadProgress}%` }"></div>
            </div>
          </div>

          <div v-if="status.driver.downloadError" class="dialog-error dc-driver-error" role="alert">
            <span>{{ status.driver.downloadError }}</span>
            <button
              v-if="status.driver.downloadSupported"
              type="button"
              class="dc-compact-btn"
              :disabled="locked || status.driver.downloading"
              @click="installDriver"
            >
              重试安装
            </button>
          </div>

          <div class="dc-inline-group">
            <span class="dc-field-label">驱动模式</span>
            <div class="dc-radio-row" role="radiogroup" aria-label="驱动模式">
              <label class="reviewer-option" :class="{ selected: draft.driverMode === 'AUTO_MANAGED' }">
                <input v-model="draft.driverMode" type="radio" value="AUTO_MANAGED" :disabled="locked" />
                <strong>自动托管</strong>
              </label>
              <label class="reviewer-option" :class="{ selected: draft.driverMode === 'CUSTOM_PATH' }">
                <input v-model="draft.driverMode" type="radio" value="CUSTOM_PATH" :disabled="locked" />
                <strong>自定义路径</strong>
              </label>
            </div>
          </div>

          <div v-if="draft.driverMode === 'CUSTOM_PATH'" class="dc-field">
            <label for="dc-custom-driver-path">可执行文件路径</label>
            <input
              id="dc-custom-driver-path"
              v-model="draft.customDriverPath"
              type="text"
              maxlength="1024"
              spellcheck="false"
              :disabled="locked"
              placeholder="例如 C:\tools\cua-driver.exe 或 /usr/local/bin/cua-driver"
            />
          </div>
        </div>
      </section>

      <!-- 环境与权限 -->
      <section class="dc-card" aria-labelledby="dc-health-heading">
        <header class="dc-card-header">
          <div class="dc-card-title">
            <h2 id="dc-health-heading">环境与权限</h2>
            <span class="dc-pill" :class="status.health.available ? 'is-success' : 'is-warning'">
              {{ status.health.available ? '就绪' : '需检查' }}
            </span>
          </div>
          <div v-if="isMac" class="dc-card-actions">
            <button type="button" @click="openPermission('accessibility')">
              <UiIcon name="external" :size="13" />
              <span>辅助功能设置</span>
            </button>
            <button type="button" @click="openPermission('screen-recording')">
              <UiIcon name="external" :size="13" />
              <span>屏幕录制设置</span>
            </button>
          </div>
        </header>

        <div class="dc-card-body">
          <div class="dc-health-grid">
            <div class="dc-health-item">
              <span class="dc-health-key">系统</span>
              <strong>{{ formatOsLabel(status.health.os) }}</strong>
            </div>
            <div class="dc-health-item">
              <span class="dc-health-key">会话</span>
              <span class="dc-health-val">
                <strong>{{ status.health.sessionType || '—' }}</strong>
                <span v-if="isWayland" class="dc-pill is-warning">Wayland 受限</span>
              </span>
            </div>
            <div class="dc-health-item">
              <span class="dc-health-key">辅助功能</span>
              <span class="dc-pill" :class="status.health.accessibilityGranted ? 'is-success' : 'is-warning'">
                {{ status.health.accessibilityGranted ? '已授权' : '未授权' }}
              </span>
            </div>
            <div class="dc-health-item">
              <span class="dc-health-key">屏幕录制</span>
              <span class="dc-pill" :class="status.health.screenCaptureGranted ? 'is-success' : 'is-warning'">
                {{ status.health.screenCaptureGranted ? '已授权' : '未授权' }}
              </span>
            </div>
          </div>

          <div v-if="isWayland" class="dc-callout is-warning" role="status">
            <UiIcon name="warning" :size="15" />
            <span class="dc-callout-body">Wayland 会话需 Portal 授权或切换至 X11 / XWayland。</span>
          </div>

          <p v-if="permissionNote" role="status" class="dc-callout is-info">
            <UiIcon name="shield" :size="14" />
            <span class="dc-callout-body">{{ permissionNote }}</span>
          </p>

          <div v-if="hasHealthIssue && status.health.message" class="dc-callout is-warning" role="status">
            <UiIcon name="warning" :size="15" />
            <span class="dc-callout-body">{{ status.health.message }}</span>
          </div>

          <ul v-if="hasHealthIssue && status.health.hints.length" class="dc-hints" aria-label="修复提示">
            <li v-for="(hint, idx) in status.health.hints" :key="idx">{{ hint }}</li>
          </ul>
        </div>
      </section>

      <!-- 安全与策略 -->
      <section class="dc-card" aria-labelledby="dc-security-heading">
        <header class="dc-card-header">
          <div class="dc-card-title">
            <h2 id="dc-security-heading">安全与策略</h2>
          </div>
        </header>

        <div class="dc-card-body">
          <div class="dc-inline-group">
            <span class="dc-field-label">审批策略</span>
            <div class="dc-radio-row is-three" role="radiogroup" aria-label="桌面操作审批策略">
              <label class="reviewer-option" :class="{ selected: draft.approvalPolicy === 'AUTONOMOUS' }">
                <input v-model="draft.approvalPolicy" type="radio" value="AUTONOMOUS" :disabled="locked" />
                <strong>自主执行<span class="reviewer-badge">推荐</span></strong>
              </label>
              <label class="reviewer-option" :class="{ selected: draft.approvalPolicy === 'PER_APP' }">
                <input v-model="draft.approvalPolicy" type="radio" value="PER_APP" :disabled="locked" />
                <strong>按应用确认</strong>
              </label>
              <label class="reviewer-option" :class="{ selected: draft.approvalPolicy === 'MANUAL' }">
                <input v-model="draft.approvalPolicy" type="radio" value="MANUAL" :disabled="locked" />
                <strong>逐次确认</strong>
              </label>
            </div>
          </div>

          <div class="dc-inline-group">
            <span class="dc-field-label">默认交付</span>
            <div class="dc-radio-row" role="radiogroup" aria-label="默认交付模式">
              <label class="reviewer-option" :class="{ selected: draft.defaultDeliveryMode === 'BACKGROUND' }">
                <input v-model="draft.defaultDeliveryMode" type="radio" value="BACKGROUND" :disabled="locked" />
                <strong>后台不抢焦点<span class="reviewer-badge">推荐</span></strong>
              </label>
              <label class="reviewer-option" :class="{ selected: draft.defaultDeliveryMode === 'FOREGROUND' }">
                <input v-model="draft.defaultDeliveryMode" type="radio" value="FOREGROUND" :disabled="locked" />
                <strong>前台激活窗口</strong>
              </label>
            </div>
          </div>

          <div class="dc-toggle-list">
            <div class="preference-row">
              <div class="preference-copy">
                <label for="dc-unattended-write">允许定时自动化 / 流水线写入</label>
              </div>
              <input
                id="dc-unattended-write"
                v-model="draft.allowUnattendedWrite"
                type="checkbox"
                :disabled="locked"
              />
            </div>
            <div class="preference-row">
              <div class="preference-copy">
                <label for="dc-lan-write">允许手机伴侣写入</label>
              </div>
              <input
                id="dc-lan-write"
                v-model="draft.allowLanCompanionWrite"
                type="checkbox"
                :disabled="locked"
              />
            </div>
          </div>

          <div class="dc-field-grid">
            <div class="dc-field">
              <label for="dc-max-image-edge">截图最大边长（px）</label>
              <input
                id="dc-max-image-edge"
                v-model.number="draft.maxImageEdge"
                type="number"
                :min="MIN_IMAGE_EDGE"
                :max="MAX_IMAGE_EDGE"
                step="64"
                :disabled="locked"
              />
            </div>
            <div class="dc-field">
              <label for="dc-keep-screenshots">保留最近截图数</label>
              <input
                id="dc-keep-screenshots"
                v-model.number="draft.keepRecentScreenshots"
                type="number"
                :min="MIN_RECENT_SCREENSHOTS"
                :max="MAX_RECENT_SCREENSHOTS"
                step="1"
                :disabled="locked"
              />
            </div>
          </div>

          <div class="dc-tag-columns">
            <div class="dc-tag-section">
              <div class="dc-tag-head">
                <div class="dc-tag-head-left">
                  <span class="dc-field-label">敏感应用黑名单</span>
                  <span class="dc-pill is-danger">{{ draft.sensitiveAppBlocklist.length }}</span>
                </div>
                <button type="button" class="dc-text-btn" :disabled="locked" @click="restoreDefaultBlocklist">默认</button>
              </div>
              <div class="dc-tag-list" aria-label="敏感应用黑名单列表">
                <span v-if="!draft.sensitiveAppBlocklist.length" class="dc-tag-empty">暂无</span>
                <span v-for="app in draft.sensitiveAppBlocklist" :key="app" class="dc-tag is-blocked">
                  <span>{{ app }}</span>
                  <button type="button" :disabled="locked" :aria-label="`移除 ${app}`" @click="removeBlockedApp(app)">
                    <UiIcon name="close" :size="11" />
                  </button>
                </span>
              </div>
              <div class="dc-tag-input-row">
                <input
                  v-model="newBlockedApp"
                  type="text"
                  maxlength="120"
                  :disabled="locked"
                  placeholder="应用名，如 1Password"
                  aria-label="新增敏感应用黑名单"
                  @keydown.enter.prevent="addBlockedApp"
                />
                <button type="button" :disabled="locked || !newBlockedApp.trim()" @click="addBlockedApp">添加</button>
              </div>
            </div>

            <div class="dc-tag-section">
              <div class="dc-tag-head">
                <div class="dc-tag-head-left">
                  <span class="dc-field-label">允许应用白名单</span>
                  <span class="dc-pill is-success">{{ draft.allowedApps.length }}</span>
                </div>
              </div>
              <div class="dc-tag-list" aria-label="允许应用白名单列表">
                <span v-if="!draft.allowedApps.length" class="dc-tag-empty">暂无</span>
                <span v-for="app in draft.allowedApps" :key="app" class="dc-tag is-allowed">
                  <span>{{ app }}</span>
                  <button type="button" :disabled="locked" :aria-label="`移除 ${app}`" @click="removeAllowedApp(app)">
                    <UiIcon name="close" :size="11" />
                  </button>
                </span>
              </div>
              <div class="dc-tag-input-row">
                <input
                  v-model="newAllowedApp"
                  type="text"
                  maxlength="120"
                  :disabled="locked"
                  placeholder="应用名，如 Notepad"
                  aria-label="新增允许应用白名单"
                  @keydown.enter.prevent="addAllowedApp"
                />
                <button type="button" :disabled="locked || !newAllowedApp.trim()" @click="addAllowedApp">添加</button>
              </div>
            </div>
          </div>
        </div>
      </section>

      <footer class="approval-card-footer approval-save-bar">
        <span v-if="dirty" class="settings-save-hint">未保存</span>
        <span v-else-if="notice" role="status" class="saved-note settings-save-hint">{{ notice }}</span>
        <span v-else class="settings-save-hint"></span>
        <button v-if="dirty" type="button" :disabled="locked" @click="resetDraft">重置</button>
        <button type="submit" class="primary" :disabled="locked || !dirty">
          {{ busyAction === 'save' ? '保存中…' : '保存' }}
        </button>
      </footer>
    </form>
  </section>
</template>
