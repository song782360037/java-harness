import { computed, shallowRef } from 'vue'

export type DesktopDriverMode = 'AUTO_MANAGED' | 'CUSTOM_PATH'
export type DesktopDeliveryMode = 'BACKGROUND' | 'FOREGROUND'
export type DesktopApprovalPolicy = 'AUTONOMOUS' | 'PER_APP' | 'MANUAL'
export type DesktopDriverSource = 'MANAGED' | 'CUSTOM' | 'PATH' | 'NONE' | string
export type DesktopApprovalScope = 'ONCE' | 'SESSION_APP' | 'SESSION_ALL'
export type DesktopApprovalStatus =
  | 'PENDING'
  | 'APPROVED'
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'REJECTED'
  | 'CANCELLED'
  | 'INTERRUPTED'
  | 'TIMED_OUT'
  | string
export type SystemPermissionKind = 'accessibility' | 'screen-recording'

export interface DesktopControlSettings {
  revision: number
  enabled: boolean
  driverMode: DesktopDriverMode
  customDriverPath: string
  defaultDeliveryMode: DesktopDeliveryMode
  approvalPolicy: DesktopApprovalPolicy
  allowUnattendedWrite: boolean
  allowLanCompanionWrite: boolean
  maxImageEdge: number
  keepRecentScreenshots: number
  sensitiveAppBlocklist: string[]
  allowedApps: string[]
}

export interface DesktopDriverStatus {
  installed: boolean
  version: string
  executablePath: string
  source: DesktopDriverSource
  expectedVersion: string
  downloadSupported: boolean
  downloading: boolean
  downloadProgress: number
  downloadError: string
}

export interface DesktopControlHealth {
  available: boolean
  os: string
  sessionType: string
  accessibilityGranted: boolean
  screenCaptureGranted: boolean
  message: string
  hints: string[]
}

export interface DesktopActiveControl {
  active: boolean
  runId: string
  sessionId: string
  targetApp: string
  targetWindowTitle: string
  action: string
  startedAt: string | null
}

export interface DesktopControlStatus {
  settings: DesktopControlSettings
  driver: DesktopDriverStatus
  health: DesktopControlHealth
  activeControl: DesktopActiveControl
}

export interface EmergencyStopResult {
  stoppedRunIds: string[]
  driverInterrupted: boolean
}

export interface DesktopApproval {
  id: string
  runId: string
  callId: string
  toolName: string
  targetApp: string
  windowTitle: string
  actionSummary: string
  deliveryMode: DesktopDeliveryMode | string
  highRisk: boolean
  status: DesktopApprovalStatus
  grantScope: DesktopApprovalScope | '' | null
  detail: string
  decidedBy: string | null
  createdAt: string
  updatedAt: string
}

export interface EmergencyShortcutInfo {
  accelerator: string
  registered: boolean
}

export interface ElectronEmergencyStopResult {
  ok: boolean
  stoppedRunIds: string[]
  error?: string
}

export interface SystemPermissionResult {
  opened: boolean
  message: string
}

export interface DesktopControlBridge {
  getEmergencyShortcut(): Promise<EmergencyShortcutInfo>
  triggerEmergencyStop(): Promise<ElectronEmergencyStopResult>
  openSystemPermission(kind: SystemPermissionKind): Promise<SystemPermissionResult>
  onEmergencyStopped?(listener: (payload: { stoppedRunIds?: string[] }) => void): () => void
}

export interface ParsedDesktopToolOutput {
  imageIds: string[]
  cleanedText: string
}

export const DEFAULT_SENSITIVE_APP_BLOCKLIST = [
  '1Password',
  'Bitwarden',
  'KeePassXC',
  'KeePass',
  'Keychain Access',
  '钥匙串访问',
  'Credential Manager',
] as const

export const MIN_IMAGE_EDGE = 320
export const MAX_IMAGE_EDGE = 4096
export const DEFAULT_IMAGE_EDGE = 1280
export const MIN_RECENT_SCREENSHOTS = 1
export const MAX_RECENT_SCREENSHOTS = 10
export const DEFAULT_RECENT_SCREENSHOTS = 2

export class DesktopControlApiError extends Error {
  readonly status: number

  constructor(message: string, status: number) {
    super(message)
    this.name = 'DesktopControlApiError'
    this.status = status
  }

  get isConflict(): boolean {
    return this.status === 409
  }
}

const IMAGE_MARKER_PATTERN = /\[desktop_image:([A-Za-z0-9._-]+)\]/g

