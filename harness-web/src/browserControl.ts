import { computed, shallowRef } from 'vue'

export type BrowserControlState = 'IDLE' | 'AI_DRIVING' | 'WAITING_USER' | 'USER_TOOK_OVER' | string
export type BrowserApprovalTrigger = 'SENSITIVE_DOMAIN' | 'FILE_UPLOAD' | 'PAGE_EVAL' | string
export type BrowserApprovalScope = 'ONCE' | 'SESSION_DOMAIN'
export type BrowserApprovalStatus =
  | 'PENDING'
  | 'APPROVED'
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'REJECTED'
  | 'CANCELLED'
  | 'INTERRUPTED'
  | string

export interface BrowserControlSettings {
  revision: number
  enabled: boolean
  requireApprovalForSensitiveDomains: boolean
  requireApprovalForUpload: boolean
  requireApprovalForEval: boolean
  maxImageEdge: number
  keepRecentScreenshots: number
  sensitiveDomains: string[]
}

export interface BrowserControlHealth {
  available: boolean
  mode: string
  message: string
}

export interface BrowserActiveControl {
  active: boolean
  runId: string
  sessionId: string
  tabId: string
  url: string
  action: string
  state: BrowserControlState
  startedAt: string | null
}

export interface BrowserControlStatus {
  settings: BrowserControlSettings
  health: BrowserControlHealth
  activeControl: BrowserActiveControl
}

export interface BrowserApproval {
  id: string
  runId: string
  callId: string
  toolName: string
  targetUrl: string
  targetDomain: string
  triggerKind: BrowserApprovalTrigger
  actionSummary: string
  status: BrowserApprovalStatus
  grantScope: BrowserApprovalScope | '' | null
  detail: string
  decidedBy: string | null
  createdAt: string
  updatedAt: string
}

export interface EmbeddedBrowserTab {
  id: string
  title: string
  url: string
  loading: boolean
  canGoBack: boolean
  canGoForward: boolean
  favicon: string
  openedBy: 'user' | 'ai'
  sessionId: string
  controlState: BrowserControlState
  activeRunId: string
  activeAction: string
  handoffId: string
  handoffReason: string
}

export interface EmbeddedBrowserState {
  available: boolean
  panelOpen: boolean
  occluded: boolean
  dragging: boolean
  activeTabId: string
  tabs: EmbeddedBrowserTab[]
  activeControl: {
    active: boolean
    tabId: string
    state: BrowserControlState
    runId: string
    sessionId: string
    action: string
    handoffId: string
    handoffReason: string
    url: string
    title: string
  }
}

export interface ElectronBrowserBridge {
  getState(): Promise<EmbeddedBrowserState>
  setPanelOpen(open: boolean): Promise<EmbeddedBrowserState>
  setBounds(bounds: { x: number; y: number; width: number; height: number }): Promise<{ ok: boolean }>
  setOccluded(occluded: boolean): Promise<{ ok: boolean }>
  setDragging(dragging: boolean): Promise<{ ok: boolean; preview?: string }>
  openTab(opts?: { url?: string }): Promise<EmbeddedBrowserTab>
  focusTab(tabId: string): Promise<EmbeddedBrowserTab>
  closeTab(tabId: string): Promise<{ closed: string; activeTabId: string }>
  navigate(payload: { tabId?: string; url: string }): Promise<EmbeddedBrowserTab>
  goBack(tabId?: string): Promise<{ ok: boolean }>
  goForward(tabId?: string): Promise<{ ok: boolean }>
  reload(tabId?: string): Promise<{ ok: boolean }>
  openDevTools(tabId?: string): Promise<{ ok: boolean }>
  openExternal(tabId?: string): Promise<{ ok: boolean }>
  takeOver(tabId?: string): Promise<{ ok: boolean }>
  resolveHandoff(payload: { handoffId?: string; resumed: boolean; note?: string }): Promise<{ ok: boolean }>
  clearData(): Promise<{ ok: boolean }>
  onState?(listener: (state: EmbeddedBrowserState) => void): () => void
}

