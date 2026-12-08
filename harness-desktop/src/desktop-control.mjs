import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))

/**
 * 跨平台全局急停快捷键候选列表（有序降级）。
 * 注意：Windows 上 Ctrl+Shift+Esc 被任务管理器占用，globalShortcut.register 会失败，因此绝不列入候选。
 */
export const DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES = Object.freeze([
  'CommandOrControl+Shift+Backspace',
  'CommandOrControl+Alt+Shift+K',
  'CommandOrControl+Shift+F12',
])

export const IDLE_POLL_INTERVAL_MS = 3000
export const ACTIVE_POLL_INTERVAL_MS = 800
export const MAX_ERROR_BACKOFF_MS = 30_000
export const EMERGENCY_STOP_TIMEOUT_MS = 3000
export const STATUS_POLL_TIMEOUT_MS = 3000
export const STOPPED_BANNER_DURATION_MS = 2200
export const ERROR_BANNER_DURATION_MS = 3500
export const MAX_STALE_POLL_ERRORS = 3
export const OVERLAY_WIDTH = 560
export const OVERLAY_HEIGHT = 68

const ALLOWED_PERMISSION_KINDS = new Set(['accessibility', 'screen-recording'])
const MAX_TARGET_APP_CHARS = 40

/** 规范化后端基础地址，去除末尾多余斜杠。 */
function normalizeBaseUrl(url) {
  return typeof url === 'string' ? url.trim().replace(/\/+$/, '') : ''
}

/** 截断过长的应用名，避免悬浮条横向溢出。 */
function formatTargetApp(targetApp) {
  const trimmed = typeof targetApp === 'string' ? targetApp.trim() : ''
  if (!trimmed) return '本机桌面'
  return trimmed.length > MAX_TARGET_APP_CHARS ? `${trimmed.slice(0, MAX_TARGET_APP_CHARS - 1)}…` : trimmed
}

/** 将 Electron 快捷键字符串格式化为符合当前操作系统的展示文案。 */
export function formatShortcutLabel(accelerator, platform = process.platform) {
  if (typeof accelerator !== 'string' || !accelerator.trim()) return ''
  const tokens = accelerator.split('+').map(part => part.trim()).filter(Boolean)
  if (!tokens.length) return ''
  if (platform === 'darwin') {
    const map = {
      CommandOrControl: '⌘',
      CmdOrCtrl: '⌘',
      Command: '⌘',
      Cmd: '⌘',
      Control: '⌃',
      Ctrl: '⌃',
      Alt: '⌥',
      Option: '⌥',
      Shift: '⇧',
      Backspace: '⌫',
      Delete: '⌦',
      Escape: '⎋',
      Esc: '⎋',
    }
    return tokens.map(token => map[token] || token).join('')
  }
  const map = {
    CommandOrControl: 'Ctrl',
    CmdOrCtrl: 'Ctrl',
    Command: 'Meta',
    Cmd: 'Meta',
    Option: 'Alt',
    Esc: 'Esc',
  }
  return tokens.map(token => map[token] || token).join('+')
}

/** 按候选顺序尝试注册跨平台全局急停快捷键，命中首个可用项即停止。 */
export function registerEmergencyShortcut({
  globalShortcut,
  candidates = DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES,
  onTrigger,
} = {}) {
  const list = Array.isArray(candidates) ? candidates : DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES
  if (!globalShortcut || typeof globalShortcut.register !== 'function') {
    return { accelerator: '', registered: false, unregister() {} }
  }
  const safeTrigger = () => {
    try {
      Promise.resolve(onTrigger?.()).catch(() => {})
    } catch {
      // 全局快捷键回调不允许抛出未捕获异常。
    }
  }
  for (const candidate of list) {
    if (typeof candidate !== 'string' || !candidate.trim()) continue
    const accelerator = candidate.trim()
    let ok = false
    try {
      ok = Boolean(globalShortcut.register(accelerator, safeTrigger))
    } catch {
      ok = false
    }
    if (ok) {
      let active = true
      return {
        accelerator,
        registered: true,
        unregister() {
          if (!active) return
          active = false
          try {
            globalShortcut.unregister?.(accelerator)
          } catch {
            // 退出阶段清理快捷键失败时静默忽略。
          }
        },
      }
    }
  }
  return { accelerator: '', registered: false, unregister() {} }
}

