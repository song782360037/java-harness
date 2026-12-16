<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import type { ApprovalMode, ModelProfile, Workspace } from '../api'
import HtmlPreviewFrame from '../HtmlPreviewFrame.vue'
import { downloadHtmlFile, isHtmlFilePath } from '../htmlPreview'
import MarkdownContent from '../MarkdownContent.vue'
import RunTimeline from '../RunTimeline.vue'
import UiIcon from '../UiIcon.vue'
import BotAvatarPicker from './BotAvatarPicker.vue'
import BotChatPane from './BotChatPane.vue'
import BotDetailPanel from './BotDetailPanel.vue'
import BotOnboardingModal from './BotOnboardingModal.vue'
import BotShareCard from './BotShareCard.vue'
import BotSidebar from './BotSidebar.vue'
import BotSkillFilesModal from './BotSkillFilesModal.vue'
import MiniAppDock from './MiniAppDock.vue'
import MiniAppWindow from './MiniAppWindow.vue'
import {
  botApi,
  botTaskStatusLabel,
  formatBytes,
  type BotCard,
  type BotDraft,
  type BotEntry,
  type BotExternalAgent,
  type BotFileContent,
  type BotLayoutItem,
  type BotMiniAppBundle,
  type BotRoleTemplate,
  type BotRoutineDraft,
  type BotSection,
  type BotShape,
  type BotSkillFileContent,
  type BotSkillFileView,
  type BotSkillSummary,
  type BotTaskDetail,
  type BotThreadSnapshot,
  type BotWorkspaceSnapshot,
  type IslandNotice,
} from './api'

const props = defineProps<{
  workspaces: Workspace[]
  profiles: ModelProfile[]
  sidebarCollapsed: boolean
}>()

const emit = defineEmits<{
  expandSidebar: []
  openSession: [sessionId: string]
  openDevices: []
  openModels: []
}>()

const workspace = ref<BotWorkspaceSnapshot | null>(null)
const selectedBotId = ref('')
const thread = ref<BotThreadSnapshot | null>(null)
const detailDrawerQuery = typeof window !== 'undefined' ? window.matchMedia('(max-width: 1159px)') : null
const compactRosterQuery = typeof window !== 'undefined' ? window.matchMedia('(max-width: 899px)') : null
const detailDrawerMode = ref(true)
const compactRosterMode = ref(compactRosterQuery ? compactRosterQuery.matches : false)
const detailOpen = ref(false)
const rosterDrawerOpen = ref(false)
const showGuideModal = ref(false)
const onboardingBusy = ref(false)
const sending = ref(false)
const error = ref('')
const hasConfiguredModel = computed(() => props.profiles.some(p => !!p.model?.configured))
const mainBotName = computed(() => workspace.value?.bots.find(b => b.bot.main)?.bot.name || '小满')

function syncLayoutQueries() {
  if (detailDrawerQuery) {
    // 极简双栏布局：右侧详情统一作为浮层玻璃抽屉按需滑出，保持主对话舞台清爽留白
    detailDrawerMode.value = true
  }
  if (compactRosterQuery) {
    const compact = compactRosterQuery.matches
    if (!compact) rosterDrawerOpen.value = false
    compactRosterMode.value = compact
  }
}
const activeNotice = ref<IslandNotice | null>(null)
const noticeQueue = ref<IslandNotice[]>([])
const islandHovered = ref(false)
const recentNotices = ref<IslandNotice[]>([])
let noticeTimer: number | undefined
let taskPollTimer: number | undefined
let eventSource: EventSource | null = null
let reconnectTimer: number | undefined
let refreshing = false
let refreshPending = false
const detailPanelRef = ref<InstanceType<typeof BotDetailPanel>>()
const chatPaneRef = ref<InstanceType<typeof BotChatPane>>()
const draftBotIds = ref<string[]>([])
const backJumpStack = ref<{ botId: string; botName: string; scrollTop: number }[]>([])
const currentBackJump = computed(() => backJumpStack.value.at(-1) || null)

const SIDEBAR_W_KEY = 'harness.bots.sidebarWidth'
const DETAIL_W_KEY = 'harness.bots.detailWidth'
const DOCK_APP_W_KEY = 'harness.bots.dockAppWidth'
function loadStoredWidth(key: string, fallback: number, min: number, max: number): number {
  if (typeof window === 'undefined') return fallback
  const n = Number(window.localStorage.getItem(key))
  return Number.isFinite(n) && n >= min && n <= max ? n : fallback
}
const sidebarWidth = ref(loadStoredWidth(SIDEBAR_W_KEY, 244, 210, 340))
const detailWidth = ref(loadStoredWidth(DETAIL_W_KEY, 348, 300, 440))
const dockAppWidth = ref(loadStoredWidth(DOCK_APP_W_KEY, 440, 340, 680))
const resizingPane = ref<'sidebar' | 'detail' | 'dockApp' | null>(null)
let resizeStart = { x: 0, width: 0 }

function startPaneResize(which: 'sidebar' | 'detail' | 'dockApp', event: PointerEvent) {
  event.preventDefault()
  resizingPane.value = which
  const curWidth = which === 'sidebar' ? sidebarWidth.value : which === 'dockApp' ? dockAppWidth.value : detailWidth.value
  resizeStart = { x: event.clientX, width: curWidth }
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
}

function onPaneResizeMove(event: PointerEvent) {
  if (!resizingPane.value) return
  const dx = event.clientX - resizeStart.x
  if (resizingPane.value === 'sidebar') {
    sidebarWidth.value = Math.max(210, Math.min(360, resizeStart.width + dx))
  } else if (resizingPane.value === 'dockApp') {
    dockAppWidth.value = Math.max(340, Math.min(680, resizeStart.width - dx))
  } else {
    detailWidth.value = Math.max(280, Math.min(460, resizeStart.width - dx))
  }
}

function endPaneResize(event: PointerEvent) {
  if (!resizingPane.value) return
  try {
    window.localStorage.setItem(SIDEBAR_W_KEY, String(sidebarWidth.value))
    window.localStorage.setItem(DETAIL_W_KEY, String(detailWidth.value))
    window.localStorage.setItem(DOCK_APP_W_KEY, String(dockAppWidth.value))
  } catch { /* ignore */ }
  resizingPane.value = null
  try { (event.currentTarget as HTMLElement).releasePointerCapture(event.pointerId) } catch { /* ignore */ }
}

const showCreateDialog = ref(false)
const recruitDialog = ref<HTMLDialogElement>()
// 原生模态框隔离工作台，关闭后恢复招新入口的焦点。
watch(showCreateDialog, open => {
  if (open) recruitDialog.value?.showModal()
  else recruitDialog.value?.close()
}, { flush: 'post' })
const createForm = reactive({
  name: '',
  roleSummary: '',
  systemPrompt: '',
  shape: 'cube' as BotShape,
  color: '#2d5d9c',
  workspaceId: '',
  approvalMode: 'SMART' as ApprovalMode,
})