/** 解析工具输出中的 `[desktop_image:<imageId>]` 标记，安全提取图片 ID 并清理冗余空行。 */
export function parseDesktopImageMarkers(output: string | null | undefined): ParsedDesktopToolOutput {
  if (!output) return { imageIds: [], cleanedText: '' }
  const imageIds: string[] = []
  const seen = new Set<string>()
  const matches = output.matchAll(IMAGE_MARKER_PATTERN)
  for (const match of matches) {
    const id = match[1]
    if (!id || id === '.' || id === '..' || id.includes('..')) continue
    if (!seen.has(id)) {
      seen.add(id)
      imageIds.push(id)
    }
  }
  if (!imageIds.length) return { imageIds: [], cleanedText: output }

  const lines = output
    .replace(IMAGE_MARKER_PATTERN, '')
    .split(/\r?\n/)
  const compacted: string[] = []
  let previousBlank = false
  for (const line of lines) {
    const blank = line.trim().length === 0
    if (blank) {
      if (!previousBlank && compacted.length > 0) compacted.push('')
      previousBlank = true
    } else {
      compacted.push(line.replace(/[ \t]+$/g, ''))
      previousBlank = false
    }
  }
  while (compacted.length > 0 && compacted[compacted.length - 1] === '') {
    compacted.pop()
  }
  return { imageIds, cleanedText: compacted.join('\n') }
}

export function toolImageUrl(runId: string, imageId: string): string {
  return `/api/runs/${encodeURIComponent(runId)}/tool-images/${encodeURIComponent(imageId)}`
}

/** 仅当非高风险且存在明确目标应用时才允许授予 `SESSION_APP` 会话级权限。 */
export function canGrantSessionApp(approval: Pick<DesktopApproval, 'highRisk' | 'targetApp'>): boolean {
  return !approval.highRisk && Boolean(approval.targetApp && approval.targetApp.trim())
}

/** 仅当非高风险操作时才允许授予 `SESSION_ALL` 本会话自主执行权限。 */
export function canGrantSessionAll(approval: Pick<DesktopApproval, 'highRisk'>): boolean {
  return !approval.highRisk
}

/** 去空格、去空项并按大小写不敏感去重，保留首次出现的大小写格式。 */
export function normalizeAppList(values: readonly string[] | null | undefined): string[] {
  if (!Array.isArray(values)) return []
  const result: string[] = []
  const seen = new Set<string>()
  for (const raw of values) {
    if (typeof raw !== 'string') continue
    const trimmed = raw.trim()
    if (!trimmed) continue
    const key = trimmed.toLocaleLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    result.push(trimmed)
  }
  return result
}

function clampInt(value: unknown, fallback: number, min: number, max: number): number {
  const num = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(num)) return fallback
  return Math.min(max, Math.max(min, Math.round(num)))
}

export function normalizeDesktopControlSettings(
  input?: Partial<DesktopControlSettings> | null,
): DesktopControlSettings {
  const source = input ?? {}
  const approvalPolicy: DesktopApprovalPolicy =
    source.approvalPolicy === 'PER_APP' || source.approvalPolicy === 'MANUAL'
      ? source.approvalPolicy
      : 'AUTONOMOUS'
  return {
    revision: clampInt(source.revision, 0, 0, Number.MAX_SAFE_INTEGER),
    enabled: Boolean(source.enabled),
    driverMode: source.driverMode === 'CUSTOM_PATH' ? 'CUSTOM_PATH' : 'AUTO_MANAGED',
    customDriverPath: typeof source.customDriverPath === 'string' ? source.customDriverPath.trim() : '',
    defaultDeliveryMode: source.defaultDeliveryMode === 'FOREGROUND' ? 'FOREGROUND' : 'BACKGROUND',
    approvalPolicy,
    allowUnattendedWrite: Boolean(source.allowUnattendedWrite),
    allowLanCompanionWrite: Boolean(source.allowLanCompanionWrite),
    maxImageEdge: clampInt(source.maxImageEdge, DEFAULT_IMAGE_EDGE, MIN_IMAGE_EDGE, MAX_IMAGE_EDGE),
    keepRecentScreenshots: clampInt(
      source.keepRecentScreenshots,
      DEFAULT_RECENT_SCREENSHOTS,
      MIN_RECENT_SCREENSHOTS,
      MAX_RECENT_SCREENSHOTS,
    ),
    sensitiveAppBlocklist: normalizeAppList(source.sensitiveAppBlocklist),
    allowedApps: normalizeAppList(source.allowedApps),
  }
}