/** 解析 OS 权限跳转目标与引导文案；严格校验 kind 白名单。 */
export function resolvePermissionDeepLink(kind, platform = process.platform) {
  if (!ALLOWED_PERMISSION_KINDS.has(kind)) {
    throw new Error('无效的系统权限类型')
  }
  if (platform === 'darwin') {
    const anchor = kind === 'accessibility' ? 'Privacy_Accessibility' : 'Privacy_ScreenCapture'
    return {
      url: `x-apple.systempreferences:com.apple.preference.security?${anchor}`,
      openedMessage: '已打开 macOS 系统隐私设置',
      fallbackMessage: '无法自动打开 macOS 系统设置，请手动前往「系统设置 → 隐私与安全性」授权',
    }
  }
  if (platform === 'win32') {
    return {
      url: null,
      openedMessage: '',
      fallbackMessage: 'Windows 通常无需额外系统授权；若目标窗口为管理员权限，请以普通权限运行或人工操作',
    }
  }
  if (platform === 'linux') {
    return {
      url: null,
      openedMessage: '',
      fallbackMessage: 'Linux 请确认桌面会话为 X11/XWayland（或授权 Wayland Portal）且已启用 at-spi2-core',
    }
  }
  return {
    url: null,
    openedMessage: '',
    fallbackMessage: '当前操作系统不支持自动跳转系统权限设置，请手动检查系统权限',
  }
}

/** 执行 OS 权限深链打开，确保不抛出未捕获异常且始终返回规范结果。 */
export async function openSystemPermission({
  kind,
  platform = process.platform,
  openExternal,
} = {}) {
  const target = resolvePermissionDeepLink(kind, platform)
  if (!target.url) {
    return { opened: false, message: target.fallbackMessage }
  }
  if (typeof openExternal !== 'function') {
    return { opened: false, message: target.fallbackMessage }
  }
  try {
    await openExternal(target.url)
    return { opened: true, message: target.openedMessage }
  } catch {
    return { opened: false, message: target.fallbackMessage }
  }
}

/** 校验来自主窗口主文档且同源于本地后端的 IPC 请求。 */
export function isTrustedMainFrame(event, { getWindow, backendUrl } = {}) {
  const window = getWindow?.()
  if (!window || window.isDestroyed?.() || !backendUrl) return false
  if (!event || event.sender !== window.webContents || event.senderFrame !== window.webContents.mainFrame) return false
  try {
    return new URL(event.senderFrame.url).origin === new URL(backendUrl).origin
  } catch {
    return false
  }
}

/** 校验来自本进程专属悬浮状态窗主文档的 IPC 请求。 */
export function isTrustedOverlayFrame(event, { getOverlayWindow, overlayUrl, platform = process.platform } = {}) {
  const window = getOverlayWindow?.()
  if (!window || window.isDestroyed?.() || !overlayUrl) return false
  if (!event || event.sender !== window.webContents || event.senderFrame !== window.webContents.mainFrame) return false
  try {
    const senderUrl = new URL(event.senderFrame.url)
    const expectedUrl = new URL(overlayUrl)
    if (senderUrl.protocol !== 'file:' || expectedUrl.protocol !== 'file:') return false
    const actualPath = decodeURIComponent(senderUrl.pathname)
    const expectedPath = decodeURIComponent(expectedUrl.pathname)
    return platform === 'win32'
      ? actualPath.toLowerCase() === expectedPath.toLowerCase()
      : actualPath === expectedPath
  } catch {
    return false
  }
}

/** 计算悬浮状态条在主显示器工作区顶部居中的坐标与尺寸。 */
export function computeOverlayBounds(workArea, size = { width: OVERLAY_WIDTH, height: OVERLAY_HEIGHT }) {
  const areaX = Number.isFinite(workArea?.x) ? workArea.x : 0
  const areaY = Number.isFinite(workArea?.y) ? workArea.y : 0
  const areaWidth = Number.isFinite(workArea?.width) && workArea.width > 0 ? workArea.width : 1280
  const areaHeight = Number.isFinite(workArea?.height) && workArea.height > 0 ? workArea.height : 720
  const width = Math.min(size.width, Math.max(280, areaWidth - 24))
  const height = Math.min(size.height, Math.max(48, areaHeight - 24))
  const x = Math.round(areaX + (areaWidth - width) / 2)
  const y = Math.round(areaY + 14)
  return { x, y, width, height }
}

