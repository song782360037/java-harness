<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type ModelProfile, type Workspace } from '../api'
import { botApi, type BotCard, type BotRecord } from '../bots/api'
import { qrSvgData } from '../bots/qr'
import UiIcon from '../UiIcon.vue'
import {
  imApi,
  type ImChannelDraft,
  type ImChannelView,
  type ImDeliveryLog,
  type ImMeta,
  type ImPeer,
  type ImPlatformId,
} from './api'

const props = defineProps<{ workspaces: Workspace[] }>()
const emit = defineEmits<{ busy: [value: boolean] }>()

const meta = ref<ImMeta>({ platforms: [], events: [] })
const channels = ref<ImChannelView[]>([])
const bots = ref<BotRecord[]>([])
const profiles = ref<ModelProfile[]>([])
const selectedId = ref('')
const creating = ref(false)

const peers = ref<ImPeer[]>([])
const deliveries = ref<ImDeliveryLog[]>([])

const loading = ref(true)
const saving = ref(false)
const testing = ref(false)
const error = ref('')
const notice = ref('')

// Channel draft form state
const form = ref<ImChannelDraft>(emptyDraft())
const pairCode = ref('')
const pairDisplayName = ref('')
const manualPeerType = ref<'PRIVATE' | 'GROUP'>('PRIVATE')
const manualPeerId = ref('')
const manualPeerName = ref('')

// WeChat ClawBot QR login state
const qrSessionId = ref('')
const qrContent = ref('')
const qrStatusText = ref('')
const qrLoading = ref(false)
let qrTimer: number | undefined
let statusTimer: number | undefined

const selectedChannel = computed(() => channels.value.find(c => c.id === selectedId.value) || null)

const qrGraphic = computed(() => {
  if (!qrContent.value) return null
  try {
    return qrSvgData(qrContent.value)
  } catch {
    return null
  }
})

function emptyDraft(platform: ImPlatformId = 'FEISHU'): ImChannelDraft {
  return {
    id: '',
    name: '',
    platform,
    enabled: true,
    targetMode: 'BOT',
    targetBotId: bots.value.find(b => b.main)?.id || bots.value[0]?.id || '',
    targetWorkspaceId: props.workspaces[0]?.id || '',
    modelProfileId: 'default',
    approvalMode: 'SMART',
    groupRequireMention: true,
    allowRemoteApproval: true,
    config: defaultConfigFor(platform),
    secrets: {},
    subscribedEvents: meta.value.events.map(e => e.id),
    revision: 0,
  }
}

function defaultConfigFor(platform: ImPlatformId): Record<string, string> {
  switch (platform) {
    case 'WECHAT':
      return { baseUrl: 'https://ilinkai.weixin.qq.com', proxyUrl: '' }
    case 'WECOM':
      return { botId: '', wsUrl: 'wss://openws.work.weixin.qq.com', proxyUrl: '' }
    case 'FEISHU':
      return { appId: '', baseUrl: 'https://open.feishu.cn', proxyUrl: '' }
    case 'TELEGRAM':
      return { apiBaseUrl: 'https://api.telegram.org', proxyUrl: '' }
    case 'QQ_ONEBOT':
      return { wsMode: 'FORWARD', wsUrl: 'ws://127.0.0.1:3001', reversePort: '8081' }
    case 'QQ_OFFICIAL':
      return { appId: '', apiBaseUrl: 'https://api.sgroup.qq.com', proxyUrl: '' }
  }
}

function loadDraftFromChannel(ch: ImChannelView) {
  form.value = {
    id: ch.id,
    name: ch.name,
    platform: ch.platform,
    enabled: ch.enabled,
    targetMode: ch.targetMode,
    targetBotId: ch.targetBotId,
    targetWorkspaceId: ch.targetWorkspaceId,
    modelProfileId: ch.modelProfileId || 'default',
    approvalMode: ch.approvalMode || 'SMART',
    groupRequireMention: ch.groupRequireMention,
    allowRemoteApproval: ch.allowRemoteApproval,
    config: { ...defaultConfigFor(ch.platform), ...ch.config },
    secrets: {},
    subscribedEvents: [...ch.subscribedEvents],
    revision: ch.revision,
  }
}

watch(
  () => form.value.platform,
  nextPlatform => {
    if (!creating.value) return
    form.value.config = { ...defaultConfigFor(nextPlatform) }
    form.value.secrets = {}
  },
)