export function normalizeDesktopControlStatus(
  raw?: Partial<DesktopControlStatus> | null,
): DesktopControlStatus {
  const value = raw ?? {}
  const driver = value.driver ?? ({} as Partial<DesktopDriverStatus>)
  const health = value.health ?? ({} as Partial<DesktopControlHealth>)
  const active = value.activeControl ?? ({} as Partial<DesktopActiveControl>)
  return {
    settings: normalizeDesktopControlSettings(value.settings),
    driver: {
      installed: Boolean(driver.installed),
      version: typeof driver.version === 'string' ? driver.version : '',
      executablePath: typeof driver.executablePath === 'string' ? driver.executablePath : '',
      source: typeof driver.source === 'string' ? driver.source : 'NONE',
      expectedVersion: typeof driver.expectedVersion === 'string' ? driver.expectedVersion : '',
      downloadSupported: driver.downloadSupported !== false,
      downloading: Boolean(driver.downloading),
      downloadProgress: clampInt(driver.downloadProgress, 0, 0, 100),
      downloadError: typeof driver.downloadError === 'string' ? driver.downloadError : '',
    },
    health: {
      available: Boolean(health.available),
      os: typeof health.os === 'string' ? health.os : '',
      sessionType: typeof health.sessionType === 'string' ? health.sessionType : '',
      accessibilityGranted: Boolean(health.accessibilityGranted),
      screenCaptureGranted: Boolean(health.screenCaptureGranted),
      message: typeof health.message === 'string' ? health.message : '',
      hints: Array.isArray(health.hints)
        ? health.hints.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
        : [],
    },
    activeControl: {
      active: Boolean(active.active),
      runId: typeof active.runId === 'string' ? active.runId : '',
      sessionId: typeof active.sessionId === 'string' ? active.sessionId : '',
      targetApp: typeof active.targetApp === 'string' ? active.targetApp : '',
      targetWindowTitle: typeof active.targetWindowTitle === 'string' ? active.targetWindowTitle : '',
      action: typeof active.action === 'string' ? active.action : '',
      startedAt: typeof active.startedAt === 'string' && active.startedAt ? active.startedAt : null,
    },
  }
}

export function isMacOs(os: string | null | undefined): boolean {
  if (!os) return false
  return /mac|darwin|osx/i.test(os)
}

export function isLinuxWayland(os: string | null | undefined, sessionType: string | null | undefined): boolean {
  if (!sessionType) return false
  const wayland = /wayland/i.test(sessionType)
  if (!wayland) return false
  return !os || /linux/i.test(os)
}

export function formatOsLabel(os: string | null | undefined): string {
  if (!os) return '未检测'
  if (isMacOs(os)) return 'macOS'
  if (/^win|windows/i.test(os)) return 'Windows'
  if (/linux/i.test(os)) return 'Linux'
  return os
}

export function driverSourceLabel(source: string | null | undefined): string {
  switch ((source || '').toUpperCase()) {
    case 'MANAGED':
      return '托管安装'
    case 'CUSTOM':
      return '自定义路径'
    case 'PATH':
      return '系统 PATH'
    default:
      return '未检测到'
  }
}

export function desktopDeliveryModeLabel(mode: string | null | undefined): string {
  return (mode || '').toUpperCase() === 'FOREGROUND' ? '前台交付' : '后台不抢焦点'
}

export function desktopApprovalStatusLabel(status: string | null | undefined): string {
  switch ((status || '').toUpperCase()) {
    case 'PENDING':
      return '等待审批'
    case 'APPROVED':
      return '已批准'
    case 'RUNNING':
      return '执行中'
    case 'COMPLETED':
      return '已完成'
    case 'FAILED':
      return '执行失败'
    case 'REJECTED':
      return '已拒绝'
    case 'CANCELLED':
      return '已取消'
    case 'INTERRUPTED':
      return '已中断'
    case 'TIMED_OUT':
      return '已超时'
    default:
      return status || '未知'
  }
}

export function desktopApprovalScopeLabel(scope: string | null | undefined): string {
  if (scope === 'SESSION_ALL') return '本会话自主执行'
  if (scope === 'SESSION_APP') return '本会话允许该应用'
  if (scope === 'ONCE') return '仅本次'
  return ''
}