export const DEFAULT_SENSITIVE_DOMAINS = [
  'alipay.com',
  'pay.weixin.qq.com',
  'paypal.com',
  'stripe.com',
  'icbc.com.cn',
  'cmbchina.com',
  'ccb.com',
  'abchina.com',
  'boc.cn',
  'chase.com',
  'bankofamerica.com',
  '1password.com',
  'bitwarden.com',
] as const

export class BrowserControlApiError extends Error {
  readonly status: number

  constructor(message: string, status: number) {
    super(message)
    this.name = 'BrowserControlApiError'
    this.status = status
  }

  get isConflict(): boolean {
    return this.status === 409
  }
}

export function browserBridge(): ElectronBrowserBridge | null {
  if (typeof window === 'undefined') return null
  const desktop = (window as unknown as { harnessDesktop?: { browser?: ElectronBrowserBridge } }).harnessDesktop
  return desktop?.browser ?? null
}

const EMPTY_EMBEDDED_STATE: EmbeddedBrowserState = {
  available: false,
  panelOpen: false,
  occluded: false,
  dragging: false,
  activeTabId: '',
  tabs: [],
  activeControl: {
    active: false,
    tabId: '',
    state: 'IDLE',
    runId: '',
    sessionId: '',
    action: '',
    handoffId: '',
    handoffReason: '',
    url: '',
    title: '',
  },
}

export const embeddedBrowserState = shallowRef<EmbeddedBrowserState>(EMPTY_EMBEDDED_STATE)
export const browserControlStatus = shallowRef<BrowserControlStatus | null>(null)
export const activeEmbeddedBrowser = computed(() => embeddedBrowserState.value.activeControl)

/** 根据工作台覆盖页面与原生模态框状态判断是否需要临时隐藏 Electron 原生 WebContentsView。 */
export function computeBrowserOccluded(flags: {
  panelOpen: boolean
  showSettings: boolean
  showAutomations: boolean
  showMemories: boolean
  showFlows: boolean
  showBots: boolean
  showCommandPalette: boolean
  hasRewindDialog: boolean
  browsingWorkspace: boolean
  splashActive: boolean
  hasOpenModalDialog: boolean
  mobileSidebarOpen: boolean
}): boolean {
  if (!flags.panelOpen) return true
  return Boolean(
    flags.showSettings
      || flags.showAutomations
      || flags.showMemories
      || flags.showFlows
      || flags.showBots
      || flags.showCommandPalette
      || flags.hasRewindDialog
      || flags.browsingWorkspace
      || flags.splashActive
      || flags.hasOpenModalDialog
      || flags.mobileSidebarOpen,
  )
}

export interface ParsedToolImageRef {
  kind: 'desktop' | 'browser'
  imageId: string
}

const COMBINED_IMAGE_MARKER = /\[(desktop|browser)_image:([A-Za-z0-9._-]+)\]/g

/** 同时提取桌面截图（desktop_image）与内置浏览器截图（browser_image）标记。 */
export function parseAllToolImageMarkers(output: string | null | undefined): {
  images: ParsedToolImageRef[]
  cleanedText: string
} {
  if (!output) return { images: [], cleanedText: '' }
  const images: ParsedToolImageRef[] = []
  const seen = new Set<string>()
  const cleaned = output
    .replace(COMBINED_IMAGE_MARKER, (_full, kind: 'desktop' | 'browser', id: string) => {
      const key = `${kind}:${id}`
      if (!seen.has(key)) {
        seen.add(key)
        images.push({ kind, imageId: id })
      }
      return ''
    })
    .replace(/\n{3,}/g, '\n\n')
    .trim()
  return { images, cleanedText: cleaned }
}

export function browserToolImageUrl(runId: string, imageId: string): string {
  return `/api/runs/${encodeURIComponent(runId)}/browser-images/${encodeURIComponent(imageId)}`
}

export function browserTriggerLabel(trigger: BrowserApprovalTrigger): string {
  switch (trigger) {
    case 'SENSITIVE_DOMAIN': return '敏感域名访问'
    case 'FILE_UPLOAD': return '本地文件上传'
    case 'PAGE_EVAL': return '页面脚本执行'
    default: return '浏览器敏感操作'
  }
}