async function loadAll(preserveSelection = true) {
  try {
    const [m, list, botWs, modelList] = await Promise.all([
      imApi.meta(),
      imApi.listChannels(),
      botApi.workspace().catch(() => ({ bots: [] as BotCard[] })),
      api<ModelProfile[]>('/model-profiles').catch(() => [] as ModelProfile[]),
    ])
    meta.value = m
    channels.value = list
    bots.value = (botWs.bots || []).map(card => card.bot)
    profiles.value = modelList
    if (!creating.value) {
      if (preserveSelection && selectedId.value && list.some(c => c.id === selectedId.value)) {
        const ch = list.find(c => c.id === selectedId.value)!
        loadDraftFromChannel(ch)
        await loadChannelDetails(ch.id)
      } else if (list.length > 0) {
        selectedId.value = list[0].id
        loadDraftFromChannel(list[0])
        await loadChannelDetails(list[0].id)
      } else {
        selectedId.value = ''
        peers.value = []
        deliveries.value = []
      }
    }
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '加载 IM 渠道失败'
  } finally {
    loading.value = false
  }
}

async function loadChannelDetails(id: string) {
  if (!id) return
  try {
    const [p, d] = await Promise.all([imApi.listPeers(id), imApi.listDeliveries(id, 30)])
    peers.value = p
    deliveries.value = d
  } catch {
    // Ignore transient refresh error.
  }
}

async function refreshStatusOnly() {
  if (saving.value || creating.value) return
  try {
    channels.value = await imApi.listChannels()
    if (selectedId.value) {
      await loadChannelDetails(selectedId.value)
    }
  } catch {
    // Silent background refresh.
  }
}

function startCreate(platform: ImPlatformId = 'FEISHU') {
  stopQrPoll()
  creating.value = true
  selectedId.value = ''
  error.value = ''
  notice.value = ''
  form.value = emptyDraft(platform)
  peers.value = []
  deliveries.value = []
}

async function selectChannel(ch: ImChannelView) {
  stopQrPoll()
  creating.value = false
  selectedId.value = ch.id
  error.value = ''
  notice.value = ''
  loadDraftFromChannel(ch)
  await loadChannelDetails(ch.id)
}

function toggleEvent(eventId: string) {
  const idx = form.value.subscribedEvents.indexOf(eventId)
  if (idx >= 0) form.value.subscribedEvents.splice(idx, 1)
  else form.value.subscribedEvents.push(eventId)
}

async function saveChannel() {
  if (saving.value) return
  saving.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const saved = form.value.id
      ? await imApi.updateChannel(form.value.id, form.value)
      : await imApi.createChannel(form.value)
    creating.value = false
    selectedId.value = saved.id
    await loadAll(true)
    notice.value = `渠道「${saved.name}」已保存${saved.enabled ? '并启动连接' : ''}。`
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存渠道失败'
  } finally {
    saving.value = false
    emit('busy', false)
  }
}

async function toggleEnabled() {
  if (!selectedChannel.value || saving.value) return
  saving.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const updated = await imApi.toggleChannel(selectedChannel.value.id, !selectedChannel.value.enabled)
    await loadAll(true)
    notice.value = updated.enabled ? '渠道已启用，正在建立长连接。' : '渠道已停用并断开连接。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '切换状态失败'
  } finally {
    saving.value = false
    emit('busy', false)
  }
}

async function deleteChannel() {
  if (!selectedChannel.value || saving.value) return
  if (!window.confirm(`确定删除 IM 渠道「${selectedChannel.value.name}」及其授权白名单？`)) return
  saving.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    await imApi.deleteChannel(selectedChannel.value.id)
    stopQrPoll()
    selectedId.value = ''
    await loadAll(false)
    notice.value = 'IM 渠道已删除。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '删除渠道失败'
  } finally {
    saving.value = false
    emit('busy', false)
  }
}

async function sendTest() {
  if (!selectedChannel.value || testing.value) return
  testing.value = true
  error.value = ''
  notice.value = ''
  try {
    const res = await imApi.testChannel(selectedChannel.value.id, {})
    await loadChannelDetails(selectedChannel.value.id)
    if (res.errors.length) {
      error.value = `成功 ${res.sent}/${res.total}，失败：${res.errors.join('；')}`
    } else {
      notice.value = `测试通知已成功送达 ${res.sent} 个授权对象。`
    }
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '发送测试通知失败'
  } finally {
    testing.value = false
  }
}

