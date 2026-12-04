<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import UiIcon from '../UiIcon.vue'
import BotLookAvatar from '../bots/BotLookAvatar.vue'
import BotMarkdownContent from '../bots/BotMarkdownContent.vue'
import BotSkillFilesModal from '../bots/BotSkillFilesModal.vue'
import BotSkillOfferCard from '../bots/BotSkillOfferCard.vue'
import PhoneBotList from './PhoneBotList.vue'
import PhoneDetailSheet, { type PhonePreviewFile, type PhoneSheetTab } from './PhoneDetailSheet.vue'
import PhoneMiniAppModal from './PhoneMiniAppModal.vue'
import PhonePairingView from './PhonePairingView.vue'
import {
  botStatusLabel,
  extractBotApps,
  formatElapsed,
  formatTimeDivider,
  isImageMediaType,
  miniAppIconName,
  parseAttachments,
  parseSuggestions,
  shouldShowTimeDivider,
  type BotCard,
  type BotEntry,
  type BotFile,
  type BotLanDevice,
  type BotMiniApp,
  type BotMiniAppBundle,
  type BotSkillFileContent,
  type BotSkillFileView,
  type BotSkillOffer,
  type BotThreadSnapshot,
  type BotWorkspaceSnapshot,
  type IslandNotice,
  type PendingBotApproval,
  type StreamingReply,
  type UploadedAttachment,
} from '../bots/api'
import {
  lanApi,
  LanUnauthorizedError,
  normalizeLanAvatarUrl,
  type LanPairRequest,
} from './lanApi'

const OPEN_BOT_KEY = 'harness.phone.openBotId'

type Stage = 'loading' | 'pairing' | 'ready' | 'removed'
type ConnState = 'online' | 'reconnecting' | 'offline'

const stage = ref<Stage>('loading')
const wasPaired = ref(false)
const connectionState = ref<ConnState>('online')
const device = ref<BotLanDevice | null>(null)
const allowRemoteApproval = ref(false)
const pairInfo = ref<LanPairRequest | null>(null)
const pairCountdownSec = ref(0)
const pairError = ref('')

const workspace = ref<BotWorkspaceSnapshot | null>(null)
const openBotId = ref<string>(readSavedBotId())
const thread = ref<BotThreadSnapshot | null>(null)
const approvals = ref<PendingBotApproval[]>([])
const streamingByBot = ref<Record<string, StreamingReply>>({})

// Chat state
const timelineRef = ref<HTMLElement | null>(null)
const fileInputRef = ref<HTMLInputElement | null>(null)
const composerInputRef = ref<HTMLTextAreaElement | null>(null)
const composerText = ref('')
function resizeComposer() {
  const el = composerInputRef.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = `${Math.min(120, Math.max(40, el.scrollHeight))}px`
}
watch(composerText, () => { void nextTick(resizeComposer) })
function onPhoneKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || event.defaultPrevented) return
  if (lightboxSrc.value) { event.preventDefault(); lightboxSrc.value = ''; return }
  if (skillFilesModal.value) { event.preventDefault(); skillFilesModal.value = null; return }
  if (openAppBundle.value) { event.preventDefault(); openAppBundle.value = null; return }
  if (sheetOpen.value) { event.preventDefault(); sheetOpen.value = false }
}
const quoteEntry = ref<BotEntry | null>(null)
const pendingAttachments = ref<UploadedAttachment[]>([])
const uploadingFiles = ref(false)
const sending = ref(false)
const confirmingDeleteSeq = ref<number | null>(null)
const copiedSeq = ref<number | null>(null)
const viewingMiniApp = ref<{ id: string; name: string } | null>(null)
const nowMs = ref(Date.now())
const errorToast = ref('')
let errorToastTimer: ReturnType<typeof setTimeout> | null = null

// Cross-bot reply toast
const replyToast = ref<{ id: number; botId: string; botName: string; text: string } | null>(null)
let replyToastTimer: ReturnType<typeof setTimeout> | null = null

// Bottom sheet drawer
const sheetOpen = ref(false)
const sheetTab = ref<PhoneSheetTab>('activity')
const previewFile = ref<PhonePreviewFile | null>(null)
const highlightedPlaybookId = ref<string | null>(null)

// Full-screen Mobile Mini App Viewer
const openAppBundle = ref<BotMiniAppBundle | null>(null)

// Lightbox & Skill Files Modal
const lightboxSrc = ref('')
const lightboxAlt = ref('')
const phoneAutoScroll = ref(true)
const skillFilesModal = ref<{
  title: string
  subtitle: string
  loadFiles: () => Promise<BotSkillFileView[]>
  loadFile: (path: string) => Promise<BotSkillFileContent>
} | null>(null)

// Theme (3-way: system -> light -> dark)
type ThemePref = 'system' | 'light' | 'dark'
type HarnessThemeApi = {
  preference?: string
  colorScheme?: 'light' | 'dark'
  setPreference: (v: ThemePref) => void
  subscribe?: (fn: () => void) => () => void
}
function readThemePref(): ThemePref {
  const api = (window as unknown as { harnessTheme?: HarnessThemeApi }).harnessTheme
  const raw = api?.preference
  if (raw === 'system' || raw === 'light' || raw === 'dark') return raw
  if (api?.colorScheme === 'dark') return 'dark'
  return raw ? 'light' : 'system'
}
const themePref = ref<ThemePref>(readThemePref())

