<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  clearBrowserControlData,
  DEFAULT_SENSITIVE_DOMAINS,
  fetchBrowserControlStatus,
  saveBrowserControlSettings,
  type BrowserControlSettings,
  type BrowserControlStatus,
} from './browserControl'
import SettingsLoading from './SettingsLoading.vue'
import UiIcon from './UiIcon.vue'

const emit = defineEmits<{ busy: [value: boolean] }>()

const status = ref<BrowserControlStatus | null>(null)
const draft = ref<BrowserControlSettings>({
  revision: 1,
  enabled: true,
  requireApprovalForSensitiveDomains: true,
  requireApprovalForUpload: true,
  requireApprovalForEval: true,
  maxImageEdge: 1280,
  keepRecentScreenshots: 3,
  sensitiveDomains: [...DEFAULT_SENSITIVE_DOMAINS],
})
const newDomain = ref('')
const loaded = ref(false)
const busyAction = ref<'' | 'load' | 'save' | 'toggle' | 'clear'>('')
const error = ref('')
const notice = ref('')
let disposed = false

const locked = computed(() => busyAction.value !== '')
const dirty = computed(() => {
  const saved = status.value?.settings
  if (!saved) return false
  return (
    draft.value.enabled !== saved.enabled
    || draft.value.requireApprovalForSensitiveDomains !== saved.requireApprovalForSensitiveDomains
    || draft.value.requireApprovalForUpload !== saved.requireApprovalForUpload
    || draft.value.requireApprovalForEval !== saved.requireApprovalForEval
    || Number(draft.value.maxImageEdge) !== Number(saved.maxImageEdge)
    || Number(draft.value.keepRecentScreenshots) !== Number(saved.keepRecentScreenshots)
    || JSON.stringify(draft.value.sensitiveDomains) !== JSON.stringify(saved.sensitiveDomains)
  )
})

watch(locked, value => emit('busy', value), { immediate: true })

function applyServerStatus(next: BrowserControlStatus, syncDraft: boolean) {
  status.value = next
  if (syncDraft) {
    draft.value = {
      ...next.settings,
      sensitiveDomains: [...next.settings.sensitiveDomains],
    }
  }
}

