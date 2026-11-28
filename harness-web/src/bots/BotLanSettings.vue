<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import UiIcon from '../UiIcon.vue'
import { botApi, type BotLanStatus } from './api'
import { qrSvgData } from './qr'

const emit = defineEmits<{ busy: [value: boolean] }>()

const status = ref<BotLanStatus | null>(null)
const enabled = ref(false)
const port = ref(4317)
const allowRemoteApproval = ref(false)
const selectedUrl = ref('')
const pairCode = ref('')
const deviceName = ref('')
const loading = ref(true)
const saving = ref(false)
const pairing = ref(false)
const revokingId = ref('')
const copied = ref(false)
const error = ref('')
const notice = ref('')
let pollTimer: number | undefined

const isDirty = computed(() => {
  const s = status.value?.settings
  if (!s) return false
  return enabled.value !== s.enabled || Number(port.value) !== s.port || allowRemoteApproval.value !== s.allowRemoteApproval
})

const activeUrl = computed(() => {
  const urls = status.value?.urls || []
  if (!urls.length) return ''
  return urls.includes(selectedUrl.value) ? selectedUrl.value : urls[0]
})

const qr = computed(() => {
  if (!activeUrl.value) return null
  try {
    return qrSvgData(activeUrl.value)
  } catch {
    return null
  }
})

function syncDraft(next: BotLanStatus, force = false) {
  const hadDraft = status.value !== null && isDirty.value
  status.value = next
  if (force || !hadDraft) {
    enabled.value = next.settings.enabled
    port.value = next.settings.port
    allowRemoteApproval.value = next.settings.allowRemoteApproval
  }
  if (next.urls.length && !next.urls.includes(selectedUrl.value)) {
    selectedUrl.value = next.urls[0]
  }
}

async function refresh(force = false) {
  try {
    const next = await botApi.lanStatus()
    syncDraft(next, force)
  } catch (cause) {
    if (force) error.value = cause instanceof Error ? cause.message : '读取局域网状态失败'
  } finally {
    loading.value = false
  }
}

async function saveSettings() {
  if (!status.value || saving.value) return
  saving.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const next = await botApi.updateLanSettings({
      enabled: enabled.value,
      port: Number(port.value) || 4317,
      allowRemoteApproval: allowRemoteApproval.value,
      revision: status.value.settings.revision,
    })
    syncDraft(next, true)
    notice.value = next.running
      ? `局域网伴侣服务已启动（端口 ${next.actualPort}），手机扫码即可配对。`
      : '局域网伴侣服务已关闭，主工作台保持仅本机 127.0.0.1 访问。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存局域网设置失败'
  } finally {
    saving.value = false
    emit('busy', false)
  }
}

async function confirmPair() {
  if (pairing.value) return
  const code = pairCode.value.trim()
  if (!/^\d{4}$/.test(code)) {
    error.value = '请输入手机屏幕上显示的 4 位数字配对码'
    return
  }
  pairing.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const device = await botApi.confirmLanPairing({ code, deviceName: deviceName.value.trim() })
    pairCode.value = ''
    deviceName.value = ''
    notice.value = `设备「${device.name}」已配对成功。`
    await refresh(true)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '配对确认失败'
  } finally {
    pairing.value = false
    emit('busy', false)
  }
}

async function revoke(id: string, name: string) {
  if (revokingId.value) return
  revokingId.value = id
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    await botApi.revokeLanDevice(id)
    notice.value = `已移除设备「${name}」，其局域网令牌立即失效。`
    await refresh(true)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '移除设备失败'
  } finally {
    revokingId.value = ''
    emit('busy', false)
  }
}

async function copyUrl() {
  if (!activeUrl.value) return
  try {
    await navigator.clipboard.writeText(activeUrl.value)
    copied.value = true
    window.setTimeout(() => { copied.value = false }, 1800)
  } catch {
    error.value = '复制失败，请手动选中地址复制'
  }
}

function formatTime(iso: string | null) {
  if (!iso) return '从未'
  try {
    return new Date(iso).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
  } catch {
    return iso
  }
}

onMounted(() => {
  void refresh(true)
  pollTimer = window.setInterval(() => {
    if (!saving.value && !pairing.value && !revokingId.value) void refresh(false)
  }, 2000)
})

onUnmounted(() => {
  if (pollTimer) window.clearInterval(pollTimer)
})
</script>