/** 计算下一次状态轮询延迟：活跃高频、空闲低频、失败指数退避。 */
export function computeNextPollDelay({
  active = false,
  consecutiveErrors = 0,
  idleMs = IDLE_POLL_INTERVAL_MS,
  activeMs = ACTIVE_POLL_INTERVAL_MS,
  maxBackoffMs = MAX_ERROR_BACKOFF_MS,
} = {}) {
  if (consecutiveErrors > 0) {
    const base = active ? Math.max(activeMs, 1500) : idleMs
    return Math.min(maxBackoffMs, base * 2 ** (consecutiveErrors - 1))
  }
  return active ? activeMs : idleMs
}

/** 调用本地后端急停接口（短超时、永不抛出未捕获异常）。 */
export async function requestEmergencyStop({
  backendUrl,
  fetchImpl = globalThis.fetch,
  timeoutMs = EMERGENCY_STOP_TIMEOUT_MS,
} = {}) {
  const base = normalizeBaseUrl(backendUrl)
  if (!base) {
    return { ok: false, stoppedRunIds: [], driverInterrupted: false, error: '后端服务尚未就绪' }
  }
  if (typeof fetchImpl !== 'function') {
    return { ok: false, stoppedRunIds: [], driverInterrupted: false, error: '当前运行环境不支持网络请求' }
  }
  try {
    const response = await fetchImpl(`${base}/api/desktop-control/emergency-stop`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
      signal: AbortSignal.timeout(timeoutMs),
    })
    const body = await response.json().catch(() => null)
    if (!response.ok) {
      const detail = typeof body?.message === 'string' && body.message.trim()
        ? body.message.trim()
        : typeof body?.error === 'string' && body.error.trim()
          ? body.error.trim()
          : `紧急停止请求失败（HTTP ${response.status}）`
      return { ok: false, stoppedRunIds: [], driverInterrupted: false, error: detail }
    }
    const stoppedRunIds = Array.isArray(body?.stoppedRunIds)
      ? body.stoppedRunIds.filter(id => typeof id === 'string' && id.trim().length > 0)
      : []
    const driverInterrupted = Boolean(body?.driverInterrupted)
    return { ok: true, stoppedRunIds, driverInterrupted }
  } catch (error) {
    const timedOut = error?.name === 'TimeoutError' || error?.name === 'AbortError'
    const message = timedOut
      ? '紧急停止请求超时，请检查本机服务状态'
      : (error instanceof Error && error.message ? error.message : '无法连接本机后端执行急停')
    return { ok: false, stoppedRunIds: [], driverInterrupted: false, error: message }
  }
}

/** 拉取桌面控制实时状态。 */
export async function fetchDesktopControlStatus({
  backendUrl,
  fetchImpl = globalThis.fetch,
  timeoutMs = STATUS_POLL_TIMEOUT_MS,
} = {}) {
  const base = normalizeBaseUrl(backendUrl)
  if (!base) throw new Error('后端地址为空')
  const response = await fetchImpl(`${base}/api/desktop-control/status`, {
    signal: AbortSignal.timeout(timeoutMs),
  })
  if (!response.ok) throw new Error(`HTTP ${response.status}`)
  return response.json()
}

/** 悬浮状态条纯状态机：统一管理操控中、急停中、已急停与隐藏切换。 */
export class DesktopOverlayStateMachine {
  constructor({
    shortcut = { accelerator: '', registered: false },
    platform = process.platform,
    stoppedBannerMs = STOPPED_BANNER_DURATION_MS,
    errorBannerMs = ERROR_BANNER_DURATION_MS,
  } = {}) {
    this.platform = platform
    this.stoppedBannerMs = stoppedBannerMs
    this.errorBannerMs = errorBannerMs
    this.wasVisibleBeforeStop = false
    this.lastStoppedRunIds = new Set()
    this.bannerExpiresAt = 0
    this.state = this.createHiddenState(shortcut)
  }

  createHiddenState(shortcut = {
    accelerator: this.state?.shortcutAccelerator || '',
    registered: Boolean(this.state?.shortcutRegistered),
  }) {
    const accelerator = typeof shortcut?.accelerator === 'string' ? shortcut.accelerator : ''
    const registered = Boolean(shortcut?.registered && accelerator)
    return {
      visible: false,
      phase: 'hidden',
      targetApp: '',
      targetWindowTitle: '',
      action: '',
      runId: '',
      sessionId: '',
      startedAt: null,
      shortcutAccelerator: accelerator,
      shortcutLabel: registered ? formatShortcutLabel(accelerator, this.platform) : '',
      shortcutRegistered: registered,
      message: '',
      stoppedCount: 0,
    }
  }