const APPROVED_LIFECYCLE_STATUSES = new Set(['APPROVED', 'RUNNING', 'COMPLETED', 'FAILED'])

export function desktopApprovalDecidedByLabel(
  decidedBy: string | null | undefined,
  status: string,
  grantScope?: string | null,
): string {
  const normalizedStatus = (status || '').toUpperCase()
  if (decidedBy === 'FULL_ACCESS') return '完全访问自动批准'
  if (decidedBy === 'SESSION_ALL') return '本会话自主执行'
  if (decidedBy === 'SESSION_GRANT' || decidedBy === 'SESSION_APP') return '本会话允许该应用'
  if (decidedBy === 'ALLOWED_APP' || decidedBy === 'ALLOWLIST') return '白名单自动批准'
  if (decidedBy === 'RULE') return normalizedStatus === 'REJECTED' ? '策略拒绝' : '规则自动批准'
  if (APPROVED_LIFECYCLE_STATUSES.has(normalizedStatus) && grantScope) {
    return desktopApprovalScopeLabel(grantScope)
  }
  return ''
}

export function desktopToolDisplayName(toolName: string): string {
  switch (toolName) {
    case 'desktop_windows':
      return '列出窗口'
    case 'desktop_observe':
      return '观测窗口'
    case 'desktop_click':
      return '点击元素'
    case 'desktop_type':
      return '输入文本'
    case 'desktop_key':
      return '按键 / 快捷键'
    case 'desktop_scroll':
      return '滚动 / 拖拽'
    case 'desktop_app':
      return '应用控制'
    default:
      return toolName || '桌面操作'
  }
}

export function formatShortcutDisplay(accelerator: string | null | undefined, os?: string): string {
  if (!accelerator) return ''
  const mac = os
    ? isMacOs(os)
    : typeof navigator !== 'undefined' && /Mac|iPhone|iPad/i.test(navigator.platform || navigator.userAgent)
  if (mac) {
    return accelerator
      .replace(/CommandOrControl|CmdOrCtrl|Command|Cmd/gi, '⌘')
      .replace(/Control|Ctrl/gi, '⌃')
      .replace(/Shift/gi, '⇧')
      .replace(/Alt|Option/gi, '⌥')
      .replace(/Backspace/gi, '⌫')
      .replace(/Escape|Esc/gi, '⎋')
      .replace(/\+/g, '')
  }
  return accelerator
    .replace(/CommandOrControl|CmdOrCtrl/gi, 'Ctrl')
    .replace(/\+/g, ' + ')
}

export function formatDesktopControlError(
  cause: unknown,
  fallback = '本机桌面控制操作失败，请稍后重试。',
): { message: string; isConflict: boolean } {
  if (cause instanceof DesktopControlApiError) {
    if (cause.isConflict) {
      return {
        message: '配置已被其他页面更新（版本冲突 409），请加载最新配置后再保存。',
        isConflict: true,
      }
    }
    return { message: cause.message || fallback, isConflict: false }
  }
  if (cause instanceof Error && cause.message) {
    return { message: cause.message, isConflict: false }
  }
  return { message: fallback, isConflict: false }
}

async function requestJson<T>(
  path: string,
  options: { method?: 'GET' | 'POST' | 'PUT'; body?: unknown; signal?: AbortSignal } = {},
): Promise<T> {
  const method = options.method ?? 'GET'
  const init: RequestInit = { method, signal: options.signal }
  if (options.body !== undefined) {
    init.headers = { 'Content-Type': 'application/json' }
    init.body = JSON.stringify(options.body)
  }
  const response = await fetch(`/api${path}`, init)
  if (!response.ok) {
    const payload = (await response.json().catch(() => ({}))) as { message?: string; error?: string }
    const msg = payload.message || payload.error || `请求失败（${response.status}）`
    throw new DesktopControlApiError(msg, response.status)
  }
  if (response.status === 204) return undefined as T
  return (await response.json()) as T
}

export async function fetchDesktopControlStatus(signal?: AbortSignal): Promise<DesktopControlStatus> {
  const raw = await requestJson<Partial<DesktopControlStatus>>('/desktop-control/status', { signal })
  return normalizeDesktopControlStatus(raw)
}

export async function saveDesktopControlSettings(
  settings: DesktopControlSettings,
): Promise<DesktopControlStatus> {
  const normalized = normalizeDesktopControlSettings(settings)
  const raw = await requestJson<Partial<DesktopControlStatus>>('/desktop-control/settings', {
    method: 'PUT',
    body: normalized,
  })
  return normalizeDesktopControlStatus(raw)
}