<template>
  <section class="bot-lan-settings" aria-label="局域网移动伴侣与设备管理">
    <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
    <p v-if="notice" role="status" class="saved-note">{{ notice }}</p>

    <div class="bot-lan-card bot-structured-card">
      <header class="bot-card-header">
        <h2>局域网移动伴侣</h2>
        <span class="bot-lan-pill" :class="{ running: status?.running }">
          {{ status?.running ? `运行中 · :${status.actualPort}` : '已关闭' }}
        </span>
      </header>

      <div class="bot-card-body">
        <div class="bot-lan-controls-grid">
          <label class="bot-switch-tile" for="bot-lan-enabled">
            <span>开启局域网访问</span>
            <input id="bot-lan-enabled" v-model="enabled" type="checkbox" :disabled="loading || saving" />
          </label>
          <label class="bot-switch-tile" for="bot-lan-approval">
            <span>允许手机审批 Bot 命令</span>
            <input id="bot-lan-approval" v-model="allowRemoteApproval" type="checkbox" :disabled="loading || saving" />
          </label>
          <div class="bot-port-tile">
            <label for="bot-lan-port">服务端口</label>
            <input id="bot-lan-port" v-model.number="port" class="bot-lan-port-input" type="number" min="1024" max="65535" :disabled="loading || saving" />
          </div>
        </div>
      </div>

      <footer class="bot-card-footer">
        <button type="button" class="primary" :disabled="loading || saving || !isDirty" @click="saveSettings">
          {{ saving ? '应用中…' : '保存并应用' }}
        </button>
      </footer>
    </div>

    <div v-if="status?.running" class="bot-lan-card bot-structured-card" :class="{ 'is-waiting-pair': !!status.pendingPairing }">
      <header class="bot-card-header">
        <h3>扫码连接与配对</h3>
        <span v-if="status.pendingPairing" class="bot-lan-pill running">等待确认 · {{ status.pendingPairing.userAgent || '移动设备' }}</span>
      </header>

      <div class="bot-card-body bot-lan-unified-connect">
        <div class="bot-lan-qr-pane">
          <svg
            v-if="qr"
            class="bot-lan-qr-svg"
            :viewBox="`0 0 ${qr.viewBoxSize} ${qr.viewBoxSize}`"
            role="img"
            :aria-label="`扫码打开 ${activeUrl}`"
            shape-rendering="crispEdges"
          >
            <rect width="100%" height="100%" fill="#ffffff" />
            <path :d="qr.path" fill="#111827" />
          </svg>
        </div>

        <div class="bot-lan-connect-stack">
          <div class="bot-field">
            <label for="bot-lan-nic">连接地址</label>
            <div v-if="status.urls.length > 1" class="bot-lan-nic-row">
              <select id="bot-lan-nic" v-model="selectedUrl">
                <option v-for="url in status.urls" :key="url" :value="url">{{ url }}</option>
              </select>
            </div>
            <div class="bot-lan-url-row">
              <code>{{ activeUrl || '未检测到局域网 IP' }}</code>
              <button type="button" :disabled="!activeUrl" @click="copyUrl">
                <UiIcon :name="copied ? 'check' : 'copy'" :size="14" />
                <span>{{ copied ? '已复制' : '复制' }}</span>
              </button>
            </div>
          </div>

          <form class="bot-field" @submit.prevent="confirmPair">
            <label for="bot-lan-code">设备配对</label>
            <div class="bot-lan-pair-form">
              <input
                id="bot-lan-code"
                v-model="pairCode"
                type="text"
                inputmode="numeric"
                maxlength="4"
                placeholder="4 位配对码"
                class="bot-lan-code-input"
                :disabled="pairing"
              />
              <input
                v-model="deviceName"
                type="text"
                maxlength="80"
                placeholder="设备备注名（可选）"
                class="bot-lan-name-input"
                :disabled="pairing"
              />
              <button type="submit" class="primary" :disabled="pairing || pairCode.trim().length !== 4">
                {{ pairing ? '确认中…' : '确认配对' }}
              </button>
            </div>
          </form>
        </div>
      </div>
    </div>

    <div class="bot-lan-card bot-structured-card">
      <header class="bot-card-header">
        <h3>已配对设备</h3>
        <span class="bot-lan-count">{{ status?.devices.length ?? 0 }}</span>
      </header>

      <div class="bot-card-body">
        <div v-if="status?.devices.length" class="bot-lan-devices">
          <div v-for="dev in status.devices" :key="dev.id" class="bot-lan-device-row">
            <div class="bot-lan-device-meta">
              <strong>{{ dev.name }}</strong>
              <small>{{ dev.userAgent || '未知客户端' }} · 最近活跃 {{ formatTime(dev.lastSeenAt) }}</small>
            </div>
            <button type="button" class="bot-lan-revoke-btn" :disabled="revokingId === dev.id" @click="revoke(dev.id, dev.name)">
              {{ revokingId === dev.id ? '移除中…' : '移除' }}
            </button>
          </div>
        </div>
        <p v-else class="bot-lan-empty">暂无已配对设备</p>
      </div>
    </div>
  </section>
</template>