// Timers & EventSource handles
let pairPollTimer: ReturnType<typeof setTimeout> | null = null
let countdownTimer: ReturnType<typeof setInterval> | null = null
let tickTimer: ReturnType<typeof setInterval> | null = null
let eventSource: EventSource | null = null
let reconnectTimer: ReturnType<typeof setTimeout> | null = null
let reconnectDelayMs = 1000
let refreshInFlight = false
let refreshPending = false

function readSavedBotId(): string {
  try {
    return window.localStorage.getItem(OPEN_BOT_KEY) || ''
  } catch {
    return ''
  }
}

function saveOpenBotId(id: string) {
  try {
    if (id) window.localStorage.setItem(OPEN_BOT_KEY, id)
    else window.localStorage.removeItem(OPEN_BOT_KEY)
  } catch {
    // Ignore private browsing storage errors.
  }
}

function showError(message: string) {
  errorToast.value = message
  if (errorToastTimer) clearTimeout(errorToastTimer)
  errorToastTimer = setTimeout(() => {
    errorToast.value = ''
  }, 3600)
}

function toggleTheme() {
  const api = (window as unknown as { harnessTheme?: HarnessThemeApi }).harnessTheme
  if (!api) return
  const order: ThemePref[] = ['system', 'light', 'dark']
  const cur = readThemePref()
  const next = order[(order.indexOf(cur) + 1) % order.length]
  api.setPreference(next)
  themePref.value = next
}

const themeIconName = computed<'monitor' | 'moon' | 'sun'>(() =>
  themePref.value === 'system' ? 'monitor' : themePref.value === 'dark' ? 'moon' : 'sun',
)
const themeTitle = computed(() =>
  themePref.value === 'system'
    ? '外观：跟随系统（点击切到浅色）'
    : themePref.value === 'light'
      ? '外观：浅色（点击切到深色）'
      : '外观：深色（点击切到跟随系统）',
)

const phoneCanSend = computed(() =>
  !sending.value && !uploadingFiles.value && (!!composerText.value.trim() || pendingAttachments.value.length > 0),
)
const showPhoneStop = computed(() => !!activeStream.value && !phoneCanSend.value)

function onPhoneStopClick(event: MouseEvent) {
  if (event.detail >= 2) return
  void stopReply()
}

function onPhoneTimelineScroll() {
  const el = timelineRef.value
  if (!el) return
  phoneAutoScroll.value = el.scrollHeight - el.scrollTop - el.clientHeight < 120
}

function jumpPhoneLatest() {
  phoneAutoScroll.value = true
  scrollToBottom()
}

function parseSkillOffer(raw: string): BotSkillOffer | null {
  if (!raw) return null
  try {
    const parsed = JSON.parse(raw) as Partial<BotSkillOffer>
    if (!parsed || typeof parsed.offerId !== 'string' || !Array.isArray(parsed.skills)) return null
    return {
      offerId: parsed.offerId,
      targetBotId: parsed.targetBotId || '',
      targetBotName: parsed.targetBotName || '',
      skills: parsed.skills,
      skipped: Array.isArray(parsed.skipped) ? parsed.skipped : [],
      installed: Array.isArray(parsed.installed) ? parsed.installed : null,
    }
  } catch {
    return null
  }
}

function openInstalledSkillFiles(botId: string, skillName: string) {
  skillFilesModal.value = {
    title: skillName,
    subtitle: '已安装技能包（只读）',
    loadFiles: () => lanApi.installedSkillFiles(botId, skillName),
    loadFile: path => lanApi.installedSkillFile(botId, skillName, path),
  }
}

function openSkillFromChat(target: string) {
  const trimmed = target.trim()
  const slash = trimmed.indexOf('/')
  const ownerId = slash > 0 ? trimmed.slice(0, slash) : openBotId.value
  const skillName = slash > 0 ? trimmed.slice(slash + 1) : trimmed
  if (ownerId && skillName) {
    openInstalledSkillFiles(ownerId, skillName)
  } else {
    sheetTab.value = 'playbooks'
    sheetOpen.value = true
  }
}

async function openLibraryFileByPath(relativePath: string) {
  const found = (thread.value?.files ?? []).find(f => f.relativePath === relativePath)
  const synthetic: BotFile = found ?? {
    id: relativePath,
    botId: openBotId.value,
    taskId: '',
    relativePath,
    sizeBytes: 0,
    updatedAt: '',
  }
  sheetTab.value = 'files'
  sheetOpen.value = true
  await openLibraryFile(synthetic)
}

// ── Derived Data ────────────────────────────────────────────────
const allBots = computed<BotCard[]>(() => workspace.value?.bots ?? [])
const botMap = computed(() => {
  const map = new Map<string, BotCard>()
  for (const card of allBots.value) map.set(card.bot.id, card)
  return map
})

const currentCard = computed<BotCard | null>(() => {
  if (!openBotId.value) return null
  return thread.value?.card ?? botMap.value.get(openBotId.value) ?? null
})

const visibleEntries = computed<BotEntry[]>(() =>
  (thread.value?.entries ?? []).filter(e => !e.deleted),
)

const activeStream = computed<StreamingReply | null>(() => {
  if (!openBotId.value) return null
  return streamingByBot.value[openBotId.value] ?? thread.value?.streaming ?? null
})

const activeTasks = computed(() =>
  (thread.value?.tasks ?? []).filter(t => t.status === 'RUNNING' || t.status === 'QUEUED'),
)

const currentBotApprovals = computed<PendingBotApproval[]>(() => {
  if (!openBotId.value) return []
  const fromThread = thread.value?.pendingApprovals ?? []
  if (fromThread.length) return fromThread
  return approvals.value.filter(a => a.botId === openBotId.value || a.originBotId === openBotId.value)
})