export async function installDesktopDriver(): Promise<DesktopControlStatus> {
  const raw = await requestJson<Partial<DesktopControlStatus>>('/desktop-control/driver/install', {
    method: 'POST',
    body: {},
  })
  return normalizeDesktopControlStatus(raw)
}

export async function checkDesktopDriver(): Promise<DesktopControlStatus> {
  const raw = await requestJson<Partial<DesktopControlStatus>>('/desktop-control/driver/check', {
    method: 'POST',
    body: {},
  })
  return normalizeDesktopControlStatus(raw)
}

export async function triggerBackendEmergencyStop(): Promise<EmergencyStopResult> {
  const raw = await requestJson<Partial<EmergencyStopResult>>('/desktop-control/emergency-stop', {
    method: 'POST',
    body: {},
  })
  return {
    stoppedRunIds: Array.isArray(raw?.stoppedRunIds) ? raw.stoppedRunIds.filter((id): id is string => typeof id === 'string') : [],
    driverInterrupted: Boolean(raw?.driverInterrupted),
  }
}

export async function fetchRunDesktopApprovals(
  runId: string,
  signal?: AbortSignal,
): Promise<DesktopApproval[]> {
  const list = await requestJson<DesktopApproval[]>(
    `/runs/${encodeURIComponent(runId)}/desktop-approvals`,
    { signal },
  )
  return Array.isArray(list) ? list : []
}

export async function decideDesktopApproval(
  id: string,
  approved: boolean,
  scope?: DesktopApprovalScope,
): Promise<DesktopApproval> {
  const body: { approved: boolean; scope?: DesktopApprovalScope } = approved
    ? { approved: true, scope: scope ?? 'ONCE' }
    : { approved: false }
  return requestJson<DesktopApproval>(`/desktop-approvals/${encodeURIComponent(id)}/decision`, {
    method: 'POST',
    body,
  })
}

function getBridge(): DesktopControlBridge | undefined {
  if (typeof window === 'undefined') return undefined
  return (window as unknown as { harnessDesktop?: { desktopControl?: DesktopControlBridge } })
    .harnessDesktop?.desktopControl
}

export function hasDesktopControlBridge(): boolean {
  return Boolean(getBridge())
}

export async function getDesktopEmergencyShortcut(): Promise<EmergencyShortcutInfo | null> {
  const bridge = getBridge()
  if (!bridge?.getEmergencyShortcut) return null
  try {
    const info = await bridge.getEmergencyShortcut()
    if (!info || typeof info.accelerator !== 'string') return null
    return { accelerator: info.accelerator, registered: Boolean(info.registered) }
  } catch {
    return null
  }
}

export async function triggerDesktopEmergencyStop(): Promise<EmergencyStopResult & { viaElectron: boolean }> {
  const bridge = getBridge()
  if (bridge?.triggerEmergencyStop) {
    try {
      const result = await bridge.triggerEmergencyStop()
      if (result?.ok) {
        return {
          stoppedRunIds: Array.isArray(result.stoppedRunIds) ? result.stoppedRunIds : [],
          driverInterrupted: true,
          viaElectron: true,
        }
      }
    } catch {
      // Electron IPC 不可用时降级到直连后端急停接口。
    }
  }
  const backend = await triggerBackendEmergencyStop()
  return { ...backend, viaElectron: false }
}

export async function openDesktopSystemPermission(
  kind: SystemPermissionKind,
): Promise<SystemPermissionResult> {
  const bridge = getBridge()
  if (bridge?.openSystemPermission) {
    try {
      const result = await bridge.openSystemPermission(kind)
      return {
        opened: Boolean(result?.opened),
        message: result?.message || (result?.opened ? '已打开系统权限设置' : '未能打开系统权限设置'),
      }
    } catch (cause) {
      return {
        opened: false,
        message: cause instanceof Error ? cause.message : '调用桌面客户端打开系统设置失败',
      }
    }
  }
  return {
    opened: false,
    message:
      kind === 'accessibility'
        ? '浏览器模式下请手动前往「系统设置 → 隐私与安全性 → 辅助功能」授予权限。'
        : '浏览器模式下请手动前往「系统设置 → 隐私与安全性 → 录屏与系统录音」授予权限。',
  }
}