async function load(syncDraft = true) {
  if (locked.value) return
  busyAction.value = 'load'
  error.value = ''
  try {
    const data = await fetchBrowserControlStatus()
    if (!disposed) {
      applyServerStatus(data, syncDraft)
      loaded.value = true
    }
  } catch (cause) {
    if (!disposed) {
      error.value = cause instanceof Error ? cause.message : '无法读取内置浏览器配置'
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function toggleMasterEnabled(enabled: boolean) {
  if (locked.value || !status.value) return
  const nextPayload: BrowserControlSettings = {
    ...draft.value,
    revision: status.value.settings.revision,
    enabled,
  }
  draft.value = nextPayload
  busyAction.value = 'toggle'
  error.value = ''
  notice.value = ''
  try {
    const updated = await saveBrowserControlSettings(nextPayload)
    if (!disposed) {
      applyServerStatus(updated, true)
      notice.value = enabled ? '已开启内置浏览器' : '已关闭内置浏览器'
    }
  } catch (cause) {
    if (!disposed) {
      applyServerStatus(status.value, true)
      error.value = cause instanceof Error ? cause.message : '更新开关失败'
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

async function saveSettings() {
  if (locked.value || !dirty.value || !status.value) return
  busyAction.value = 'save'
  error.value = ''
  notice.value = ''
  try {
    const updated = await saveBrowserControlSettings({
      ...draft.value,
      revision: status.value.settings.revision,
    })
    if (!disposed) {
      applyServerStatus(updated, true)
      notice.value = '已保存'
    }
  } catch (cause) {
    if (!disposed) {
      error.value = cause instanceof Error ? cause.message : '保存设置失败'
    }
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

function resetDraft() {
  if (!status.value || locked.value) return
  applyServerStatus(status.value, true)
  error.value = ''
  notice.value = ''
}

function addDomain() {
  const clean = newDomain.value
    .trim()
    .toLowerCase()
    .replace(/^https?:\/\//, '')
    .replace(/\/.*$/, '')
    .replace(/^\*\./, '')
  if (!clean) return
  if (!draft.value.sensitiveDomains.includes(clean)) {
    draft.value = {
      ...draft.value,
      sensitiveDomains: [...draft.value.sensitiveDomains, clean],
    }
  }
  newDomain.value = ''
}

function removeDomain(domain: string) {
  draft.value = {
    ...draft.value,
    sensitiveDomains: draft.value.sensitiveDomains.filter(item => item !== domain),
  }
}

function restoreDefaultDomains() {
  const merged = [...new Set([...DEFAULT_SENSITIVE_DOMAINS, ...draft.value.sensitiveDomains])]
  draft.value = {
    ...draft.value,
    sensitiveDomains: merged,
  }
}

async function clearData() {
  if (locked.value) return
  busyAction.value = 'clear'
  error.value = ''
  notice.value = ''
  try {
    await clearBrowserControlData()
    if (!disposed) notice.value = '已清除 Cookie 与缓存'
  } catch (cause) {
    if (!disposed) error.value = cause instanceof Error ? cause.message : '清除浏览器数据失败'
  } finally {
    if (!disposed) busyAction.value = ''
  }
}

onMounted(() => { void load(true) })
onUnmounted(() => {
  disposed = true
  emit('busy', false)
})
</script>

<template>
  <section class="dc-settings" aria-label="内置浏览器设置">
    <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>

    <SettingsLoading v-if="!loaded && busyAction === 'load'" label="正在读取内置浏览器配置…" />

    <form v-else-if="loaded && status" class="dc-form" @submit.prevent="saveSettings">
      <!-- 总开关与连接状态 -->
      <section class="general-settings dc-general-card" aria-label="内置浏览器开关与状态">
        <div class="preference-row">
          <div class="preference-copy">
            <label for="browser-enabled-toggle">启用内置浏览器</label>
            <p>默认开启，允许主对话、Bot 与流水线中的 AI 操作右侧分屏浏览器（支持 http / https / localhost 与 file:// 本地 HTML 预览）。</p>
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
              id="browser-enabled-toggle"
              type="checkbox"
              :checked="draft.enabled"
              :disabled="locked"
              @change="toggleMasterEnabled(($event.target as HTMLInputElement).checked)"
            />
          </div>
        </div>

        <div class="preference-row">
          <div class="preference-copy">
            <label>桌面桥接与数据</label>
            <p>{{ status.health.message }}</p>
          </div>
          <div class="dc-row-controls">
            <span class="dc-pill" :class="status.health.available ? 'is-success' : 'is-warning'">
              {{ status.health.available ? '已连接' : '仅桌面端' }}
            </span>
            <button
              type="button"
              class="dc-compact-btn"
              :disabled="locked || !status.health.available"
              @click="clearData"
            >
              {{ busyAction === 'clear' ? '清除中…' : '清除缓存与 Cookie' }}
            </button>
          </div>
        </div>
      </section>

      <!-- 精准审批与安全边界 -->
      <section class="dc-card" aria-labelledby="browser-security-heading">
        <header class="dc-card-header">
          <div class="dc-card-title">
            <h2 id="browser-security-heading">审批与安全</h2>
            <span class="dc-pill is-info">常规浏览直通</span>
          </div>
        </header>

        <div class="dc-card-body">
          <div class="dc-toggle-list">
            <div class="preference-row">
              <div class="preference-copy">
                <label for="browser-approval-sensitive">访问敏感域名时请求审批</label>
                <p>命中下方敏感域名列表时暂停等待确认，支持“本会话信任该域名”。</p>
              </div>
              <input
                id="browser-approval-sensitive"
                v-model="draft.requireApprovalForSensitiveDomains"
                type="checkbox"
                :disabled="locked"
              />
            </div>

            <div class="preference-row">
              <div class="preference-copy">
                <label for="browser-approval-upload">网页文件上传时请求审批</label>
                <p>当 AI 通过 <code>browser_act(upload)</code> 上传本机文件到网页时先由你确认。</p>
              </div>
              <input
                id="browser-approval-upload"
                v-model="draft.requireApprovalForUpload"
                type="checkbox"
                :disabled="locked"
              />
            </div>

            <div class="preference-row">
              <div class="preference-copy">
                <label for="browser-approval-eval">执行页面脚本（browser_eval）时请求审批</label>
                <p>AI 在页面上下文执行自定义 JavaScript 提取数据时先由你确认。</p>
              </div>
              <input
                id="browser-approval-eval"
                v-model="draft.requireApprovalForEval"
                type="checkbox"
                :disabled="locked"
              />
            </div>
          </div>

          <div class="dc-field-grid">
            <div class="dc-field">
              <label for="browser-max-image-edge">截图最大边长（px）</label>
              <input
                id="browser-max-image-edge"
                v-model.number="draft.maxImageEdge"
                type="number"
                min="320"
                max="4096"
                step="64"
                :disabled="locked"
              />
            </div>
            <div class="dc-field">
              <label for="browser-keep-screenshots">保留最近截图数</label>
              <input
                id="browser-keep-screenshots"
                v-model.number="draft.keepRecentScreenshots"
                type="number"
                min="1"
                max="10"
                step="1"
                :disabled="locked"
              />
            </div>
          </div>

          <div class="dc-tag-section">
            <div class="dc-tag-head">
              <div class="dc-tag-head-left">
                <span class="dc-field-label">敏感域名列表</span>
                <span class="dc-pill is-danger">{{ draft.sensitiveDomains.length }}</span>
              </div>
              <button type="button" class="dc-text-btn" :disabled="locked" @click="restoreDefaultDomains">默认</button>
            </div>
            <div class="dc-tag-list" aria-label="敏感域名列表">
              <span v-if="!draft.sensitiveDomains.length" class="dc-tag-empty">暂无</span>
              <span v-for="domain in draft.sensitiveDomains" :key="domain" class="dc-tag is-blocked">
                <span>{{ domain }}</span>
                <button type="button" :disabled="locked" :aria-label="`移除 ${domain}`" @click="removeDomain(domain)">
                  <UiIcon name="close" :size="11" />
                </button>
              </span>
            </div>
            <div class="dc-tag-input-row">
              <input
                v-model="newDomain"
                type="text"
                maxlength="253"
                :disabled="locked"
                placeholder="输入根域名，如 bank.example.com（同时匹配子域名）"
                aria-label="新增敏感域名"
                @keydown.enter.prevent="addDomain"
              />
              <button type="button" :disabled="locked || !newDomain.trim()" @click="addDomain">添加</button>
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