const showManualTaskDialog = ref(false)
const taskForm = reactive({ title: '', instruction: '', playbookId: '' })

const inspectingTask = ref<BotTaskDetail | null>(null)
const inspectingRun = computed(() => {
  const detail = inspectingTask.value
  if (!detail) return null
  const runs = detail.sessionSnapshot?.runs || []
  if (!runs.length) return null
  return runs.find(r => r.id === detail.task.runId) || runs[runs.length - 1]
})
const inspectingRevision = computed(() => {
  const detail = inspectingTask.value
  if (!detail) return ''
  const run = inspectingRun.value
  return `${detail.task.updatedAt}:${detail.sessionSnapshot?.lastSeq ?? 0}:${run?.status ?? ''}:${run?.output.length ?? 0}`
})
const inspectingTaskApprovals = computed(() => {
  const taskId = inspectingTask.value?.task.id
  if (!taskId) return []
  return (workspace.value?.pendingApprovals || []).filter(a => a.taskId === taskId)
})
const skills = ref<BotSkillSummary[]>([])
const externalAgents = ref<BotExternalAgent[]>([])
const previewingFile = ref<(BotFileContent & { botId: string; isImage: boolean; isMarkdown: boolean; isHtml: boolean; rawMode: boolean; reloadKey: number }) | null>(null)
const fileCopyFlash = ref(false)
const sharingEntries = ref<BotEntry[] | null>(null)
const answeringOfferId = ref('')
const skillFilesModal = ref<{
  title: string
  subtitle: string
  loadFiles: () => Promise<BotSkillFileView[]>
  loadFile: (path: string) => Promise<BotSkillFileContent>
} | null>(null)

interface MountedMiniApp {
  bundle: BotMiniAppBundle
  minimized: boolean
  closed: boolean
  hot: boolean
  docked: boolean
  initialOffset: { x: number; y: number }
  zIndex: number
  suspendTimer?: number
}
const openMiniApps = ref<MountedMiniApp[]>([])
let nextMiniAppZ = 60
function allocateMiniAppZ(): number {
  if (nextMiniAppZ >= 140) {
    const sorted = [...openMiniApps.value].sort((a, b) => a.zIndex - b.zIndex)
    let z = 60
    for (const item of sorted) item.zIndex = ++z
    nextMiniAppZ = z
  }
  return ++nextMiniAppZ
}
function onResizerKeydown(pane: 'sidebar' | 'detail' | 'dockApp', event: KeyboardEvent) {
  if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return
  event.preventDefault()
  const step = event.shiftKey ? 32 : 12
  const delta = event.key === 'ArrowRight' ? step : -step
  if (pane === 'sidebar') sidebarWidth.value = Math.max(200, Math.min(360, sidebarWidth.value + delta))
  else if (pane === 'detail') detailWidth.value = Math.max(280, Math.min(480, detailWidth.value - delta))
  else dockAppWidth.value = Math.max(360, Math.min(720, dockAppWidth.value - delta))
}
function onBotsEscape(event: KeyboardEvent) {
  if (event.key !== 'Escape' || event.isComposing || event.defaultPrevented) return
  if (skillFilesModal.value) { event.preventDefault(); skillFilesModal.value = null; return }
  if (sharingEntries.value) { event.preventDefault(); sharingEntries.value = null; return }
  if (previewingFile.value) { event.preventDefault(); previewingFile.value = null; return }
  if (inspectingTask.value) { event.preventDefault(); inspectingTask.value = null; return }
  if (showManualTaskDialog.value) { event.preventDefault(); showManualTaskDialog.value = false; return }
  if (showCreateDialog.value) { event.preventDefault(); showCreateDialog.value = false; return }
  if (showGuideModal.value) { event.preventDefault(); showGuideModal.value = false; return }
  if (detailDrawerMode.value && detailOpen.value) { event.preventDefault(); detailOpen.value = false; return }
  if (compactRosterMode.value && rosterDrawerOpen.value) { event.preventDefault(); rosterDrawerOpen.value = false }
}
const dockedApps = computed(() =>
  openMiniApps.value.filter(item => item.minimized && !item.closed).map(item => ({ app: item.bundle.app, hot: item.hot })),
)
const canDockMiniApp = computed(() => !compactRosterMode.value)
const dockedSideApp = computed(() =>
  canDockMiniApp.value
    ? (openMiniApps.value.find(item => item.docked && !item.minimized && !item.closed) || null)
    : null,
)
const floatingMiniApps = computed(() =>
  openMiniApps.value.filter(item => !dockedSideApp.value || item.bundle.app.id !== dockedSideApp.value.bundle.app.id),
)
const viewingApp = computed(() => {
  const visible = openMiniApps.value.filter(item => !item.minimized && !item.closed)
  if (!visible.length) return null
  visible.sort((a, b) => b.zIndex - a.zIndex)
  return visible[0].bundle.app
})

const showOnboarding = computed(() => !!workspace.value && (!workspace.value.meta.onboarded || showGuideModal.value))

async function loadWorkspace(preferBotId?: string) {
  try {
    const snap = await botApi.workspace()
    workspace.value = snap
    recentNotices.value = snap.notices
    if (snap.bots.length) {
      const target = preferBotId
        || (snap.bots.some(b => b.bot.id === selectedBotId.value) ? selectedBotId.value : snap.bots[0].bot.id)
      selectedBotId.value = target
      await loadThread(target)
    }
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '加载 Bot 工作台失败'
  }
}

// 切换期间卸下旧成员的操作区，忽略迟到的会话响应。
async function loadThread(botId: string) {
  if (!botId) return
  if (thread.value?.card.bot.id !== botId) thread.value = null
  error.value = ''
  try {
    const next = await botApi.thread(botId)
    if (selectedBotId.value === botId) thread.value = next
  } catch (cause) {
    if (selectedBotId.value !== botId) return
    error.value = cause instanceof Error ? cause.message : '加载 Bot 对话失败'
  }
}

async function selectBot(botId: string, clearBackStack = true) {
  if (clearBackStack && botId !== selectedBotId.value) {
    backJumpStack.value = []
  }
  selectedBotId.value = botId
  if (compactRosterMode.value) rosterDrawerOpen.value = false
  await loadThread(botId)
  if (thread.value?.card.bot.id !== botId) return
  try {
    await botApi.markSeen(botId)
  } catch { /* ignore */ }
}

async function jumpToMention(targetBotId: string, scrollTop: number) {
  const current = thread.value?.card.bot
  if (current && current.id !== targetBotId) {
    backJumpStack.value = [...backJumpStack.value, { botId: current.id, botName: current.name, scrollTop }]
  }
  await selectBot(targetBotId, false)
}