/** 全局响应式状态：供工作台横幅、灵动岛和设置页共享。 */
export const desktopControlStatus = shallowRef<DesktopControlStatus | null>(null)
export const desktopControlShortcut = shallowRef<EmergencyShortcutInfo | null>(null)
export const activeDesktopControl = computed<DesktopActiveControl | null>(
  () => desktopControlStatus.value?.activeControl ?? null,
)

export async function refreshDesktopControlStatus(signal?: AbortSignal): Promise<DesktopControlStatus> {
  const status = await fetchDesktopControlStatus(signal)
  desktopControlStatus.value = status
  return status
}

export interface StatusPollerOptions {
  intervalMs?: number
  fetchStatus?: (signal: AbortSignal) => Promise<DesktopControlStatus>
  shouldContinue: (status: DesktopControlStatus) => boolean
  onStatus: (status: DesktopControlStatus) => void
  isPaused?: () => boolean
}

/** 受控状态轮询器：在驱动下载或活跃控制期间按固定间隔刷新，结束或卸载时立即清理定时器与在途请求。 */
export function createStatusPoller(options: StatusPollerOptions) {
  const intervalMs = options.intervalMs ?? 1000
  const fetcher = options.fetchStatus ?? refreshDesktopControlStatus
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | undefined
  let active = false
  let inflight = false

  const clear = () => {
    clearTimeout(timer)
    timer = undefined
  }

  const schedule = () => {
    clear()
    if (!active) return
    timer = setTimeout(() => {
      void tick()
    }, intervalMs)
  }

  const tick = async () => {
    if (!active) return
    if (inflight || options.isPaused?.()) {
      schedule()
      return
    }
    inflight = true
    controller = new AbortController()
    try {
      const latest = await fetcher(controller.signal)
      if (!active) return
      options.onStatus(latest)
      if (options.shouldContinue(latest)) {
        schedule()
      } else {
        active = false
        clear()
      }
    } catch {
      if (active) schedule()
    } finally {
      inflight = false
      controller = undefined
    }
  }

  return {
    sync(status: DesktopControlStatus | null | undefined) {
      if (status && options.shouldContinue(status)) {
        if (!active) {
          active = true
          schedule()
        }
      } else {
        active = false
        clear()
        controller?.abort()
        controller = undefined
      }
    },
    stop() {
      active = false
      clear()
      controller?.abort()
      controller = undefined
    },
    isRunning() {
      return active
    },
  }
}

/** 在主工作台轻量轮询桌面控制状态并监听 Electron 急停通知；离开页面时自动清理。 */
export function connectDesktopControlStatus(onEmergencyStopped?: () => void): () => void {
  let disposed = false
  let loading = false
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | undefined
  let backoffMs = 4000

  void getDesktopEmergencyShortcut().then(info => {
    if (!disposed) desktopControlShortcut.value = info
  })

  const bridge = getBridge()
  const unsubscribeEmergency = bridge?.onEmergencyStopped
    ? bridge.onEmergencyStopped(() => {
        if (disposed) return
        void poll()
        onEmergencyStopped?.()
      })
    : undefined

  const nextInterval = (): number => {
    if (typeof document !== 'undefined' && document.hidden) return 12000
    const current = desktopControlStatus.value
    if (current?.activeControl.active) return 1200
    if (current?.driver.downloading) return 1500
    if (current?.settings.enabled) return 4000
    return 10000
  }

  const poll = async () => {
    if (loading || disposed) return
    loading = true
    clearTimeout(timer)
    controller = new AbortController()
    const timeout = setTimeout(() => controller?.abort(), 8000)
    try {
      await refreshDesktopControlStatus(controller.signal)
      backoffMs = 4000
    } catch {
      // 后端尚未就绪或暂不可用时温和退避，避免阻塞工作台。
      backoffMs = Math.min(backoffMs * 2, 30000)
    } finally {
      clearTimeout(timeout)
      loading = false
      if (!disposed) {
        const delay = desktopControlStatus.value ? nextInterval() : backoffMs
        timer = setTimeout(poll, delay)
      }
    }
  }

  const resume = () => {
    if (typeof document === 'undefined' || !document.hidden) void poll()
  }

  if (typeof document !== 'undefined') document.addEventListener('visibilitychange', resume)
  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    window.addEventListener('online', resume)
  }

  void poll()

  return () => {
    disposed = true
    controller?.abort()
    clearTimeout(timer)
    unsubscribeEmergency?.()
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', resume)
    if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function') {
      window.removeEventListener('online', resume)
    }
  }
}