const latestSuggestions = computed<string[]>(() => {
  if (activeStream.value) return []
  for (let i = visibleEntries.value.length - 1; i >= 0; i--) {
    const entry = visibleEntries.value[i]
    if (entry.kind === 'ASSISTANT' || entry.kind === 'TASK_RESULT') {
      return parseSuggestions(entry.suggestionsJson)
    }
    if (entry.kind === 'USER') return []
  }
  return []
})

const appMap = computed(() => {
  const map = new Map<string, BotMiniApp>()
  for (const app of thread.value?.apps ?? []) map.set(app.id, app)
  return map
})

// ── Auth & Pairing Flow ─────────────────────────────────────────
async function boot() {
  stage.value = 'loading'
  pairError.value = ''
  try {
    const me = await lanApi.me()
    device.value = me.device
    allowRemoteApproval.value = me.allowRemoteApproval
    wasPaired.value = true
    stage.value = 'ready'
    connectionState.value = navigator.onLine ? 'online' : 'offline'
    await refreshAll(true)
    connectSse()
  } catch (err) {
    if (err instanceof LanUnauthorizedError) {
      if (wasPaired.value) {
        enterRemovedState()
      } else {
        await startPairing()
      }
    } else {
      pairError.value = err instanceof Error ? err.message : '无法连接到电脑端，请确认处于同一局域网'
      stage.value = 'pairing'
    }
  }
}

function enterRemovedState() {
  disconnectSse()
  stopPairPolling()
  stage.value = 'removed'
  openAppBundle.value = null
  sheetOpen.value = false
}

async function startPairing() {
  disconnectSse()
  stopPairPolling()
  pairError.value = ''
  stage.value = 'pairing'
  try {
    pairInfo.value = await lanApi.requestPair()
    updatePairCountdown()
    schedulePairPoll()
  } catch (err) {
    pairError.value = err instanceof Error ? err.message : '获取配对码失败'
  }
}

function stopPairPolling() {
  if (pairPollTimer) {
    clearTimeout(pairPollTimer)
    pairPollTimer = null
  }
}

function updatePairCountdown() {
  if (!pairInfo.value) {
    pairCountdownSec.value = 0
    return
  }
  const left = Math.ceil((new Date(pairInfo.value.expiresAt).getTime() - Date.now()) / 1000)
  pairCountdownSec.value = Math.max(0, left)
}

function schedulePairPoll() {
  stopPairPolling()
  pairPollTimer = setTimeout(async () => {
    if (stage.value !== 'pairing' || !pairInfo.value) return
    try {
      const result = await lanApi.pollPair(pairInfo.value.requestId)
      if (result.status === 'PAIRED') {
        pairInfo.value = null
        await boot()
        return
      }
      if (result.status === 'EXPIRED') {
        pairInfo.value = null
        pairCountdownSec.value = 0
        pairError.value = '配对码已过期，请重新获取'
        return
      }
    } catch {
      // Transient LAN drop during pairing poll; keep retrying.
    }
    schedulePairPoll()
  }, 1500)
}

// ── SSE & Refresh ───────────────────────────────────────────────
function handleAuthError(err: unknown): boolean {
  if (err instanceof LanUnauthorizedError) {
    enterRemovedState()
    return true
  }
  return false
}

async function refreshAll(scrollAfter = false) {
  if (stage.value !== 'ready') return
  if (refreshInFlight) {
    refreshPending = true
    return
  }
  refreshInFlight = true
  try {
    const ws = await lanApi.workspace()
    workspace.value = ws
    if (openBotId.value && !ws.bots.some(b => b.bot.id === openBotId.value)) {
      openBotId.value = ''
      saveOpenBotId('')
      thread.value = null
    }
    const tasks: Promise<unknown>[] = []
    if (openBotId.value) {
      const targetId = openBotId.value
      tasks.push(
        lanApi.thread(targetId).then(snap => {
          if (openBotId.value === targetId) {
            const prevLen = thread.value?.entries.length ?? 0
            thread.value = snap
            if (!snap.streaming && streamingByBot.value[targetId]) {
              const copy = { ...streamingByBot.value }
              delete copy[targetId]
              streamingByBot.value = copy
            }
            if (scrollAfter || snap.entries.length > prevLen) {
              void nextTick(() => scrollToBottom())
            }
          }
        }),
      )
    }
    if (allowRemoteApproval.value) {
      tasks.push(
        lanApi.approvals().then(list => {
          approvals.value = list
        }),
      )
    }
    await Promise.all(tasks)
    if (openAppBundle.value) {
      const latestApp = thread.value?.apps.find(a => a.id === openAppBundle.value?.app.id)
      if (latestApp && latestApp.updatedAt !== openAppBundle.value.app.updatedAt) {
        openAppBundle.value = await lanApi.miniApp(latestApp.id)
      }
    }
    connectionState.value = 'online'
  } catch (err) {
    if (!handleAuthError(err)) {
      connectionState.value = navigator.onLine ? 'reconnecting' : 'offline'
    }
  } finally {
    refreshInFlight = false
    if (refreshPending) {
      refreshPending = false
      void refreshAll(false)
    }
  }
}

function disconnectSse() {
  if (reconnectTimer) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  if (eventSource) {
    eventSource.close()
    eventSource = null
  }
}