async function startWeChatQr() {
  if (!selectedChannel.value || qrLoading.value) return
  stopQrPoll()
  qrLoading.value = true
  error.value = ''
  qrStatusText.value = '正在向微信 ClawBot (iLink) 申请登录二维码…'
  try {
    const res = await imApi.startWeChatQr(selectedChannel.value.id)
    qrSessionId.value = res.sessionId
    qrContent.value = res.qrcodeImgContent
    qrStatusText.value = '请使用手机微信扫描下方二维码并确认授权'
    scheduleQrPoll(selectedChannel.value.id, res.sessionId)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '申请微信二维码失败'
    qrStatusText.value = ''
  } finally {
    qrLoading.value = false
  }
}

function scheduleQrPoll(channelId: string, sessionId: string) {
  qrTimer = window.setTimeout(async () => {
    if (qrSessionId.value !== sessionId) return
    try {
      const res = await imApi.pollWeChatQr(channelId, sessionId)
      qrStatusText.value = res.detail
      if (res.bound) {
        stopQrPoll()
        notice.value = res.detail
        await loadAll(true)
        return
      }
      if (res.status === 'expired') {
        stopQrPoll()
        return
      }
      scheduleQrPoll(channelId, sessionId)
    } catch (cause) {
      qrStatusText.value = cause instanceof Error ? cause.message : '二维码状态查询失败'
      stopQrPoll()
    }
  }, 2000)
}

function stopQrPoll() {
  if (qrTimer) {
    window.clearTimeout(qrTimer)
    qrTimer = undefined
  }
  qrSessionId.value = ''
  qrContent.value = ''
}

async function confirmPairing() {
  if (!selectedChannel.value) return
  const code = pairCode.value.trim()
  if (!/^\d{4}$/.test(code)) {
    error.value = '请输入 IM 回复中的 4 位数字配对码'
    return
  }
  error.value = ''
  notice.value = ''
  try {
    const peer = await imApi.confirmPair(selectedChannel.value.id, {
      code,
      displayName: pairDisplayName.value.trim(),
    })
    pairCode.value = ''
    pairDisplayName.value = ''
    notice.value = `已放行「${peer.displayName}」，现在可以直接双向对话并接收主动推送。`
    await loadAll(true)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '配对确认失败'
  }
}

async function addManualPeer() {
  if (!selectedChannel.value || !manualPeerId.value.trim()) return
  error.value = ''
  notice.value = ''
  try {
    await imApi.addPeer(selectedChannel.value.id, {
      peerType: manualPeerType.value,
      peerId: manualPeerId.value.trim(),
      displayName: manualPeerName.value.trim() || manualPeerId.value.trim(),
      pushEnabled: true,
    })
    manualPeerId.value = ''
    manualPeerName.value = ''
    await loadAll(true)
    notice.value = '已添加到授权白名单。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '添加白名单失败'
  }
}

async function togglePeerPush(peer: ImPeer) {
  if (!selectedChannel.value) return
  try {
    await imApi.togglePeer(selectedChannel.value.id, peer.id, !peer.pushEnabled)
    await loadChannelDetails(selectedChannel.value.id)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '更新推送开关失败'
  }
}

async function removePeer(peer: ImPeer) {
  if (!selectedChannel.value) return
  try {
    await imApi.deletePeer(selectedChannel.value.id, peer.id)
    await loadAll(true)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '移除白名单失败'
  }
}

function statusClass(status: string | undefined) {
  switch (status) {
    case 'CONNECTED':
      return 'connected'
    case 'CONNECTING':
      return 'connecting'
    case 'ERROR':
      return 'error'
    default:
      return ''
  }
}

function statusLabel(status: string | undefined) {
  switch (status) {
    case 'CONNECTED':
      return '在线'
    case 'CONNECTING':
      return '连接中'
    case 'ERROR':
      return '异常'
    default:
      return '未连接'
  }
}

onMounted(() => {
  void loadAll(false)
  statusTimer = window.setInterval(() => void refreshStatusOnly(), 5000)
})

onUnmounted(() => {
  stopQrPoll()
  if (statusTimer) window.clearInterval(statusTimer)
})
</script>