  snapshot() {
    return { ...this.state }
  }

  setShortcut(shortcut) {
    const accelerator = typeof shortcut?.accelerator === 'string' ? shortcut.accelerator : ''
    const registered = Boolean(shortcut?.registered && accelerator)
    this.state = {
      ...this.state,
      shortcutAccelerator: accelerator,
      shortcutLabel: registered ? formatShortcutLabel(accelerator, this.platform) : '',
      shortcutRegistered: registered,
    }
    return this.snapshot()
  }

  applyStatus(status, now = Date.now()) {
    // 急停请求进行中时不让在途轮询把界面闪回操控态。
    if (this.state.phase === 'stopping') return this.snapshot()

    const activeControl = status?.activeControl
    const isActive = Boolean(activeControl?.active)
    const runId = typeof activeControl?.runId === 'string' ? activeControl.runId : ''

    if (this.state.phase === 'stopped' && now < this.bannerExpiresAt) {
      if (!isActive) return this.snapshot()
      // 刚被急停的旧任务若仍有延迟轮询回报，不覆盖“已急停”反馈；若是全新任务则立即切回操控态。
      if (!runId || this.lastStoppedRunIds.has(runId)) return this.snapshot()
    }

    if (this.state.phase === 'error' && now < this.bannerExpiresAt && !isActive) {
      return this.snapshot()
    }

    if (!isActive) {
      this.bannerExpiresAt = 0
      this.state = this.createHiddenState()
      return this.snapshot()
    }

    const targetApp = typeof activeControl.targetApp === 'string' ? activeControl.targetApp.trim() : ''
    const targetWindowTitle = typeof activeControl.targetWindowTitle === 'string' ? activeControl.targetWindowTitle.trim() : ''
    const action = typeof activeControl.action === 'string' ? activeControl.action.trim() : ''
    const sessionId = typeof activeControl.sessionId === 'string' ? activeControl.sessionId : ''
    const startedAt = typeof activeControl.startedAt === 'string' ? activeControl.startedAt : null

    this.bannerExpiresAt = 0
    this.state = {
      ...this.state,
      visible: true,
      phase: 'active',
      targetApp,
      targetWindowTitle,
      action,
      runId,
      sessionId,
      startedAt,
      message: `AI 正在操控 ${formatTargetApp(targetApp)}`,
      stoppedCount: 0,
    }
    return this.snapshot()
  }

  beginEmergencyStop() {
    this.wasVisibleBeforeStop = this.state.visible
    if (!this.state.visible) return this.snapshot()
    this.bannerExpiresAt = 0
    this.state = {
      ...this.state,
      visible: true,
      phase: 'stopping',
      message: '正在急停…',
    }
    return this.snapshot()
  }

  completeEmergencyStop(result, now = Date.now()) {
    const ok = Boolean(result?.ok)
    const stoppedRunIds = Array.isArray(result?.stoppedRunIds) ? result.stoppedRunIds : []
    const driverInterrupted = Boolean(result?.driverInterrupted)

    if (ok) {
      this.lastStoppedRunIds = new Set(stoppedRunIds)
      if (this.wasVisibleBeforeStop || stoppedRunIds.length > 0 || driverInterrupted) {
        this.bannerExpiresAt = now + this.stoppedBannerMs
        this.state = {
          ...this.state,
          visible: true,
          phase: 'stopped',
          message: '已急停',
          stoppedCount: stoppedRunIds.length,
        }
      } else {
        this.bannerExpiresAt = 0
        this.state = this.createHiddenState()
      }
      this.wasVisibleBeforeStop = false
      return this.snapshot()
    }

    if (this.wasVisibleBeforeStop) {
      this.bannerExpiresAt = now + this.errorBannerMs
      this.state = {
        ...this.state,
        visible: true,
        phase: 'error',
        message: result?.error || '急停失败，请手动接管',
      }
    } else {
      this.bannerExpiresAt = 0
      this.state = this.createHiddenState()
    }
    this.wasVisibleBeforeStop = false
    return this.snapshot()
  }