function connectSse() {
  disconnectSse()
  if (stage.value !== 'ready') return
  const es = new EventSource(lanApi.eventsUrl())
  eventSource = es

  es.onopen = () => {
    reconnectDelayMs = 1000
    connectionState.value = 'online'
  }

  es.addEventListener('ping', () => {
    connectionState.value = 'online'
  })

  es.addEventListener('revoked', () => {
    enterRemovedState()
  })

  es.addEventListener('bot-stream', (ev: MessageEvent) => {
    try {
      const data = JSON.parse(ev.data) as { botId: string; runId: string; status: string; output: string }
      if (!data?.botId) return
      streamingByBot.value = {
        ...streamingByBot.value,
        [data.botId]: { runId: data.runId, status: data.status, output: data.output },
      }
      if (data.botId === openBotId.value) {
        void nextTick(() => scrollToBottomIfNear())
      }
    } catch {
      // Ignore malformed chunk.
    }
  })

  es.addEventListener('bot-event', (ev: MessageEvent) => {
    try {
      const data = JSON.parse(ev.data) as { notices?: IslandNotice[] }
      if (Array.isArray(data.notices)) {
        for (const notice of data.notices) {
          if (notice.kind === 'BOT_REPLIED' && notice.botId && notice.botId !== openBotId.value) {
            showReplyToast(notice)
          }
        }
      }
    } catch {
      // Ignore malformed notice.
    }
    void refreshAll(false)
  })

  es.onerror = () => {
    es.close()
    if (eventSource === es) eventSource = null
    if (stage.value !== 'ready') return
    connectionState.value = navigator.onLine ? 'reconnecting' : 'offline'
    const delay = reconnectDelayMs
    reconnectDelayMs = Math.min(8000, reconnectDelayMs * 2)
    reconnectTimer = setTimeout(async () => {
      try {
        const me = await lanApi.me()
        allowRemoteApproval.value = me.allowRemoteApproval
        await refreshAll(false)
        connectSse()
      } catch (err) {
        if (!handleAuthError(err)) {
          connectSse()
        }
      }
    }, delay)
  }
}

function showReplyToast(notice: IslandNotice) {
  replyToast.value = {
    id: notice.id,
    botId: notice.botId,
    botName: notice.botName || botMap.value.get(notice.botId)?.bot.name || 'Bot',
    text: notice.detail || notice.title || '有新回复',
  }
  if (replyToastTimer) clearTimeout(replyToastTimer)
  replyToastTimer = setTimeout(() => {
    replyToast.value = null
  }, 6000)
}

// ── Navigation & Chat Actions ───────────────────────────────────
async function openBot(botId: string) {
  if (!botId) return
  openBotId.value = botId
  saveOpenBotId(botId)
  sheetOpen.value = false
  previewFile.value = null
  quoteEntry.value = null
  viewingMiniApp.value = null
  replyToast.value = null
  confirmingDeleteSeq.value = null
  try {
    await lanApi.markSeen(botId)
    await refreshAll(true)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '加载对话失败')
  }
}

async function backToList() {
  openBotId.value = ''
  saveOpenBotId('')
  thread.value = null
  sheetOpen.value = false
  viewingMiniApp.value = null
  quoteEntry.value = null
  await refreshAll(false)
}

function scrollToBottom() {
  const el = timelineRef.value
  if (el) el.scrollTop = el.scrollHeight
}

function scrollToBottomIfNear() {
  const el = timelineRef.value
  if (!el) return
  const dist = el.scrollHeight - el.scrollTop - el.clientHeight
  if (dist < 140) el.scrollTop = el.scrollHeight
}

async function onPickFiles(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files ?? [])
  input.value = ''
  if (!files.length) return
  uploadingFiles.value = true
  try {
    for (const file of files) {
      if (pendingAttachments.value.length >= 8) {
        showError('单条消息最多附带 8 个附件')
        break
      }
      const uploaded = await lanApi.uploadAttachment(file)
      pendingAttachments.value = [...pendingAttachments.value, uploaded]
    }
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '附件上传失败')
  } finally {
    uploadingFiles.value = false
  }
}

function removePendingAttachment(id: string) {
  pendingAttachments.value = pendingAttachments.value.filter(a => a.id !== id)
}

async function sendMessage(overrideText?: string, opts?: { fromMiniApp?: boolean; appId?: string }) {
  const botId = openBotId.value
  if (!botId) return
  const text = (overrideText ?? composerText.value).trim()
  const attachmentIds = overrideText === undefined ? pendingAttachments.value.map(a => a.id) : []
  if (!text && !attachmentIds.length) return
  if (sending.value) return
  sending.value = true
  try {
    await lanApi.postMessage(botId, {
      requestId: crypto.randomUUID ? crypto.randomUUID() : `${Date.now()}-${Math.random()}`,
      content: text,
      quoteSeq: overrideText === undefined ? (quoteEntry.value?.seq ?? null) : null,
      attachmentIds: attachmentIds.length ? attachmentIds : undefined,
      viewingMiniAppId: opts?.appId ?? viewingMiniApp.value?.id ?? undefined,
      fromMiniApp: opts?.fromMiniApp,
    })
    if (overrideText === undefined) {
      composerText.value = ''
      quoteEntry.value = null
      pendingAttachments.value = []
    }
    await refreshAll(true)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '发送失败')
  } finally {
    sending.value = false
  }
}

async function stopReply() {
  if (!openBotId.value) return
  try {
    await lanApi.stop(openBotId.value)
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '停止失败')
  }
}

async function copyEntry(entry: BotEntry) {
  try {
    await navigator.clipboard.writeText(entry.content)
    copiedSeq.value = entry.seq
    setTimeout(() => {
      if (copiedSeq.value === entry.seq) copiedSeq.value = null
    }, 1500)
  } catch {
    showError('当前浏览器不允许自动复制')
  }
}