async function jumpBack() {
  const top = backJumpStack.value.at(-1)
  if (!top) return
  backJumpStack.value = backJumpStack.value.slice(0, -1)
  await selectBot(top.botId, false)
  chatPaneRef.value?.setScrollTop(top.scrollTop)
}

function noticePriority(kind: string): number {
  if (kind === 'LEVEL_UP') return 3
  if (kind === 'TASK_FAILED') return 2
  return 1
}

function noticeDurationMs(kind: string): number {
  if (kind === 'LEVEL_UP') return 6500
  if (kind === 'TASK_FAILED') return 5500
  return 4500
}

function scheduleNoticeDismiss(duration?: number) {
  clearTimeout(noticeTimer)
  const current = activeNotice.value
  if (!current || islandHovered.value) return
  const delay = duration ?? noticeDurationMs(current.kind)
  noticeTimer = window.setTimeout(() => {
    if (activeNotice.value?.id === current.id) dismissIslandNotice()
  }, delay)
}

function setIslandHovered(hovered: boolean) {
  islandHovered.value = hovered
  if (hovered) {
    clearTimeout(noticeTimer)
  } else if (activeNotice.value) {
    scheduleNoticeDismiss(2200)
  }
}

function dismissIslandNotice() {
  clearTimeout(noticeTimer)
  if (noticeQueue.value.length) {
    const sorted = [...noticeQueue.value].sort((a, b) => noticePriority(b.kind) - noticePriority(a.kind) || a.id - b.id)
    const [next, ...rest] = sorted
    noticeQueue.value = rest
    activeNotice.value = next
    scheduleNoticeDismiss()
  } else {
    activeNotice.value = null
  }
}

function enqueueNotices(incoming: IslandNotice[]) {
  if (!incoming.length) return
  const seen = new Set<number>([
    ...(activeNotice.value ? [activeNotice.value.id] : []),
    ...noticeQueue.value.map(n => n.id),
  ])
  for (const item of incoming) {
    if (seen.has(item.id)) continue
    seen.add(item.id)
    if (!activeNotice.value) {
      activeNotice.value = item
      scheduleNoticeDismiss()
    } else if (noticePriority(item.kind) > noticePriority(activeNotice.value.kind)) {
      noticeQueue.value = [activeNotice.value, ...noticeQueue.value].slice(0, 8)
      activeNotice.value = item
      scheduleNoticeDismiss()
    } else {
      noticeQueue.value = [...noticeQueue.value, item].slice(-8)
    }
  }
}

function connectEvents() {
  eventSource?.close()
  clearTimeout(reconnectTimer)
  const source = new EventSource('/api/bots/events')
  eventSource = source
  source.addEventListener('bot-stream', event => {
    try {
      const payload = JSON.parse((event as MessageEvent).data) as {
        botId: string
        runId: string
        status: string
        output: string
      }
      if (thread.value && payload.botId === selectedBotId.value) {
        thread.value = {
          ...thread.value,
          streaming: { runId: payload.runId, status: payload.status, output: payload.output },
        }
      }
    } catch { /* ignore */ }
  })
  source.addEventListener('bot-event', event => {
    try {
      const payload = JSON.parse((event as MessageEvent).data) as { version: string; notices?: IslandNotice[] }
      if (payload.notices?.length) {
        recentNotices.value = [...recentNotices.value, ...payload.notices].slice(-30)
        enqueueNotices(payload.notices)
      }
      void refreshLive()
    } catch { /* ignore */ }
  })
  source.onerror = () => {
    source.close()
    reconnectTimer = window.setTimeout(connectEvents, 2000)
  }
}

async function refreshLive() {
  if (refreshing) {
    refreshPending = true
    return
  }
  refreshing = true
  try {
    const snap = await botApi.workspace()
    workspace.value = snap
    if (selectedBotId.value) {
      const botId = selectedBotId.value
      const next = await botApi.thread(botId)
      if (selectedBotId.value === botId) thread.value = next
    }
    if (inspectingTask.value) {
      try {
        inspectingTask.value = await botApi.taskDetail(inspectingTask.value.task.id)
      } catch { /* ignore */ }
    }
    // Live-push updated data to any hot-mounted Mini Apps (open or within 5-min dock window)
    for (const mounted of openMiniApps.value) {
      if (!mounted.hot) continue
      const matching = thread.value?.apps.find(a => a.id === mounted.bundle.app.id)
      if (matching && matching.updatedAt !== mounted.bundle.app.updatedAt) {
        try {
          mounted.bundle = await botApi.miniApp(matching.id)
        } catch { /* ignore */ }
      }
    }
  } catch { /* retry on next event */ }
  finally {
    refreshing = false
    if (refreshPending) {
      refreshPending = false
      void refreshLive()
    }
  }
}

async function sendMessage(payload: {
  content: string
  quoteSeq: number | null
  attachmentIds?: string[]
  viewingMiniAppId?: string
}) {
  if (!selectedBotId.value || selectedBotId.value !== thread.value?.card.bot.id) return
  sending.value = true
  error.value = ''
  try {
    await botApi.postMessage(selectedBotId.value, {
      requestId: crypto.randomUUID(),
      content: payload.content,
      quoteSeq: payload.quoteSeq,
      attachmentIds: payload.attachmentIds?.length ? payload.attachmentIds : undefined,
      viewingMiniAppId: payload.viewingMiniAppId || undefined,
    })
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '发送消息失败'
  } finally {
    sending.value = false
  }
}