<template>
  <section class="im-console" aria-label="双向 IM 渠道配置">
    <aside class="im-rail">
      <div class="im-rail-heading">
        <h2>IM 渠道</h2>
        <span>{{ channels.length }}</span>
      </div>
      <button type="button" class="primary" :disabled="saving" @click="startCreate('FEISHU')">
        <UiIcon name="plus" :size="15" /> 添加 IM 渠道
      </button>
      <div class="im-channel-list">
        <button
          v-for="ch in channels"
          :key="ch.id"
          type="button"
          class="im-channel-item"
          :class="{ selected: !creating && selectedId === ch.id }"
          @click="selectChannel(ch)"
        >
          <span class="im-status-dot" :class="statusClass(ch.connection?.status)" />
          <span class="im-channel-meta">
            <span class="im-channel-name">{{ ch.name }}</span>
            <span class="im-channel-sub">{{ ch.platformLabel }} · {{ ch.peerCount }} 授权对象</span>
          </span>
        </button>
        <p v-if="!loading && !channels.length && !creating" class="im-hint">
          尚未配置 IM 渠道。点击上方按钮接入微信 ClawBot、企业微信、飞书、Telegram 或 QQ。
        </p>
      </div>
    </aside>

    <div class="im-detail">
      <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
      <p v-if="notice" role="status" class="saved-note">{{ notice }}</p>

      <template v-if="creating || selectedChannel">
        <form class="im-card" @submit.prevent="saveChannel">
          <div class="im-card-header">
            <h3>{{ creating ? '新增双向 IM 渠道' : selectedChannel?.name }}</h3>
            <div v-if="selectedChannel" class="im-actions">
              <span class="im-badge" :class="statusClass(selectedChannel.connection?.status)">
                {{ statusLabel(selectedChannel.connection?.status) }}
                <template v-if="selectedChannel.connection?.detail"> · {{ selectedChannel.connection.detail }}</template>
              </span>
              <button type="button" :disabled="saving" @click="toggleEnabled">
                {{ selectedChannel.enabled ? '停用' : '启用' }}
              </button>
              <button type="button" :disabled="testing" @click="sendTest">
                {{ testing ? '发送中…' : '发送测试通知' }}
              </button>
              <button type="button" class="danger" :disabled="saving" @click="deleteChannel">删除</button>
            </div>
          </div>

          <div class="im-grid">
            <div class="im-field">
              <label>渠道名称</label>
              <input v-model="form.name" required maxlength="100" placeholder="例如 办公飞书 / 私人微信 ClawBot" />
            </div>
            <div class="im-field">
              <label>IM 平台（免公网 IP 长连接 / 轮询）</label>
              <select v-model="form.platform" :disabled="!creating">
                <option v-for="p in meta.platforms" :key="p.id" :value="p.id">{{ p.label }}</option>
              </select>
            </div>

            <!-- 平台专属凭据配置 -->
            <template v-if="form.platform === 'WECHAT'">
              <div class="im-field">
                <label>iLink API 地址</label>
                <input v-model="form.config.baseUrl" placeholder="https://ilinkai.weixin.qq.com" spellcheck="false" />
              </div>
              <div class="im-field">
                <label>代理地址（可选）</label>
                <input v-model="form.config.proxyUrl" placeholder="http://127.0.0.1:7890" spellcheck="false" />
              </div>
              <div class="im-field full">
                <label>Bot Token（推荐保存后直接点击下方「微信扫码登录」自动填充）</label>
                <input
                  v-model="form.secrets.botToken"
                  type="password"
                  autocomplete="new-password"
                  :placeholder="selectedChannel?.secretsConfigured?.botToken ? '已保存（留空保持不变）' : '保存后可扫码自动获取'"
                />
              </div>
            </template>

            <template v-else-if="form.platform === 'WECOM'">
              <div class="im-field">
                <label>智能机器人 Bot ID</label>
                <input v-model="form.config.botId" required placeholder="企业微信后台生成的 Bot ID" spellcheck="false" />
              </div>
              <div class="im-field">
                <label>长连接 Secret</label>
                <input
                  v-model="form.secrets.secret"
                  type="password"
                  autocomplete="new-password"
                  :required="creating"
                  :placeholder="selectedChannel?.secretsConfigured?.secret ? '已保存（留空保持不变）' : '填写长连接 Secret'"
                />
              </div>
              <div class="im-field full">
                <label>WebSocket 网关地址</label>
                <input v-model="form.config.wsUrl" placeholder="wss://openws.work.weixin.qq.com" spellcheck="false" />
              </div>
            </template>

            <template v-else-if="form.platform === 'FEISHU'">
              <div class="im-field">
                <label>飞书 App ID</label>
                <input v-model="form.config.appId" required placeholder="cli_xxxxxxxx" spellcheck="false" />
              </div>
              <div class="im-field">
                <label>飞书 App Secret</label>
                <input
                  v-model="form.secrets.appSecret"
                  type="password"
                  autocomplete="new-password"
                  :required="creating"
                  :placeholder="selectedChannel?.secretsConfigured?.appSecret ? '已保存（留空保持不变）' : '填写 App Secret'"
                />
              </div>
              <div class="im-field full">
                <label>开放平台地址（飞书国内默认 open.feishu.cn，海外 Lark 填 open.larksuite.com）</label>
                <input v-model="form.config.baseUrl" placeholder="https://open.feishu.cn" spellcheck="false" />
              </div>
            </template>

            <template v-else-if="form.platform === 'TELEGRAM'">
              <div class="im-field full">
                <label>Bot Token（从 @BotFather 获取）</label>
                <input
                  v-model="form.secrets.botToken"
                  type="password"
                  autocomplete="new-password"
                  :required="creating"
                  :placeholder="selectedChannel?.secretsConfigured?.botToken ? '已保存（留空保持不变）' : '123456:ABC-DEF...'"
                />
              </div>
              <div class="im-field">
                <label>API Base URL（可选自建反代）</label>
                <input v-model="form.config.apiBaseUrl" placeholder="https://api.telegram.org" spellcheck="false" />
              </div>
              <div class="im-field">
                <label>HTTP 代理地址（可选）</label>
                <input v-model="form.config.proxyUrl" placeholder="http://127.0.0.1:7890" spellcheck="false" />
              </div>
            </template>

            <template v-else-if="form.platform === 'QQ_ONEBOT'">
              <div class="im-field">
                <label>OneBot v11 连接方向</label>
                <select v-model="form.config.wsMode">
                  <option value="FORWARD">正向 WS（主动连 NapCat / LLOneBot）</option>
                  <option value="REVERSE">反向 WS（本地监听端口等待客户端连入）</option>
                </select>
              </div>
              <div v-if="form.config.wsMode !== 'REVERSE'" class="im-field">
                <label>OneBot WebSocket 地址</label>
                <input v-model="form.config.wsUrl" required placeholder="ws://127.0.0.1:3001" spellcheck="false" />
              </div>
              <div v-else class="im-field">
                <label>本地监听端口（1024–65535）</label>
                <input v-model="form.config.reversePort" type="number" min="1024" max="65535" placeholder="8081" />
              </div>
              <div class="im-field full">
                <label>Access Token（可选）</label>
                <input
                  v-model="form.secrets.accessToken"
                  type="password"
                  autocomplete="new-password"
                  :placeholder="selectedChannel?.secretsConfigured?.accessToken ? '已保存（留空保持不变）' : '与 OneBot 侧一致的 Token'"
                />
              </div>
            </template>

            <template v-else-if="form.platform === 'QQ_OFFICIAL'">
              <div class="im-field">
                <label>QQ 开放平台 AppID</label>
                <input v-model="form.config.appId" required placeholder="机器人 AppID" spellcheck="false" />
              </div>
              <div class="im-field">
                <label>ClientSecret</label>
                <input
                  v-model="form.secrets.clientSecret"
                  type="password"
                  autocomplete="new-password"
                  :required="creating"
                  :placeholder="selectedChannel?.secretsConfigured?.clientSecret ? '已保存（留空保持不变）' : '填写 ClientSecret'"
                />
              </div>
              <div class="im-field full">
                <label>API 地址（沙箱可改为 https://sandbox.api.sgroup.qq.com）</label>
                <input v-model="form.config.apiBaseUrl" placeholder="https://api.sgroup.qq.com" spellcheck="false" />
              </div>
            </template>

            <!-- 独立会话目标模式 -->
            <div class="im-field">
              <label>IM 独立会话绑定模式</label>
              <select v-model="form.targetMode">
                <option value="BOT">Bot 模式（继承人设、资料库、技能与记忆，独立会话隔离）</option>
                <option value="WORKSPACE">普通工作区模式（直接映射独立主工作台会话）</option>
              </select>
            </div>
            <div v-if="form.targetMode === 'BOT'" class="im-field">
              <label>默认绑定 Bot</label>
              <select v-model="form.targetBotId">
                <option v-for="b in bots" :key="b.id" :value="b.id">{{ b.name }}（{{ b.roleSummary }}）</option>
              </select>
            </div>
            <div v-else class="im-field">
              <label>绑定工作区</label>
              <select v-model="form.targetWorkspaceId">
                <option value="">不绑定工作区（仅聊天）</option>
                <option v-for="ws in workspaces" :key="ws.id" :value="ws.id">{{ ws.name }}</option>
              </select>
            </div>

            <div class="im-field">
              <label>默认模型配置</label>
              <select v-model="form.modelProfileId">
                <option v-for="m in profiles" :key="m.id" :value="m.id">{{ m.displayName }}（{{ m.modelName }}）</option>
              </select>
            </div>
            <div class="im-field">
              <label>命令与文件审批策略</label>
              <select v-model="form.approvalMode">
                <option value="MANUAL">手动审批</option>
                <option value="SMART">智能审批（推荐）</option>
                <option value="FULL_ACCESS">完全访问</option>
              </select>
            </div>
          </div>

          <div class="im-checks">
            <label class="im-check">
              <input v-model="form.enabled" type="checkbox" />
              <span>启用该渠道</span>
            </label>
            <label class="im-check">
              <input v-model="form.groupRequireMention" type="checkbox" />
              <span>群聊仅响应 @机器人 或 / 指令</span>
            </label>
            <label class="im-check">
              <input v-model="form.allowRemoteApproval" type="checkbox" />
              <span>允许在 IM 中远程审批命令与文件修改</span>
            </label>
          </div>

          <div>
            <p class="im-hint" style="margin-bottom: 8px"><strong>主动推送订阅事件</strong>（推送到下方所有已开启推送的授权对象）：</p>
            <div class="im-checks">
              <label v-for="ev in meta.events" :key="ev.id" class="im-check">
                <input
                  type="checkbox"
                  :checked="form.subscribedEvents.includes(ev.id)"
                  @change="toggleEvent(ev.id)"
                />
                <span>{{ ev.label }}</span>
              </label>
            </div>
          </div>

          <div class="im-actions">
            <button type="submit" class="primary" :disabled="saving">
              {{ saving ? '保存中…' : creating ? '创建渠道' : '保存并重连' }}
            </button>
            <button v-if="creating" type="button" @click="creating = false">取消</button>
          </div>
        </form>

        <!-- 微信 ClawBot 扫码登录卡片 -->
        <section v-if="selectedChannel && selectedChannel.platform === 'WECHAT'" class="im-card">
          <div class="im-card-header">
            <h3>微信 ClawBot 扫码登录</h3>
            <button type="button" class="primary" :disabled="qrLoading" @click="startWeChatQr">
              <UiIcon name="scan" :size="15" /> {{ qrLoading ? '获取中…' : '生成微信登录二维码' }}
            </button>
          </div>
          <p class="im-hint">
            使用微信官方 ClawBot（iLink）协议，手机微信扫码确认后自动加密保存凭据并建立免公网 IP 长轮询连接。
          </p>
          <div v-if="qrGraphic || qrStatusText" class="im-qr-box">
            <svg
              v-if="qrGraphic"
              class="im-qr-svg"
              :viewBox="`0 0 ${qrGraphic.size} ${qrGraphic.size}`"
              aria-label="微信 ClawBot 登录二维码"
            >
              <rect :width="qrGraphic.size" :height="qrGraphic.size" fill="#ffffff" />
              <path :d="qrGraphic.path" fill="#111111" />
            </svg>
            <div>
              <strong>{{ qrStatusText }}</strong>
              <p class="im-hint">绑定成功后，在微信联系人的 ClawBot 窗口直接发消息即可对话与接收推送。</p>
            </div>
          </div>
        </section>

        <!-- 授权白名单与 4 位配对码确认 -->
        <section v-if="selectedChannel" class="im-card">
          <div class="im-card-header">
            <h3>授权白名单与配对确认</h3>
          </div>
          <p class="im-hint">
            未授权来源的消息会自动拦截并回复 4 位配对码；在下方输入配对码一键放行，或手动录入已知的 UserID / ChatID / 群号。
          </p>

          <div v-if="selectedChannel.pendingPairings?.length" class="im-pair-banner">
            <strong>等待确认的配对请求：</strong>
            <div v-for="p in selectedChannel.pendingPairings" :key="p.id" class="im-hint">
              配对码 <strong>{{ p.code }}</strong> · {{ p.senderName || p.peerId }}（{{ p.peerType === 'GROUP' ? '群聊' : '私聊' }} · {{ p.peerId }}）
            </div>
          </div>

          <form class="im-inline-form" @submit.prevent="confirmPairing">
            <input v-model="pairCode" maxlength="4" placeholder="输入 4 位配对码" style="width: 140px" />
            <input v-model="pairDisplayName" maxlength="80" placeholder="备注名称（可选）" style="width: 180px" />
            <button type="submit" class="primary">确认配对放行</button>
          </form>

          <form class="im-inline-form" @submit.prevent="addManualPeer">
            <select v-model="manualPeerType">
              <option value="PRIVATE">私聊</option>
              <option value="GROUP">群聊</option>
            </select>
            <input v-model="manualPeerId" placeholder="手动添加 chat_id / open_id / QQ号" style="min-width: 220px" />
            <input v-model="manualPeerName" placeholder="备注名" style="width: 140px" />
            <button type="submit">手动添加白名单</button>
          </form>

          <div v-if="peers.length" style="display: flex; flex-direction: column; gap: 8px">
            <div v-for="peer in peers" :key="peer.id" class="im-peer-row">
              <div class="im-peer-info">
                <strong>{{ peer.displayName }} <span class="im-badge">{{ peer.peerType === 'GROUP' ? '群聊' : '私聊' }}</span></strong>
                <small>ID: {{ peer.peerId }}</small>
              </div>
              <div class="im-actions">
                <button type="button" @click="togglePeerPush(peer)">
                  {{ peer.pushEnabled ? '主动推送：开' : '主动推送：关' }}
                </button>
                <button type="button" class="danger" @click="removePeer(peer)">移除</button>
              </div>
            </div>
          </div>
          <p v-else class="im-hint">暂无已授权对象。请先在对应 IM 中向机器人发送任意消息获取 4 位配对码。</p>
        </section>

        <!-- 最近收发审计记录 -->
        <section v-if="selectedChannel" class="im-card">
          <div class="im-card-header">
            <h3>最近收发记录</h3>
            <button type="button" @click="loadChannelDetails(selectedChannel.id)">刷新</button>
          </div>
          <div v-if="deliveries.length" style="display: flex; flex-direction: column; gap: 6px">
            <div v-for="item in deliveries" :key="item.id" class="im-delivery-row">
              <div class="im-peer-info">
                <strong>
                  [{{ item.direction === 'INBOUND' ? '入站' : '出站' }} · {{ item.eventKind }}]
                  {{ item.summary || '(无摘要)' }}
                </strong>
                <small>{{ item.peerId }} {{ item.detail ? '· ' + item.detail : '' }}</small>
              </div>
              <span class="im-badge" :class="item.status === 'SUCCESS' ? 'connected' : 'error'">
                {{ item.status === 'SUCCESS' ? '成功' : '失败' }}
              </span>
            </div>
          </div>
          <p v-else class="im-hint">暂无收发日志。</p>
        </section>
      </template>

      <div v-else class="im-card">
        <h3>接入双向 IM 机器人（7×24 在线办公）</h3>
        <p class="im-hint">
          支持微信官方 ClawBot、企业微信智能机器人长连接、飞书长连接、Telegram 与 QQ（OneBot v11 + 官方开放平台），全平台免公网 IP。
          IM 对话与桌面端会话相互隔离，支持流式交互卡片、按钮远程审批、AI 提问回复、多模态附件与全系统主动事件推送。
        </p>
        <div class="im-actions">
          <button type="button" class="primary" @click="startCreate('WECHAT')">接入微信 ClawBot</button>
          <button type="button" @click="startCreate('WECOM')">接入企业微信</button>
          <button type="button" @click="startCreate('FEISHU')">接入飞书</button>
          <button type="button" @click="startCreate('TELEGRAM')">接入 Telegram</button>
          <button type="button" @click="startCreate('QQ_ONEBOT')">接入 QQ (OneBot)</button>
          <button type="button" @click="startCreate('QQ_OFFICIAL')">接入 QQ 官方平台</button>
        </div>
      </div>
    </div>
  </section>
</template>