async function deleteEntry(seq: number) {
  if (!openBotId.value) return
  try {
    await lanApi.deleteEntries(openBotId.value, [seq])
    confirmingDeleteSeq.value = null
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '删除失败')
  }
}

// ── Approvals, Tasks, Routines, Files ───────────────────────────
async function handleApproval(commandId: string, approve: boolean) {
  try {
    if (approve) await lanApi.approveCommand(commandId)
    else await lanApi.rejectCommand(commandId)
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '审批操作失败')
  }
}

async function cancelTask(taskId: string) {
  try {
    await lanApi.cancelTask(taskId)
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '停止任务失败')
  }
}

async function toggleRoutine(routineId: string, enabled: boolean) {
  try {
    await lanApi.toggleRoutine(routineId, enabled)
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '切换例行任务失败')
  }
}

async function runRoutine(routineId: string) {
  try {
    await lanApi.runRoutine(routineId)
    await refreshAll(false)
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '触发例行任务失败')
  }
}

function isFileImage(path: string): boolean {
  return /\.(png|jpe?g|gif|webp|bmp)$/i.test(path)
}

async function openLibraryFile(file: BotFile) {
  if (!openBotId.value) return
  const isImage = isFileImage(file.relativePath)
  if (isImage) {
    const rawUrl = lanApi.rawFileUrl(openBotId.value, file.relativePath)
    previewFile.value = { file, isImage: true, rawUrl, loading: false }
    return
  }
  previewFile.value = { file, isImage: false, loading: true }
  try {
    const content = await lanApi.fileContent(openBotId.value, file.relativePath)
    previewFile.value = { file, isImage: false, content, loading: false }
  } catch (err) {
    if (!handleAuthError(err)) {
      previewFile.value = {
        file,
        isImage: false,
        loading: false,
        error: err instanceof Error ? err.message : '读取文件失败',
      }
    }
  }
}

function openPlaybookFromChat(flowId: string) {
  highlightedPlaybookId.value = flowId
  sheetTab.value = 'playbooks'
  sheetOpen.value = true
}

async function openMiniApp(appId: string) {
  try {
    const bundle = await lanApi.miniApp(appId)
    openAppBundle.value = bundle
    viewingMiniApp.value = { id: bundle.app.id, name: bundle.app.name }
    sheetOpen.value = false
  } catch (err) {
    if (!handleAuthError(err)) showError(err instanceof Error ? err.message : '打开小程序失败')
  }
}

function editMiniAppInChat(appId: string, appName: string) {
  viewingMiniApp.value = { id: appId, name: appName }
  composerText.value = `帮我调整一下小程序《${appName}》：`
  openAppBundle.value = null
}

function formatTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function onOnlineChange() {
  if (!navigator.onLine) {
    connectionState.value = 'offline'
  } else if (stage.value === 'ready') {
    connectionState.value = 'reconnecting'
    void refreshAll(false)
    connectSse()
  }
}

watch(openBotId, id => {
  if (!id) return
  void nextTick(() => scrollToBottom())
})

let unsubscribeTheme: (() => void) | undefined

onMounted(() => {
  window.addEventListener('online', onOnlineChange)
  window.addEventListener('offline', onOnlineChange)
  window.addEventListener('keydown', onPhoneKeydown)
  const themeApi = (window as unknown as { harnessTheme?: HarnessThemeApi }).harnessTheme
  unsubscribeTheme = themeApi?.subscribe?.(() => { themePref.value = readThemePref() })
  countdownTimer = setInterval(() => {
    if (stage.value === 'pairing' && pairInfo.value) updatePairCountdown()
  }, 1000)
  tickTimer = setInterval(() => {
    nowMs.value = Date.now()
  }, 1000)
  void boot()
})

onUnmounted(() => {
  disconnectSse()
  stopPairPolling()
  unsubscribeTheme?.()
  if (countdownTimer) clearInterval(countdownTimer)
  if (tickTimer) clearInterval(tickTimer)
  if (errorToastTimer) clearTimeout(errorToastTimer)
  if (replyToastTimer) clearTimeout(replyToastTimer)
  window.removeEventListener('online', onOnlineChange)
  window.removeEventListener('offline', onOnlineChange)
  window.removeEventListener('keydown', onPhoneKeydown)
})
</script>