  expireBanner(now = Date.now()) {
    if ((this.state.phase === 'stopped' || this.state.phase === 'error') && now >= this.bannerExpiresAt) {
      this.bannerExpiresAt = 0
      this.state = this.createHiddenState()
    }
    return this.snapshot()
  }

  reset() {
    this.wasVisibleBeforeStop = false
    this.lastStoppedRunIds = new Set()
    this.bannerExpiresAt = 0
    this.state = this.createHiddenState()
    return this.snapshot()
  }
}

/** 串行状态轮询器：活跃时提速，失败时指数退避并在连续失败达到阈值后清理过期悬浮态。 */
export class DesktopStatusPoller {
  constructor({
    read,
    onStatus,
    onStale,
    idleMs = IDLE_POLL_INTERVAL_MS,
    activeMs = ACTIVE_POLL_INTERVAL_MS,
    maxBackoffMs = MAX_ERROR_BACKOFF_MS,
    maxStaleErrors = MAX_STALE_POLL_ERRORS,
    setTimeoutImpl = setTimeout,
    clearTimeoutImpl = clearTimeout,
  }) {
    this.read = read
    this.onStatus = onStatus
    this.onStale = onStale
    this.idleMs = idleMs
    this.activeMs = activeMs
    this.maxBackoffMs = maxBackoffMs
    this.maxStaleErrors = maxStaleErrors
    this.setTimeoutImpl = setTimeoutImpl
    this.clearTimeoutImpl = clearTimeoutImpl
    this.stopped = true
    this.active = false
    this.consecutiveErrors = 0
    this.timer = undefined
  }

  async poll() {
    if (this.stopped) return
    try {
      const status = await this.read()
      if (this.stopped) return
      this.consecutiveErrors = 0
      this.active = Boolean(status?.activeControl?.active)
      this.onStatus?.(status)
    } catch {
      if (this.stopped) return
      this.consecutiveErrors += 1
      if (this.consecutiveErrors >= this.maxStaleErrors) {
        this.active = false
        this.onStale?.()
      }
    } finally {
      if (!this.stopped) {
        const delay = computeNextPollDelay({
          active: this.active,
          consecutiveErrors: this.consecutiveErrors,
          idleMs: this.idleMs,
          activeMs: this.activeMs,
          maxBackoffMs: this.maxBackoffMs,
        })
        this.timer = this.setTimeoutImpl(() => {
          this.timer = undefined
          void this.poll()
        }, delay)
      }
    }
  }

  start() {
    if (!this.stopped) return
    this.stopped = false
    void this.poll()
  }

  stop() {
    this.stopped = true
    if (this.timer !== undefined) {
      this.clearTimeoutImpl(this.timer)
      this.timer = undefined
    }
  }
}

/**
 * 桌面控制主进程适配层：全局急停快捷键、无焦点置顶状态悬浮条、系统权限深链与受信任 IPC。
 * 通过依赖注入接收 Electron 能力，便于在纯 Node 环境下进行完整单元测试。
 */