export function browserToolDisplayName(toolName: string): string {
  switch (toolName) {
    case 'browser_tabs': return '标签页管理'
    case 'browser_navigate': return '打开网页'
    case 'browser_snapshot': return '页面快照'
    case 'browser_screenshot': return '页面截图'
    case 'browser_act': return '页面交互'
    case 'browser_eval': return '页面脚本执行'
    case 'browser_console_network': return '控制台与网络日志'
    case 'browser_handoff': return '人工接管协助'
    default: return toolName || '内置浏览器'
  }
}

export function browserApprovalStatusLabel(status: BrowserApprovalStatus): string {
  switch (status) {
    case 'PENDING': return '等待确认'
    case 'APPROVED': return '已批准'
    case 'RUNNING': return '执行中'
    case 'COMPLETED': return '已完成'
    case 'FAILED': return '执行失败'
    case 'REJECTED': return '已拒绝'
    case 'CANCELLED': return '已中止'
    case 'INTERRUPTED': return '已中断'
    default: return status
  }
}

async function requestJson<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`/api${path}`, {
    ...init,
    headers: {
      ...(init?.body ? { 'Content-Type': 'application/json' } : {}),
      ...(init?.headers ?? {}),
    },
  })
  const text = await response.text()
  let parsed: unknown = null
  if (text) {
    try { parsed = JSON.parse(text) } catch { parsed = null }
  }
  if (!response.ok) {
    const message =
      parsed && typeof parsed === 'object' && 'message' in parsed && typeof (parsed as { message: unknown }).message === 'string'
        ? (parsed as { message: string }).message
        : `请求失败（HTTP ${response.status}）`
    throw new BrowserControlApiError(message, response.status)
  }
  return parsed as T
}

export async function fetchBrowserControlStatus(): Promise<BrowserControlStatus> {
  const data = await requestJson<BrowserControlStatus>('/browser-control/status')
  browserControlStatus.value = data
  return data
}

export async function saveBrowserControlSettings(settings: BrowserControlSettings): Promise<BrowserControlStatus> {
  const data = await requestJson<BrowserControlStatus>('/browser-control/settings', {
    method: 'PUT',
    body: JSON.stringify(settings),
  })
  browserControlStatus.value = data
  return data
}

export async function interruptBrowserControl(): Promise<{ stoppedRunIds: string[]; interruptedTabs: number }> {
  return requestJson('/browser-control/interrupt', { method: 'POST', body: '{}' })
}

export async function clearBrowserControlData(): Promise<{ ok: boolean }> {
  const bridge = browserBridge()
  if (bridge) return bridge.clearData()
  return requestJson('/browser-control/clear-data', { method: 'POST', body: '{}' })
}

export async function fetchRunBrowserApprovals(runId: string): Promise<BrowserApproval[]> {
  return requestJson<BrowserApproval[]>(`/runs/${encodeURIComponent(runId)}/browser-approvals`)
}

export async function decideBrowserApproval(
  id: string,
  approved: boolean,
  scope?: BrowserApprovalScope,
): Promise<BrowserApproval> {
  return requestJson<BrowserApproval>(`/browser-approvals/${encodeURIComponent(id)}/decision`, {
    method: 'POST',
    body: JSON.stringify({ approved, scope }),
  })
}

export function connectEmbeddedBrowser(onAutoOpen?: () => void): () => void {
  const bridge = browserBridge()
  void fetchBrowserControlStatus().catch(() => {})
  if (!bridge) return () => {}
  let prevPanelOpen = false
  let prevWaiting = false
  const apply = (state: EmbeddedBrowserState) => {
    embeddedBrowserState.value = state
    const isWaiting = state.activeControl?.state === 'WAITING_USER'
    if ((state.panelOpen && !prevPanelOpen) || (isWaiting && !prevWaiting)) {
      onAutoOpen?.()
    }
    prevPanelOpen = state.panelOpen
    prevWaiting = isWaiting
  }
  void bridge.getState().then(apply).catch(() => {})
  const unsubscribe = bridge.onState?.(apply) ?? (() => {})
  return () => unsubscribe()
}