<template>
  <div class="phone-shell">
    <!-- Connection Status Banner -->
    <div
      v-if="stage === 'ready' && connectionState !== 'online'"
      class="phone-conn-banner"
      :class="{ 'is-offline': connectionState === 'offline' }"
      role="status"
    >
      <span class="phone-conn-dot"></span>
      <span>{{ connectionState === 'offline' ? '网络已断开，等待恢复连接…' : '与电脑端连接波动，正在自动重连…' }}</span>
    </div>

    <!-- Loading / Pairing / Removed Screens -->
    <PhonePairingView
      v-if="stage !== 'ready'"
      :stage="stage"
      :pair-info="pairInfo"
      :pair-countdown-sec="pairCountdownSec"
      :pair-error="pairError"
      @start-pairing="startPairing"
    />

    <!-- Ready: Mobile Bot List -->
    <PhoneBotList
      v-else-if="!openBotId"
      :bots="allBots"
      :sections="workspace?.sections ?? []"
      :bot-map="botMap"
      :device="device"
      :allow-remote-approval="allowRemoteApproval"
      :approvals="approvals"
      :theme-icon-name="themeIconName"
      :theme-title="themeTitle"
      @toggle-theme="toggleTheme"
      @open-bot="openBot"
      @approval="handleApproval"
    />

    <!-- Ready: Mobile Chat View -->
    <template v-else>
      <header class="phone-header">
        <button type="button" class="phone-icon-btn" aria-label="返回列表" @click="backToList">
          <UiIcon name="back" :size="17" />
        </button>
        <div class="phone-header-title">
          <BotLookAvatar
            v-if="currentCard"
            :shape="currentCard.bot.shape"
            :color="currentCard.bot.color"
            :avatar-url="normalizeLanAvatarUrl(currentCard.avatarUrl)"
            :outfit-json="currentCard.bot.outfitJson"
            :size="36"
            :status="currentCard.status"
          />
          <div class="phone-header-copy">
            <strong>{{ currentCard?.bot.name || '加载中…' }}</strong>
            <small>
              <template v-if="activeStream">正在回复…</template>
              <template v-else-if="activeTasks[0]?.statusText">{{ activeTasks[0].statusText }}</template>
              <template v-else-if="currentCard">{{ botStatusLabel(currentCard.status) }} · Lv.{{ currentCard.experience.level }}</template>
            </small>
          </div>
        </div>
        <button type="button" class="phone-icon-btn" aria-label="打开 Bot 面板" @click="sheetOpen = true">
          <UiIcon name="panel" :size="17" />
        </button>
      </header>

      <!-- Cross-Bot Reply Toast -->
      <div v-if="replyToast" class="phone-reply-toast" role="status">
        <BotLookAvatar
          v-if="botMap.get(replyToast.botId)"
          :shape="botMap.get(replyToast.botId)!.bot.shape"
          :color="botMap.get(replyToast.botId)!.bot.color"
          :avatar-url="normalizeLanAvatarUrl(botMap.get(replyToast.botId)!.avatarUrl)"
          :outfit-json="botMap.get(replyToast.botId)!.bot.outfitJson"
          :size="34"
        />
        <div class="phone-reply-toast-body">
          <strong>{{ replyToast.botName }} 回复了</strong>
          <small>{{ replyToast.text }}</small>
        </div>
        <button type="button" class="primary" style="min-height: 30px; padding: 4px 10px; font-size: 12px;" @click="openBot(replyToast.botId)">
          查看
        </button>
        <button type="button" class="icon-button" aria-label="关闭提醒" @click="replyToast = null">
          <UiIcon name="close" :size="13" />
        </button>
      </div>

      <!-- Chat Timeline -->
      <main ref="timelineRef" class="phone-chat-scroll" @scroll="onPhoneTimelineScroll">
        <div v-if="!visibleEntries.length && !activeStream" class="phone-empty-chat">
          <BotLookAvatar
            v-if="currentCard"
            :shape="currentCard.bot.shape"
            :color="currentCard.bot.color"
            :avatar-url="normalizeLanAvatarUrl(currentCard.avatarUrl)"
            :outfit-json="currentCard.bot.outfitJson"
            :size="58"
            :progress="currentCard.experience.progress"
            show-ring
          />
          <strong style="color: var(--text); font-size: 15px;">{{ currentCard?.bot.name }}</strong>
          <span>{{ currentCard?.bot.roleSummary || '在下方发消息开始对话，支持图片与文件附件。' }}</span>
        </div>

        <template v-for="(entry, idx) in visibleEntries" :key="entry.id">
          <div
            v-if="shouldShowTimeDivider(idx > 0 ? visibleEntries[idx - 1].createdAt : null, entry.createdAt)"
            class="phone-time-divider"
          >
            <span>{{ formatTimeDivider(entry.createdAt) }}</span>
          </div>

          <article
            class="phone-msg-row"
            :class="{
              'is-user': entry.kind === 'USER',
              'is-bot': entry.kind === 'ASSISTANT' || entry.kind === 'TASK_RESULT' || entry.kind === 'SKILL_OFFER',
              'is-task-result': entry.kind === 'TASK_RESULT',
              'is-system': entry.kind === 'SYSTEM',
            }"
          >
            <div v-if="entry.quotePreview" class="phone-msg-quote">回复：{{ entry.quotePreview }}</div>

            <div v-if="entry.kind === 'SKILL_OFFER'" class="phone-inline-offer">
              <BotSkillOfferCard
                v-if="parseSkillOffer(entry.attachmentsJson)"
                :offer="parseSkillOffer(entry.attachmentsJson)!"
                :current-bot-id="openBotId"
                read-only
                @answer="() => {}"
                @view-files="() => {}"
              />
              <div v-else class="phone-msg-bubble">{{ entry.content }}</div>
            </div>

            <div v-else class="phone-msg-bubble">
              <template v-if="entry.kind === 'USER' || entry.kind === 'SYSTEM'">
                {{ entry.content }}
              </template>
              <BotMarkdownContent
                v-else
                :content="entry.content"
                :bot-id="openBotId"
                :bots="allBots"
                :playbooks="thread?.playbooks || []"
                :apps="thread?.apps || []"
                :raw-file-url="lanApi.rawFileUrl"
                @open-bot="openBot"
                @open-flow="openPlaybookFromChat"
                @open-skill="openSkillFromChat"
                @open-app="openMiniApp"
                @open-file="openLibraryFileByPath"
                @open-image="(url, name) => { lightboxSrc = url; lightboxAlt = name }"
              />
            </div>

            <!-- Attachments -->
            <div v-if="entry.kind !== 'SKILL_OFFER' && parseAttachments(entry.attachmentsJson).length" class="phone-msg-attachments">
              <template v-for="att in parseAttachments(entry.attachmentsJson)" :key="att.id">
                <img
                  v-if="isImageMediaType(att.mediaType)"
                  :src="lanApi.attachmentUrl(att.id)"
                  :alt="att.name"
                  class="phone-msg-img"
                  @click="lightboxSrc = lanApi.attachmentUrl(att.id); lightboxAlt = att.name"
                />
                <a
                  v-else
                  :href="lanApi.attachmentUrl(att.id)"
                  target="_blank"
                  rel="noopener"
                  class="phone-msg-file-chip"
                >
                  <UiIcon name="file" :size="13" />
                  <span>{{ att.name }}</span>
                </a>
              </template>
            </div>

            <!-- Mini App Cards (capped at 2) -->
            <button
              v-for="appRef in entry.kind === 'SKILL_OFFER' ? [] : extractBotApps(entry.content).slice(0, 2)"
              :key="`app-${appRef.appId}`"
              type="button"
              class="phone-miniapp-card"
              @click="openMiniApp(appRef.appId)"
            >
              <span
                class="phone-miniapp-badge"
                :style="{ background: appMap.get(appRef.appId)?.color || '#2d5d9c' }"
              >
                <UiIcon :name="miniAppIconName(appMap.get(appRef.appId)?.icon)" :size="18" />
              </span>
              <div class="phone-miniapp-meta">
                <strong>{{ appMap.get(appRef.appId)?.name || appRef.name }}</strong>
                <small>
                  v{{ appMap.get(appRef.appId)?.version || 1 }} · {{ appMap.get(appRef.appId)?.description || '点击打开交互式小程序' }}
                </small>
              </div>
              <UiIcon name="chevron" :size="16" style="color: var(--faint)" />
            </button>

            <!-- Meta & Actions -->
            <div v-if="entry.kind !== 'SYSTEM' && entry.kind !== 'SKILL_OFFER'" class="phone-msg-meta">
              <span>{{ formatTime(entry.createdAt) }}</span>
              <span v-if="entry.modelLabel">{{ entry.modelLabel }}</span>
              <button type="button" @click="quoteEntry = entry">引用</button>
              <button type="button" @click="copyEntry(entry)">{{ copiedSeq === entry.seq ? '已复制' : '复制' }}</button>
              <template v-if="confirmingDeleteSeq === entry.seq">
                <button type="button" class="is-danger" @click="deleteEntry(entry.seq)">确认删</button>
                <button type="button" @click="confirmingDeleteSeq = null">取消</button>
              </template>
              <button v-else type="button" @click="confirmingDeleteSeq = entry.seq">删除</button>
            </div>
          </article>
        </template>

        <!-- Real-time SSE Streaming Bubble -->
        <article v-if="activeStream" class="phone-msg-row is-bot">
          <div class="phone-msg-bubble">
            <BotMarkdownContent
              v-if="activeStream.output"
              :content="activeStream.output"
              :bot-id="openBotId"
              :bots="allBots"
              :playbooks="thread?.playbooks || []"
              :apps="thread?.apps || []"
              :raw-file-url="lanApi.rawFileUrl"
              @open-bot="openBot"
              @open-flow="openPlaybookFromChat"
              @open-skill="openSkillFromChat"
              @open-app="openMiniApp"
              @open-file="openLibraryFileByPath"
              @open-image="(url, name) => { lightboxSrc = url; lightboxAlt = name }"
            />
            <span v-else class="bot-typing-dots" aria-label="正在回复">
              <span></span><span></span><span></span>
            </span>
            <span v-if="activeStream.output" class="bot-stream-cursor"></span>
          </div>
          <div class="phone-msg-meta">
            <span>实时生成中…</span>
          </div>
        </article>

        <!-- Active Background Tasks Inline -->
        <div v-for="task in activeTasks" :key="task.id" class="phone-task-inline">
          <span class="activity-dot"></span>
          <div class="phone-task-inline-body">
            <strong>{{ task.title }}</strong>
            <small>
              {{ task.statusText || (task.status === 'QUEUED' ? '排队等待执行…' : '后台处理中…') }}
              · {{ formatElapsed(task.createdAt, nowMs) }}
            </small>
          </div>
          <button type="button" style="min-height: 30px; padding: 3px 10px; font-size: 12px;" @click="cancelTask(task.id)">
            停止
          </button>
        </div>

        <!-- Inline Pending Approvals for This Bot -->
        <section v-if="currentBotApprovals.length" class="phone-approvals-box">
          <div class="phone-approvals-head">
            <UiIcon name="shield" :size="15" />
            <span>后台任务请求执行命令（{{ currentBotApprovals.length }}）</span>
          </div>
          <div v-for="item in currentBotApprovals" :key="item.commandId" class="phone-approval-item">
            <strong style="font-size: 13px;">{{ item.taskTitle || '命令审批' }}</strong>
            <pre class="phone-approval-cmd">{{ item.commandText }}</pre>
            <small v-if="item.purpose" style="color: var(--muted)">{{ item.purpose }}</small>
            <div v-if="allowRemoteApproval" class="phone-approval-actions">
              <button type="button" class="primary" @click="handleApproval(item.commandId, true)">批准</button>
              <button type="button" @click="handleApproval(item.commandId, false)">拒绝</button>
            </div>
            <small v-else style="color: var(--warning)">电脑端未开启远程审批，请在电脑端确认此命令。</small>
          </div>
        </section>

        <!-- Suggestions -->
        <div v-if="latestSuggestions.length" class="phone-suggestions">
          <button
            v-for="(sug, idx) in latestSuggestions"
            :key="idx"
            type="button"
            @click="sendMessage(sug)"
          >
            {{ sug }}
          </button>
        </div>
      </main>

      <!-- Mobile Composer -->
      <footer class="phone-composer-wrap">
        <Transition name="ui-pill">
          <button
            v-if="!phoneAutoScroll && visibleEntries.length"
            type="button"
            class="phone-scroll-latest"
            @click="jumpPhoneLatest"
          >
            回到最新 ↓
          </button>
        </Transition>

        <div v-if="viewingMiniApp" class="phone-composer-strip">
          <span class="phone-strip-label"><UiIcon name="cube" :size="13" /> 正在查看《{{ viewingMiniApp.name }}》</span>
          <button type="button" aria-label="清除上下文" @click="viewingMiniApp = null">
            <UiIcon name="close" :size="14" />
          </button>
        </div>

        <div v-if="quoteEntry" class="phone-composer-strip">
          <span>引用：{{ quoteEntry.content.slice(0, 60) }}</span>
          <button type="button" aria-label="取消引用" @click="quoteEntry = null">
            <UiIcon name="close" :size="14" />
          </button>
        </div>

        <div v-if="pendingAttachments.length" class="phone-pending-files">
          <span v-for="att in pendingAttachments" :key="att.id" class="phone-pending-file">
            <UiIcon :name="isImageMediaType(att.mediaType) ? 'image' : 'file'" :size="13" />
            <span>{{ att.name }}</span>
            <button type="button" aria-label="移除附件" @click="removePendingAttachment(att.id)">
              <UiIcon name="close" :size="12" />
            </button>
          </span>
        </div>

        <form class="phone-composer-row" @submit.prevent="sendMessage()">
          <input
            ref="fileInputRef"
            type="file"
            multiple
            accept="image/*,.txt,.md,.json,.csv,.js,.ts,.py,.java,.html,.css,.xml,.yaml,.yml,.log"
            class="sr-only"
            @change="onPickFiles"
          />
          <button
            type="button"
            class="phone-icon-btn"
            :disabled="uploadingFiles"
            aria-label="添加图片或文件"
            @click="fileInputRef?.click()"
          >
            <span v-if="uploadingFiles" class="loading-indicator"></span>
            <UiIcon v-else name="paperclip" :size="17" />
          </button>
          <textarea
            ref="composerInputRef"
            v-model="composerText"
            rows="1"
            :placeholder="activeStream ? '输入内容可排队发送，留空可点停止…' : `给 ${currentCard?.bot.name || 'Bot'} 发消息…`"
            @input="resizeComposer"
          ></textarea>
          <button
            v-if="showPhoneStop"
            type="button"
            class="phone-send-btn primary danger"
            aria-label="停止回复"
            @click="onPhoneStopClick"
          >
            <UiIcon name="stop" :size="15" />
          </button>
          <button
            v-else
            type="submit"
            class="phone-send-btn primary"
            :disabled="!phoneCanSend"
            :aria-label="activeStream ? '排队发送' : '发送消息'"
          >
            <UiIcon name="arrow" :size="17" />
          </button>
        </form>
      </footer>
    </template>

    <!-- Bot Detail Bottom Sheet -->
    <Transition name="phone-sheet">
      <PhoneDetailSheet
        v-if="sheetOpen && thread"
        :thread="thread"
        :tab="sheetTab"
        :preview-file="previewFile"
        :highlighted-playbook-id="highlightedPlaybookId"
        @close="sheetOpen = false"
        @update:tab="sheetTab = $event"
        @clear-preview="previewFile = null"
        @run-routine="runRoutine"
        @toggle-routine="toggleRoutine"
        @cancel-task="cancelTask"
        @open-mini-app="openMiniApp"
        @open-library-file="openLibraryFile"
        @open-skill-files="openInstalledSkillFiles"
        @open-lightbox="(src, alt) => { lightboxSrc = src; lightboxAlt = alt }"
      />
    </Transition>

    <BotSkillFilesModal
      v-if="skillFilesModal"
      :title="skillFilesModal.title"
      :subtitle="skillFilesModal.subtitle"
      :load-files="skillFilesModal.loadFiles"
      :load-file="skillFilesModal.loadFile"
      @close="skillFilesModal = null"
    />

    <!-- Full-Screen Mobile Mini App Viewer -->
    <Transition name="ui-fade">
      <PhoneMiniAppModal
        v-if="openAppBundle"
        :bundle="openAppBundle"
        @close="openAppBundle = null"
        @edit-in-chat="editMiniAppInChat"
        @send-from-app="(prompt, appId) => sendMessage(prompt, { fromMiniApp: true, appId })"
        @bundle-updated="openAppBundle = $event"
        @refresh="refreshAll(false)"
        @unauthorized="enterRemovedState"
      />
    </Transition>

    <!-- Image Lightbox -->
    <Transition name="ui-fade">
      <div v-if="lightboxSrc" class="phone-lightbox" @click.self="lightboxSrc = ''">
        <button type="button" class="phone-lightbox-close" aria-label="关闭预览" @click="lightboxSrc = ''">
          <UiIcon name="close" :size="20" />
        </button>
        <img :src="lightboxSrc" :alt="lightboxAlt" />
      </div>
    </Transition>

    <!-- Error Toast -->
    <Transition name="ui-pill">
      <div v-if="errorToast" class="phone-error-toast" role="alert">{{ errorToast }}</div>
    </Transition>
  </div>
</template>