export function createDesktopControl({
  BrowserWindow,
  globalShortcut,
  ipcMain,
  Notification,
  screen,
  shell,
  backendUrl,
  getWindow,
  showWindow,
  platform = process.platform,
  fetchImpl = globalThis.fetch,
  candidates = DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES,
  overlayHtmlPath = path.join(here, 'desktop-overlay.html'),
  overlayPreloadPath = path.join(here, 'desktop-overlay-preload.cjs'),
  idlePollMs = IDLE_POLL_INTERVAL_MS,
  activePollMs = ACTIVE_POLL_INTERVAL_MS,
  stoppedBannerMs = STOPPED_BANNER_DURATION_MS,
  errorBannerMs = ERROR_BANNER_DURATION_MS,
  now = () => Date.now(),
} = {}) {
  const overlayUrl = pathToFileURL(overlayHtmlPath).href
  const notifications = new Set()
  let overlayWindow = null
  let overlayLoaded = false
  let lastSentStateKey = ''
  let bannerTimer = null
  let inFlightEmergencyStop = null
  let stopped = false

  const shortcutHandle = registerEmergencyShortcut({
    globalShortcut,
    candidates,
    onTrigger: () => triggerEmergencyStop(),
  })

  const stateMachine = new DesktopOverlayStateMachine({
    shortcut: {
      accelerator: shortcutHandle.accelerator,
      registered: shortcutHandle.registered,
    },
    platform,
    stoppedBannerMs,
    errorBannerMs,
  })

  function clearBannerTimer() {
    if (bannerTimer) {
      clearTimeout(bannerTimer)
      bannerTimer = null
    }
  }

  function scheduleBannerExpiry(delayMs) {
    clearBannerTimer()
    if (stopped || delayMs <= 0) return
    bannerTimer = setTimeout(() => {
      bannerTimer = null
      if (stopped) return
      stateMachine.expireBanner(now())
      syncOverlay()
    }, delayMs)
  }

  function getWorkArea() {
    try {
      return screen?.getPrimaryDisplay?.()?.workArea
    } catch {
      return null
    }
  }

  function ensureOverlayWindow() {
    if (stopped || !BrowserWindow) return null
    if (overlayWindow && !overlayWindow.isDestroyed?.()) return overlayWindow
    const bounds = computeOverlayBounds(getWorkArea())
    overlayLoaded = false
    const win = new BrowserWindow({
      ...bounds,
      frame: false,
      transparent: true,
      alwaysOnTop: true,
      focusable: false,
      skipTaskbar: true,
      resizable: false,
      movable: false,
      minimizable: false,
      maximizable: false,
      fullscreenable: false,
      hasShadow: false,
      acceptFirstMouse: true,
      show: false,
      backgroundColor: '#00000000',
      webPreferences: {
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: true,
        preload: overlayPreloadPath,
      },
    })
    win.setAlwaysOnTop?.(true, platform === 'darwin' ? 'floating' : 'screen-saver')
    if (platform === 'darwin') {
      win.setVisibleOnAllWorkspaces?.(true, { visibleOnFullScreen: true })
    }
    win.webContents?.setWindowOpenHandler?.(() => ({ action: 'deny' }))
    win.webContents?.on?.('will-navigate', event => event.preventDefault())
    win.webContents?.on?.('did-finish-load', () => {
      if (overlayWindow !== win || win.isDestroyed?.()) return
      overlayLoaded = true
      const snapshot = stateMachine.snapshot()
      lastSentStateKey = JSON.stringify(snapshot)
      win.webContents.send('desktopControl:overlayState', snapshot)
      if (snapshot.visible) {
        revealOverlay(win)
      }
    })
    win.on?.('closed', () => {
      if (overlayWindow === win) {
        overlayWindow = null
        overlayLoaded = false
        lastSentStateKey = ''
      }
    })
    overlayWindow = win
    Promise.resolve(win.loadFile?.(overlayHtmlPath)).catch(() => {})
    return win
  }

  function revealOverlay(win) {
    if (!win || win.isDestroyed?.()) return
    const bounds = computeOverlayBounds(getWorkArea())
    win.setBounds?.(bounds)
    win.setAlwaysOnTop?.(true, platform === 'darwin' ? 'floating' : 'screen-saver')
    if (typeof win.showInactive === 'function') {
      win.showInactive()
    } else {
      win.show?.()
    }
  }

  function syncOverlay() {
    const snapshot = stateMachine.snapshot()
    const stateKey = JSON.stringify(snapshot)
    if (!snapshot.visible) {
      if (overlayWindow && !overlayWindow.isDestroyed?.()) {
        if (stateKey !== lastSentStateKey) {
          lastSentStateKey = stateKey
          overlayWindow.webContents?.send?.('desktopControl:overlayState', snapshot)
        }
        if (overlayWindow.isVisible?.() !== false) {
          overlayWindow.hide?.()
        }
      }
      return
    }
    const win = ensureOverlayWindow()
    if (!win || win.isDestroyed?.()) return
    if (overlayLoaded) {
      if (stateKey !== lastSentStateKey) {
        lastSentStateKey = stateKey
        win.webContents?.send?.('desktopControl:overlayState', snapshot)
      }
      if (!win.isVisible?.()) {
        revealOverlay(win)
      }
    }
  }

  function notifyStopped(stoppedRunIds) {
    if (!stoppedRunIds.length || !Notification || !Notification.isSupported?.()) return
    try {
      const notification = new Notification({
        title: '已紧急停止桌面控制',
        body: `已停止 ${stoppedRunIds.length} 个桌面操控任务`,
        silent: false,
      })
      notifications.add(notification)
      notification.on?.('click', () => showWindow?.())
      notification.on?.('close', () => notifications.delete(notification))
      notification.on?.('failed', () => notifications.delete(notification))
      notification.show?.()
    } catch {
      // 通知不可用时不阻断急停流程。
    }
  }

  async function triggerEmergencyStop() {
    if (inFlightEmergencyStop) return inFlightEmergencyStop
    const task = (async () => {
      clearBannerTimer()
      stateMachine.beginEmergencyStop()
      syncOverlay()

      const result = await requestEmergencyStop({ backendUrl, fetchImpl })
      const response = result.ok
        ? { ok: true, stoppedRunIds: result.stoppedRunIds }
        : { ok: false, stoppedRunIds: [], error: result.error }

      if (!stopped) {
        const snapshot = stateMachine.completeEmergencyStop(result, now())
        syncOverlay()
        if (snapshot.phase === 'stopped') {
          scheduleBannerExpiry(stoppedBannerMs)
        } else if (snapshot.phase === 'error') {
          scheduleBannerExpiry(errorBannerMs)
        }
        const mainWindow = getWindow?.()
        if (mainWindow && !mainWindow.isDestroyed?.()) {
          mainWindow.webContents?.send?.('desktopControl:emergencyStopped', response)
        }
        if (result.ok && result.stoppedRunIds.length > 0) {
          notifyStopped(result.stoppedRunIds)
        }
      }
      return response
    })()
    inFlightEmergencyStop = task
    try {
      return await task
    } finally {
      if (inFlightEmergencyStop === task) inFlightEmergencyStop = null
    }
  }

  const poller = new DesktopStatusPoller({
    read: () => fetchDesktopControlStatus({ backendUrl, fetchImpl }),
    onStatus: status => {
      const prevPhase = stateMachine.snapshot().phase
      const next = stateMachine.applyStatus(status, now())
      if (prevPhase !== next.phase && next.phase !== 'stopped' && next.phase !== 'error') {
        clearBannerTimer()
      }
      syncOverlay()
    },
    onStale: () => {
      if (stateMachine.snapshot().phase === 'active') {
        stateMachine.reset()
        syncOverlay()
      }
    },
    idleMs: idlePollMs,
    activeMs: activePollMs,
  })

  const mainChannels = [
    ['desktopControl:getShortcut', () => ({
      accelerator: shortcutHandle.accelerator,
      registered: shortcutHandle.registered,
    })],
    ['desktopControl:emergencyStop', () => triggerEmergencyStop()],
    ['desktopControl:openPermission', kind => openSystemPermission({
      kind,
      platform,
      openExternal: targetUrl => shell?.openExternal?.(targetUrl),
    })],
  ]

  const overlayChannels = [
    ['desktopControl:overlay:state', () => stateMachine.snapshot()],
    ['desktopControl:overlay:emergencyStop', () => triggerEmergencyStop()],
  ]

  if (ipcMain && typeof ipcMain.handle === 'function') {
    for (const [channel, handler] of mainChannels) {
      ipcMain.handle(channel, (event, arg) => {
        if (!isTrustedMainFrame(event, { getWindow, backendUrl })) {
          throw new Error('无效的桌面控制请求')
        }
        return handler(arg)
      })
    }
    for (const [channel, handler] of overlayChannels) {
      ipcMain.handle(channel, event => {
        if (!isTrustedOverlayFrame(event, { getOverlayWindow: () => overlayWindow, overlayUrl, platform })) {
          throw new Error('无效的桌面悬浮窗请求')
        }
        return handler()
      })
    }
  }

  poller.start()

  function destroyOverlay() {
    clearBannerTimer()
    if (overlayWindow && !overlayWindow.isDestroyed?.()) {
      overlayWindow.destroy?.()
    }
    overlayWindow = null
    overlayLoaded = false
    lastSentStateKey = ''
  }

  function stop() {
    if (stopped) return
    stopped = true
    poller.stop()
    shortcutHandle.unregister()
    stateMachine.reset()
    destroyOverlay()
    notifications.forEach(item => {
      try { item.close?.() } catch { /* 忽略退出期间关闭通知异常。 */ }
    })
    notifications.clear()
    if (ipcMain && typeof ipcMain.removeHandler === 'function') {
      for (const [channel] of [...mainChannels, ...overlayChannels]) {
        ipcMain.removeHandler(channel)
      }
    }
  }

  return {
    getShortcut: () => ({
      accelerator: shortcutHandle.accelerator,
      registered: shortcutHandle.registered,
    }),
    getOverlayState: () => stateMachine.snapshot(),
    triggerEmergencyStop,
    destroyOverlay,
    stop,
  }
}