async function approveCommand(commandId: string) {
  error.value = ''
  try {
    await botApi.approveCommand(commandId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '批准命令失败'
  }
}

async function rejectCommand(commandId: string) {
  error.value = ''
  try {
    await botApi.rejectCommand(commandId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '拒绝命令失败'
  }
}

async function addFact(botId: string, scope: 'USER' | 'BOT', content: string) {
  error.value = ''
  try {
    await botApi.addFact(botId, { scope, content })
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '新增记忆失败'
  }
}

async function deleteFact(factId: string) {
  error.value = ''
  try {
    await botApi.deleteFact(factId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '删除记忆失败'
  }
}

function openPlaybookInPanel(playbookId: string) {
  detailOpen.value = true
  window.setTimeout(() => detailPanelRef.value?.focusPlaybook(playbookId), 0)
}

function openSkillInPanel(target: string) {
  detailOpen.value = true
  const trimmed = target.trim()
  const slash = trimmed.indexOf('/')
  const ownerId = slash > 0 ? trimmed.slice(0, slash) : selectedBotId.value
  const skillName = slash > 0 ? trimmed.slice(slash + 1) : trimmed
  window.setTimeout(() => detailPanelRef.value?.focusSkill(ownerId, skillName), 0)
}

async function markAllSeen() {
  error.value = ''
  try {
    await botApi.markAllSeen()
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '全部标为已读失败'
  }
}

async function answerChatSkillOffer(offerId: string, names: string[]) {
  if (!selectedBotId.value) return
  answeringOfferId.value = offerId
  error.value = ''
  try {
    await botApi.answerSkillOffer(selectedBotId.value, offerId, names)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '处理技能安装确认失败'
  } finally {
    if (answeringOfferId.value === offerId) answeringOfferId.value = ''
  }
}

async function removeBotSkills(callerBotId: string, names: string[], targetBotId: string) {
  error.value = ''
  try {
    await botApi.removeBotSkills(callerBotId, names, targetBotId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '卸载技能失败'
  }
}

function openOfferSkillFiles(offerId: string, skillName: string) {
  skillFilesModal.value = {
    title: skillName,
    subtitle: '待安装技能包 · 只读预览',
    loadFiles: () => botApi.offerSkillFiles(offerId, skillName),
    loadFile: path => botApi.offerSkillFile(offerId, skillName, path),
  }
}

function openInstalledSkillFiles(botId: string, skillName: string) {
  skillFilesModal.value = {
    title: skillName,
    subtitle: '已安装技能包文件',
    loadFiles: () => botApi.installedSkillFiles(botId, skillName),
    loadFile: path => botApi.installedSkillFile(botId, skillName, path),
  }
}

async function stopChat() {
  if (!selectedBotId.value) return
  await botApi.stop(selectedBotId.value)
  await refreshLive()
}

async function deleteEntries(seqs: number[]) {
  if (!selectedBotId.value) return
  await botApi.deleteEntries(selectedBotId.value, seqs)
  await refreshLive()
}

async function submitCreateBot() {
  if (!createForm.name.trim()) return
  error.value = ''
  try {
    const created = await botApi.createBot({
      name: createForm.name.trim(),
      roleSummary: createForm.roleSummary.trim(),
      systemPrompt: createForm.systemPrompt.trim(),
      shape: createForm.shape,
      color: createForm.color,
      workspaceId: createForm.workspaceId,
      approvalMode: createForm.approvalMode,
    })
    showCreateDialog.value = false
    createForm.name = ''
    createForm.roleSummary = ''
    createForm.systemPrompt = ''
    await loadWorkspace(created.bot.id)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '创建 Bot 失败'
  }
}

async function updateBot(botId: string, draft: BotDraft) {
  error.value = ''
  try {
    await botApi.updateBot(botId, draft)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '更新 Bot 失败'
  }
}

async function archiveBot(botId: string) {
  error.value = ''
  try {
    await botApi.archiveBot(botId)
    await loadWorkspace()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '归档 Bot 失败'
  }
}

async function createSection(name: string) {
  await botApi.createSection(name)
  await refreshLive()
}

async function toggleSection(sec: BotSection) {
  await botApi.updateSection(sec.id, { collapsed: !sec.collapsed })
  await refreshLive()
}

async function deleteSection(sectionId: string) {
  await botApi.deleteSection(sectionId)
  await refreshLive()
}

async function togglePin(card: BotCard) {
  await botApi.updateBot(card.bot.id, { pinned: !card.bot.pinned, revision: card.bot.revision })
  await refreshLive()
}

async function renameBot(botId: string, name: string) {
  const card = workspace.value?.bots.find(b => b.bot.id === botId)
  if (!card) return
  await updateBot(botId, { name, revision: card.bot.revision })
}

async function markBotUnread(botId: string) {
  error.value = ''
  try {
    await botApi.markUnread(botId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '标记未读失败'
  }
}

async function markBotSeen(botId: string) {
  try {
    await botApi.markSeen(botId)
    await refreshLive()
  } catch { /* ignore */ }
}

async function moveBotToSection(botId: string, sectionId: string) {
  const card = workspace.value?.bots.find(b => b.bot.id === botId)
  if (!card) return
  await updateBot(botId, { sectionId, pinned: false, revision: card.bot.revision })
}

async function createSectionAndMove(botId: string, sectionName: string) {
  error.value = ''
  try {
    const sec = await botApi.createSection(sectionName)
    await moveBotToSection(botId, sec.id)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '新建分组失败'
  }
}

async function toggleHide(card: BotCard) {
  await updateBot(card.bot.id, { hidden: !card.bot.hidden, revision: card.bot.revision })
}

async function uploadBotAvatar(botId: string, blob: Blob, filename: string) {
  error.value = ''
  try {
    await botApi.uploadAvatar(botId, blob, filename)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '上传头像失败'
  }
}

async function deleteBotAvatar(botId: string) {
  error.value = ''
  try {
    await botApi.deleteAvatar(botId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '移除头像失败'
  }
}

async function reorder(items: BotLayoutItem[]) {
  await botApi.updateLayout(items)
  await refreshLive()
}

async function submitManualTask() {
  if (!selectedBotId.value || !taskForm.title.trim() || !taskForm.instruction.trim()) return
  error.value = ''
  try {
    await botApi.startTask(selectedBotId.value, {
      title: taskForm.title.trim(),
      instruction: taskForm.instruction.trim(),
      playbookId: taskForm.playbookId || undefined,
    })
    showManualTaskDialog.value = false
    taskForm.title = ''
    taskForm.instruction = ''
    taskForm.playbookId = ''
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '启动后台任务失败'
  }
}

async function inspectTask(taskId: string) {
  try {
    inspectingTask.value = await botApi.taskDetail(taskId)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '加载任务详情失败'
  }
}

async function cancelTask(taskId: string) {
  await botApi.cancelTask(taskId)
  if (inspectingTask.value?.task.id === taskId) {
    inspectingTask.value = await botApi.taskDetail(taskId)
  }
  await refreshLive()
}

async function savePlaybook(botId: string, draft: { id?: string; name: string; whenToUse: string; steps: string; notes: string }) {
  await botApi.savePlaybook(botId, draft)
  await refreshLive()
}

async function deletePlaybook(playbookId: string) {
  await botApi.deletePlaybook(playbookId)
  await refreshLive()
}

async function importSkill(botId: string, skillId: string) {
  error.value = ''
  try {
    await botApi.importSkill(botId, skillId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '导入技能失败'
  }
}

async function saveRoutine(botId: string, draft: BotRoutineDraft) {
  error.value = ''
  try {
    await botApi.saveRoutine(botId, draft)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存例行任务失败'
  }
}

async function toggleRoutine(routineId: string, enabled: boolean) {
  error.value = ''
  try {
    await botApi.toggleRoutine(routineId, enabled)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '切换例行任务状态失败'
  }
}

async function runRoutine(routineId: string) {
  error.value = ''
  try {
    await botApi.runRoutine(routineId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '立即运行例行任务失败'
  }
}

async function deleteRoutine(routineId: string) {
  error.value = ''
  try {
    await botApi.deleteRoutine(routineId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '删除例行任务失败'
  }
}

async function previewFile(botId: string, relativePath: string) {
  error.value = ''
  const isImage = /\.(png|jpe?g|webp|gif)$/i.test(relativePath)
  const isMarkdown = /\.(md|markdown)$/i.test(relativePath)
  const isHtml = isHtmlFilePath(relativePath)
  if (isImage) {
    previewingFile.value = {
      botId,
      relativePath,
      sizeBytes: 0,
      content: '',
      truncated: false,
      isImage: true,
      isMarkdown: false,
      isHtml: false,
      rawMode: false,
      reloadKey: 0,
    }
    return
  }
  try {
    const content = await botApi.fileContent(botId, relativePath)
    previewingFile.value = { ...content, botId, isImage: false, isMarkdown, isHtml, rawMode: !(isMarkdown || isHtml), reloadKey: 0 }
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '读取资料库文件失败'
  }
}

async function copyPreviewFile() {
  if (!previewingFile.value?.content) return
  try {
    await navigator.clipboard.writeText(previewingFile.value.content)
    fileCopyFlash.value = true
    window.setTimeout(() => { fileCopyFlash.value = false }, 1500)
  } catch { /* ignore */ }
}

function openMiniAppWithOffset() {
  const visibleFloating = openMiniApps.value.filter(i => !i.minimized && !i.closed && !i.docked).length
  const step = visibleFloating % 5
  return { x: -step * 28, y: step * 24 }
}

async function openMiniApp(appId: string) {
  error.value = ''
  const existing = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (existing) {
    clearTimeout(existing.suspendTimer)
    existing.minimized = false
    existing.closed = false
    existing.zIndex = allocateMiniAppZ()
    if (!existing.hot) {
      try { existing.bundle = await botApi.miniApp(appId) } catch { /* ignore */ }
      existing.hot = true
    }
    return
  }
  try {
    const bundle = await botApi.miniApp(appId)
    openMiniApps.value = [
      ...openMiniApps.value,
      {
        bundle,
        minimized: false,
        closed: false,
        hot: true,
        docked: false,
        initialOffset: openMiniAppWithOffset(),
        zIndex: allocateMiniAppZ(),
      },
    ]
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '打开小程序失败'
  }
}

function toggleMiniAppDock(appId: string) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (!target) return
  if (target.docked) {
    target.docked = false
    target.zIndex = allocateMiniAppZ()
    return
  }
  for (const item of openMiniApps.value) {
    if (item.bundle.app.id !== appId) item.docked = false
  }
  target.docked = true
  target.minimized = false
  target.closed = false
  target.zIndex = allocateMiniAppZ()
}

function toggleDetailPanel() {
  if (dockedSideApp.value) {
    dockedSideApp.value.docked = false
    detailOpen.value = true
    return
  }
  detailOpen.value = !detailOpen.value
}

function focusMiniApp(appId: string) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (target) target.zIndex = allocateMiniAppZ()
}

function minimizeMiniApp(appId: string) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (!target) return
  target.minimized = true
  clearTimeout(target.suspendTimer)
  // 5 分钟内热保活并持续接收新数据，之后挂起释放 iframe 内存
  target.suspendTimer = window.setTimeout(() => {
    target.hot = false
  }, 5 * 60_000)
}

function closeMiniApp(appId: string, immediate = false) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (!target) return
  clearTimeout(target.suspendTimer)
  if (immediate) {
    openMiniApps.value = openMiniApps.value.filter(item => item.bundle.app.id !== appId)
    return
  }
  // 关闭后保留 30 分钟热恢复缓存（不在 Dock 显示，重新打开秒恢复状态），超时自动销毁
  target.closed = true
  target.minimized = true
  target.suspendTimer = window.setTimeout(() => {
    openMiniApps.value = openMiniApps.value.filter(item => item.bundle.app.id !== appId)
  }, 30 * 60_000)
}

async function refreshMiniAppBundle(appId: string) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (target) {
    try { target.bundle = await botApi.miniApp(appId) } catch { /* ignore */ }
  }
  await refreshLive()
}

function editMiniAppInChat(appId: string) {
  const target = openMiniApps.value.find(item => item.bundle.app.id === appId)
  if (target && target.bundle.app.botId !== selectedBotId.value) {
    void selectBot(target.bundle.app.botId)
  }
  chatPaneRef.value?.focusComposer()
}

async function deleteMiniApp(appId: string) {
  error.value = ''
  try {
    closeMiniApp(appId, true)
    await botApi.deleteMiniApp(appId)
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '删除小程序失败'
  }
}

async function sendFromMiniApp(botId: string, text: string, appId?: string) {
  try {
    await botApi.postMessage(botId, {
      requestId: crypto.randomUUID(),
      content: text,
      viewingMiniAppId: appId || undefined,
      fromMiniApp: true,
    })
    await refreshLive()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '小程序发送消息失败'
  }
}

async function loadMetaLists() {
  try { skills.value = await botApi.skills() } catch { /* ignore */ }
  try { externalAgents.value = await botApi.externalAgents() } catch { /* ignore */ }
}

async function completeOnboarding(payload: { mainBotName: string; userDisplayName: string; templateKeys: string[]; skip: boolean }) {
  error.value = ''
  onboardingBusy.value = true
  try {
    const snap = await botApi.onboard({
      mainBotName: payload.skip ? '' : payload.mainBotName,
      userDisplayName: payload.skip ? '' : payload.userDisplayName,
      templateKeys: payload.skip ? [] : payload.templateKeys,
    })
    workspace.value = snap
    showGuideModal.value = false
    if (snap.bots.length) await selectBot(snap.bots[0].bot.id)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '初始化团队失败'
  } finally {
    onboardingBusy.value = false
  }
}

async function recruitTemplates(picked: BotRoleTemplate[]) {
  if (!picked.length) {
    showGuideModal.value = false
    return
  }
  error.value = ''
  onboardingBusy.value = true
  try {
    let lastId = selectedBotId.value
    for (const tpl of picked) {
      const created = await botApi.createBot({
        name: tpl.name,
        roleSummary: tpl.roleSummary,
        systemPrompt: tpl.systemPrompt,
        shape: tpl.shape,
        color: tpl.color,
        approvalMode: 'SMART',
      })
      lastId = created.bot.id
    }
    showGuideModal.value = false
    await loadWorkspace(lastId)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '批量招募角色失败'
  } finally {
    onboardingBusy.value = false
  }
}

async function openTask(botId: string) {
  if (!workspace.value) await loadWorkspace(botId)
  else await selectBot(botId)
}

defineExpose({ openTask })

watch(() => props.workspaces, () => { /* reactive prop */ })

watch(
  () => inspectingTask.value ? `${inspectingTask.value.task.id}:${inspectingTask.value.task.status}` : '',
  val => {
    clearInterval(taskPollTimer)
    taskPollTimer = undefined
    if (!val) return
    const status = inspectingTask.value?.task.status
    if (status === 'RUNNING' || status === 'QUEUED') {
      taskPollTimer = window.setInterval(async () => {
        const id = inspectingTask.value?.task.id
        if (!id) return
        try {
          inspectingTask.value = await botApi.taskDetail(id)
        } catch { /* ignore */ }
      }, 2500)
    }
  },
)

onMounted(() => {
  void loadWorkspace()
  void loadMetaLists()
  connectEvents()
  window.addEventListener('keydown', onBotsEscape)
  detailDrawerQuery?.addEventListener('change', syncLayoutQueries)
  compactRosterQuery?.addEventListener('change', syncLayoutQueries)
})

onUnmounted(() => {
  window.removeEventListener('keydown', onBotsEscape)
  eventSource?.close()
  clearTimeout(reconnectTimer)
  clearTimeout(noticeTimer)
  clearInterval(taskPollTimer)
  detailDrawerQuery?.removeEventListener('change', syncLayoutQueries)
  compactRosterQuery?.removeEventListener('change', syncLayoutQueries)
  for (const item of openMiniApps.value) clearTimeout(item.suspendTimer)
})
</script>

<template>
  <section class="bots-page" aria-label="Bot 工作台">
    <div v-if="error" class="bots-error-bar" role="alert">
      <span>{{ error }}</span>
      <button type="button" @click="error = ''">关闭</button>
    </div>

    <div class="bots-columns" :class="{ 'is-detail-drawer': detailDrawerMode, 'is-roster-drawer': compactRosterMode }">
      <div
        v-if="compactRosterMode && rosterDrawerOpen"
        class="bot-drawer-scrim"
        @click="rosterDrawerOpen = false"
      ></div>
      <BotSidebar
        v-show="!compactRosterMode || rosterDrawerOpen"
        :class="{ 'is-drawer-open': compactRosterMode && rosterDrawerOpen }"
        :bots="workspace?.bots || []"
        :sections="workspace?.sections || []"
        :selected-bot-id="selectedBotId"
        :outer-sidebar-collapsed="sidebarCollapsed"
        :width="compactRosterMode ? undefined : sidebarWidth"
        :draft-bot-ids="draftBotIds"
        @select="selectBot"
        @create-bot="error = ''; showCreateDialog = true"
        @create-section="createSection"
        @toggle-section="toggleSection"
        @delete-section="deleteSection"
        @toggle-pin="togglePin"
        @reorder="reorder"
        @rename-bot="renameBot"
        @mark-unread="markBotUnread"
        @mark-seen="markBotSeen"
        @mark-all-seen="markAllSeen"
        @move-bot-to-section="moveBotToSection"
        @create-section-and-move="createSectionAndMove"
        @toggle-hide="toggleHide"
        @archive-bot="archiveBot"
        @expand-outer-sidebar="emit('expandSidebar')"
        @open-devices="emit('openDevices')"
        @open-guide="showGuideModal = true"
      />
      <div
        v-if="!compactRosterMode"
        class="bot-col-resizer"
        :class="{ 'is-active': resizingPane === 'sidebar' }"
        role="separator"
        tabindex="0"
        aria-orientation="vertical"
        aria-label="调整左侧 Bot 列表宽度"
        title="拖动或按方向键调整左侧栏宽度"
        @pointerdown="startPaneResize('sidebar', $event)"
        @pointermove="onPaneResizeMove"
        @pointerup="endPaneResize"
        @pointercancel="endPaneResize"
        @keydown="onResizerKeydown('sidebar', $event)"
      ></div>

      <BotChatPane
        ref="chatPaneRef"
        :thread="thread"
        :all-bots="workspace?.bots || []"
        :island-notice="activeNotice"
        :recent-notices="recentNotices"
        :sending="sending"
        :detail-open="detailOpen && !dockedSideApp"
        :detail-drawer-mode="detailDrawerMode"
        :compact-layout="compactRosterMode"
        :has-configured-model="hasConfiguredModel"
        :viewing-app="viewingApp"
        :load-error="error"
        @retry-load="error = ''; loadWorkspace()"
        :back-jump="currentBackJump"
        :answering-offer-id="answeringOfferId"
        @send="sendMessage"
        @stop="stopChat"
        @delete-entries="deleteEntries"
        @select-bot="selectBot"
        @jump-to-mention="jumpToMention"
        @jump-back="jumpBack"
        @dismiss-notice="dismissIslandNotice"
        @island-hover-change="setIslandHovered"
        @open-task="inspectTask"
        @cancel-task="cancelTask"
        @toggle-detail="toggleDetailPanel"
        @toggle-roster="rosterDrawerOpen = !rosterDrawerOpen"
        @open-manual-task="showManualTaskDialog = true"
        @open-models="emit('openModels')"
        @share-entries="sharingEntries = $event"
        @open-app="openMiniApp"
        @close-viewing-app="viewingApp && closeMiniApp(viewingApp.id)"
        @open-playbook="openPlaybookInPanel"
        @open-skill="openSkillInPanel"
        @open-file="previewFile"
        @answer-skill-offer="answerChatSkillOffer"
        @view-offer-skill-files="openOfferSkillFiles"
        @approve-command="approveCommand"
        @reject-command="rejectCommand"
        @open-session="emit('openSession', $event)"
        @draft-bots-change="draftBotIds = $event"
      />

      <Transition name="ui-fade">
        <div
          v-if="detailOpen && thread && !dockedSideApp"
          class="bot-drawer-scrim"
          @click="detailOpen = false"
        ></div>
      </Transition>
      <div
        v-if="dockedSideApp"
        class="bot-col-resizer"
        :class="{ 'is-active': resizingPane === 'dockApp' }"
        role="separator"
        tabindex="0"
        aria-orientation="vertical"
        aria-label="调整右侧小程序分屏宽度"
        title="拖动或按方向键调整小程序分屏宽度"
        @pointerdown="startPaneResize('dockApp', $event)"
        @pointermove="onPaneResizeMove"
        @pointerup="endPaneResize"
        @pointercancel="endPaneResize"
        @keydown="onResizerKeydown('dockApp', $event)"
      ></div>
      <MiniAppWindow
        v-if="dockedSideApp"
        :key="`dock-${dockedSideApp.bundle.app.id}`"
        :bundle="dockedSideApp.bundle"
        :minimized="false"
        :docked="true"
        :can-dock="canDockMiniApp"
        :dock-width="dockAppWidth"
        :is-editing="(workspace?.bots.find(b => b.bot.id === dockedSideApp!.bundle.app.botId)?.activeTaskCount ?? 0) > 0"
        :bot-name="workspace?.bots.find(b => b.bot.id === dockedSideApp!.bundle.app.botId)?.bot.name"
        @toggle-dock="toggleMiniAppDock(dockedSideApp.bundle.app.id)"
        @minimize="minimizeMiniApp(dockedSideApp.bundle.app.id)"
        @close="closeMiniApp(dockedSideApp.bundle.app.id)"
        @send-message="sendFromMiniApp"
        @edit-in-chat="editMiniAppInChat"
        @data-updated="refreshLive()"
        @version-restored="refreshMiniAppBundle"
        @delete-app="deleteMiniApp"
      />
      <Transition name="bot-drawer">
        <BotDetailPanel
          v-if="detailOpen && thread && !dockedSideApp"
          ref="detailPanelRef"
          class="is-drawer"
          :drawer-mode="true"
          :thread="thread"
          :all-bots="workspace?.bots || []"
          :workspaces="workspaces"
          :profiles="profiles"
          :skills="skills"
          :external-agents="externalAgents"
          @close="detailOpen = false"
          @update-bot="updateBot"
          @upload-avatar="uploadBotAvatar"
          @delete-avatar="deleteBotAvatar"
          @archive-bot="archiveBot"
          @open-task="inspectTask"
          @cancel-task="cancelTask"
          @save-playbook="savePlaybook"
          @delete-playbook="deletePlaybook"
          @import-skill="importSkill"
          @skills-changed="refreshLive()"
          @view-offer-skill-files="openOfferSkillFiles"
          @view-installed-skill-files="openInstalledSkillFiles"
          @remove-bot-skills="removeBotSkills"
          @save-routine="saveRoutine"
          @toggle-routine="toggleRoutine"
          @run-routine="runRoutine"
          @delete-routine="deleteRoutine"
          @preview-file="previewFile"
          @open-app="openMiniApp"
          @delete-app="deleteMiniApp"
          @add-fact="addFact"
          @delete-fact="deleteFact"
          @approve-command="approveCommand"
          @reject-command="rejectCommand"
          @open-session="emit('openSession', $event)"
        />
      </Transition>
    </div>

    <BotOnboardingModal
      v-if="showOnboarding && workspace"
      :templates="workspace.templates"
      :existing-bots="workspace.bots"
      :initial-main-bot-name="mainBotName"
      :initial-user-name="workspace.meta.userDisplayName"
      :has-configured-model="hasConfiguredModel"
      :revisiting="workspace.meta.onboarded"
      :busy="onboardingBusy"
      @complete="completeOnboarding"
      @recruit-templates="recruitTemplates"
      @close="showGuideModal = false"
      @open-models="showGuideModal = false; emit('openModels')"
    />

    <dialog ref="recruitDialog" class="bot-recruit" aria-label="招募新 Bot" @cancel.prevent="showCreateDialog = false" @click.self="showCreateDialog = false">
        <form v-if="showCreateDialog" class="bot-modal is-scrollable" @submit.prevent="submitCreateBot">
          <header class="bot-modal-head">
            <h3>招募新 Bot</h3>
            <button type="button" class="icon-button" aria-label="关闭弹窗" @click="showCreateDialog = false"><UiIcon name="close" :size="16" /></button>
          </header>
          <div class="bot-modal-body">
            <p v-if="error" class="dialog-error" role="alert">{{ error }}</p>
            <label>名称（不可含空格或 @）<input v-model="createForm.name" autofocus required maxlength="30" placeholder="例如：周报助手" /></label>
            <label>岗位职责<input v-model="createForm.roleSummary" maxlength="200" placeholder="例如，整理每周进展和待办事项" /></label>
            <label>角色指令<textarea v-model="createForm.systemPrompt" rows="3" placeholder="工作风格、输出偏好与注意事项…"></textarea></label>
            <div class="bot-picker-group">
              <span>形象与主题色</span>
              <BotAvatarPicker v-model:shape="createForm.shape" v-model:color="createForm.color" />
            </div>
            <label>项目工作区（可选）
              <select v-model="createForm.workspaceId">
                <option value="">仅使用 Bot 资料库</option>
                <option v-for="ws in workspaces" :key="ws.id" :value="ws.id">{{ ws.name }}</option>
              </select>
            </label>
          </div>
          <footer class="bot-modal-foot bot-form-actions">
            <button type="button" @click="showCreateDialog = false">取消</button>
            <button type="submit" class="is-primary">立即入职</button>
          </footer>
        </form>
    </dialog>

    <Transition name="ui-modal">
      <div v-if="showManualTaskDialog && thread" class="bot-modal-scrim" @click.self="showManualTaskDialog = false">
        <form class="bot-modal" @submit.prevent="submitManualTask">
          <header>
            <h3>派发后台任务给 {{ thread.card.bot.name }}</h3>
            <button type="button" class="icon-button" @click="showManualTaskDialog = false"><UiIcon name="close" :size="16" /></button>
          </header>
          <label>任务标题<input v-model="taskForm.title" required maxlength="100" placeholder="例如：整理最近 10 条 Git 提交" /></label>
          <label>详细指令<textarea v-model="taskForm.instruction" rows="4" required placeholder="写清目标、范围与预期输出…"></textarea></label>
          <label v-if="thread.playbooks.length">按做法执行（可选）
            <select v-model="taskForm.playbookId">
              <option value="">不指定做法</option>
              <option v-for="pb in thread.playbooks" :key="pb.id" :value="pb.id">{{ pb.name }}</option>
            </select>
          </label>
          <div class="bot-form-actions">
            <button type="button" @click="showManualTaskDialog = false">取消</button>
            <button type="submit" class="is-primary">启动后台任务</button>
          </div>
        </form>
      </div>
    </Transition>

    <Transition name="ui-modal">
      <div v-if="inspectingTask" class="bot-modal-scrim" @click.self="inspectingTask = null">
      <div class="bot-modal is-wide is-scrollable bot-task-modal">
        <header class="bot-modal-head">
          <div class="bot-task-modal-title">
            <h3>{{ inspectingTask.task.title }}</h3>
            <div class="bot-task-detail-meta">
              <span class="bot-task-pill" :class="`st-${inspectingTask.task.status.toLowerCase()}`">{{ botTaskStatusLabel(inspectingTask.task.status) }}</span>
              <span v-if="inspectingTask.task.modelLabel" class="bot-model-pill">{{ inspectingTask.task.modelLabel }}</span>
              <span v-if="inspectingTask.task.statusText && (inspectingTask.task.status === 'RUNNING' || inspectingTask.task.status === 'QUEUED')" class="bot-task-stage">
                {{ inspectingTask.task.statusText }}
              </span>
            </div>
          </div>
          <div class="bot-task-modal-head-actions">
            <button
              v-if="inspectingTask.task.status === 'RUNNING' || inspectingTask.task.status === 'QUEUED'"
              type="button"
              class="bot-ghost-btn is-danger"
              @click="cancelTask(inspectingTask.task.id)"
            >
              停止任务
            </button>
            <button type="button" class="bot-ghost-btn" @click="emit('openSession', inspectingTask.task.sessionId); inspectingTask = null">
              打开底层会话
            </button>
            <button type="button" class="icon-button" aria-label="关闭弹窗" @click="inspectingTask = null">
              <UiIcon name="close" :size="16" />
            </button>
          </div>
        </header>

        <div class="bot-modal-body bot-task-modal-body">
          <div v-if="inspectingTaskApprovals.length" class="bot-inline-approvals" role="region" aria-label="待审批的后台命令">
            <div v-for="item in inspectingTaskApprovals" :key="item.commandId" class="bot-approval-card">
              <div class="bot-approval-head">
                <span class="bot-approval-badge">
                  <UiIcon name="shield" :size="13" />
                  {{ item.status === 'REVIEWING' ? '智能审批中' : '等待命令审批' }}
                </span>
                <strong>{{ item.taskTitle }}</strong>
              </div>
              <code class="bot-approval-cmd">{{ item.commandText }}</code>
              <p v-if="item.purpose" class="bot-approval-purpose">{{ item.purpose }}</p>
              <div class="bot-approval-actions">
                <button type="button" class="bot-primary-btn" @click="approveCommand(item.commandId)">批准执行</button>
                <button type="button" class="bot-ghost-btn is-danger" @click="rejectCommand(item.commandId)">拒绝</button>
              </div>
            </div>
          </div>

          <details class="bot-task-instruction-box" :open="!inspectingTask.task.summary">
            <summary class="bot-panel-label">执行指令</summary>
            <pre class="bot-task-pre">{{ inspectingTask.task.instruction }}</pre>
          </details>

          <div v-if="inspectingRun" class="bot-task-timeline-wrap">
            <div class="bot-panel-label">执行过程与工具调用</div>
            <RunTimeline
              :run="inspectingRun"
              :revision="inspectingRevision"
              :subagents="inspectingTask.sessionSnapshot.subagents"
            />
          </div>

          <div v-if="inspectingTask.task.summary" class="bot-task-summary-wrap">
            <div class="bot-panel-label">最终结论</div>
            <div class="bot-file-md-preview bot-task-summary-md">
              <MarkdownContent :content="inspectingTask.task.summary" />
            </div>
          </div>

          <div v-if="inspectingTask.task.errorDetail" class="bot-task-err-box">
            <strong>失败原因</strong>
            <p>{{ inspectingTask.task.errorDetail }}</p>
          </div>
        </div>
      </div>
    </div>
    </Transition>

    <Transition name="ui-modal">
      <div v-if="previewingFile" class="bot-modal-scrim" @click.self="previewingFile = null">
      <div class="bot-modal is-wide" :class="{ 'is-html-modal': previewingFile.isHtml && !previewingFile.rawMode }">
        <header>
          <h3>资料库文件：{{ previewingFile.relativePath }}</h3>
          <button type="button" class="icon-button" @click="previewingFile = null"><UiIcon name="close" :size="16" /></button>
        </header>
        <div class="bot-task-detail-meta">
          <span v-if="previewingFile.sizeBytes">大小：{{ formatBytes(previewingFile.sizeBytes) }}</span>
          <span v-if="previewingFile.truncated" class="bot-fallback-pill">文件较大，仅展示前 512 KB</span>
          <button
            v-if="previewingFile.isMarkdown || previewingFile.isHtml"
            type="button"
            class="bot-ghost-btn"
            @click="previewingFile.rawMode = !previewingFile.rawMode"
          >
            {{ previewingFile.rawMode ? (previewingFile.isHtml ? '页面预览' : '渲染视图') : (previewingFile.isHtml ? '查看源码' : '查看原文') }}
          </button>
          <button
            v-if="previewingFile.isHtml && !previewingFile.rawMode"
            type="button"
            class="bot-ghost-btn"
            @click="previewingFile.reloadKey += 1"
          >
            重载
          </button>
          <button
            v-if="previewingFile.isHtml && previewingFile.content"
            type="button"
            class="bot-ghost-btn"
            @click="downloadHtmlFile(previewingFile.relativePath.split('/').pop() || 'page.html', previewingFile.content)"
          >
            下载 HTML
          </button>
          <button
            v-if="!previewingFile.isImage && previewingFile.content"
            type="button"
            class="bot-ghost-btn"
            @click="copyPreviewFile"
          >
            {{ fileCopyFlash ? '已复制' : '复制全文' }}
          </button>
        </div>
        <div v-if="previewingFile.isImage" class="bot-file-image-preview">
          <img :src="botApi.rawFileUrl(previewingFile.botId, previewingFile.relativePath)" :alt="previewingFile.relativePath" />
        </div>
        <div v-else-if="previewingFile.isHtml && !previewingFile.rawMode" class="bot-file-html-preview">
          <HtmlPreviewFrame
            :html="previewingFile.content"
            :title="previewingFile.relativePath"
            :reload-key="previewingFile.reloadKey"
          />
        </div>
        <div v-else-if="previewingFile.isMarkdown && !previewingFile.rawMode" class="bot-file-md-preview">
          <MarkdownContent :content="previewingFile.content" />
        </div>
        <pre v-else class="bot-task-pre is-tall">{{ previewingFile.content }}</pre>
      </div>
    </div>
    </Transition>

    <BotShareCard
      v-if="sharingEntries && thread"
      :card="thread.card"
      :entries="sharingEntries"
      @close="sharingEntries = null"
    />

    <BotSkillFilesModal
      v-if="skillFilesModal"
      :title="skillFilesModal.title"
      :subtitle="skillFilesModal.subtitle"
      :load-files="skillFilesModal.loadFiles"
      :load-file="skillFilesModal.loadFile"
      @close="skillFilesModal = null"
    />

    <template v-for="item in floatingMiniApps" :key="item.bundle.app.id">
      <MiniAppWindow
        v-if="item.hot || !item.minimized"
        :bundle="item.bundle"
        :minimized="item.minimized || item.closed"
        :docked="false"
        :can-dock="canDockMiniApp"
        :initial-offset="item.initialOffset"
        :z-index="item.zIndex"
        :is-editing="(workspace?.bots.find(b => b.bot.id === item.bundle.app.botId)?.activeTaskCount ?? 0) > 0"
        :bot-name="workspace?.bots.find(b => b.bot.id === item.bundle.app.botId)?.bot.name"
        @focus="focusMiniApp(item.bundle.app.id)"
        @toggle-dock="toggleMiniAppDock(item.bundle.app.id)"
        @minimize="minimizeMiniApp(item.bundle.app.id)"
        @close="closeMiniApp(item.bundle.app.id)"
        @send-message="sendFromMiniApp"
        @edit-in-chat="editMiniAppInChat"
        @data-updated="refreshLive()"
        @version-restored="refreshMiniAppBundle"
        @delete-app="deleteMiniApp"
      />
    </template>

    <MiniAppDock
      :apps="dockedApps"
      @restore="openMiniApp"
      @close="closeMiniApp($event, true)"
    />
  </section>
</template>
