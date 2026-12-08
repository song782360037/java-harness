import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import {
  ACTIVE_POLL_INTERVAL_MS,
  DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES,
  DesktopOverlayStateMachine,
  DesktopStatusPoller,
  IDLE_POLL_INTERVAL_MS,
  MAX_ERROR_BACKOFF_MS,
  computeNextPollDelay,
  computeOverlayBounds,
  createDesktopControl,
  formatShortcutLabel,
  isTrustedMainFrame,
  isTrustedOverlayFrame,
  openSystemPermission,
  registerEmergencyShortcut,
  requestEmergencyStop,
  resolvePermissionDeepLink,
} from '../src/desktop-control.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const srcDir = path.join(here, '..', 'src')

test('default emergency shortcut candidates exclude Windows-reserved Ctrl+Shift+Esc', () => {
  assert.ok(DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES.length >= 3)
  for (const candidate of DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES) {
    assert.doesNotMatch(candidate, /Shift\+Esc(ape)?$/i)
  }
})

test('registerEmergencyShortcut picks first available candidate, survives throws, and unregisters cleanly once', async () => {
  const attempted = []
  const unregistered = []
  let callback = null
  const globalShortcut = {
    register(accelerator, fn) {
      attempted.push(accelerator)
      if (attempted.length === 1) return false
      if (attempted.length === 2) throw new Error('occupied')
      callback = fn
      return true
    },
    unregister(accelerator) {
      unregistered.push(accelerator)
    },
  }

  let triggered = 0
  const handle = registerEmergencyShortcut({
    globalShortcut,
    candidates: DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES,
    onTrigger: async () => {
      triggered += 1
      throw new Error('should not escape')
    },
  })

  assert.equal(handle.registered, true)
  assert.equal(handle.accelerator, DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES[2])
  assert.deepEqual(attempted, DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES)

  callback()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(triggered, 1)

  handle.unregister()
  handle.unregister()
  assert.deepEqual(unregistered, [DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES[2]])
})

test('registerEmergencyShortcut reports unregistered when all candidates fail or API unavailable', () => {
  const unavailable = registerEmergencyShortcut({ globalShortcut: null })
  assert.equal(unavailable.registered, false)
  assert.equal(unavailable.accelerator, '')

  const failed = registerEmergencyShortcut({
    globalShortcut: { register: () => false, unregister() {} },
    candidates: ['CommandOrControl+Shift+Backspace', 'CommandOrControl+Alt+Shift+K'],
  })
  assert.equal(failed.registered, false)
  assert.equal(failed.accelerator, '')
})

test('formatShortcutLabel formats platform-native labels for macOS and Windows/Linux', () => {
  assert.equal(formatShortcutLabel('CommandOrControl+Shift+Backspace', 'darwin'), '⌘⇧⌫')
  assert.equal(formatShortcutLabel('CommandOrControl+Alt+Shift+K', 'darwin'), '⌘⌥⇧K')
  assert.equal(formatShortcutLabel('CommandOrControl+Shift+F12', 'darwin'), '⌘⇧F12')
  assert.equal(formatShortcutLabel('CommandOrControl+Shift+Backspace', 'win32'), 'Ctrl+Shift+Backspace')
  assert.equal(formatShortcutLabel('CommandOrControl+Alt+Shift+K', 'linux'), 'Ctrl+Alt+Shift+K')
  assert.equal(formatShortcutLabel('', 'win32'), '')
})

test('permission deep link resolver handles macOS, Windows, Linux, failures, and rejects invalid kinds', async () => {
  const openedUrls = []
  const openExternal = async url => { openedUrls.push(url) }

  const macAcc = await openSystemPermission({ kind: 'accessibility', platform: 'darwin', openExternal })
  assert.deepEqual(macAcc, { opened: true, message: '已打开 macOS 系统隐私设置' })
  assert.equal(openedUrls[0], 'x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility')

  const macScreen = await openSystemPermission({ kind: 'screen-recording', platform: 'darwin', openExternal })
  assert.deepEqual(macScreen, { opened: true, message: '已打开 macOS 系统隐私设置' })
  assert.equal(openedUrls[1], 'x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture')

  const macFailed = await openSystemPermission({
    kind: 'accessibility',
    platform: 'darwin',
    openExternal: async () => { throw new Error('denied') },
  })
  assert.equal(macFailed.opened, false)
  assert.ok(macFailed.message.includes('macOS'))

  const winRes = await openSystemPermission({ kind: 'accessibility', platform: 'win32', openExternal })
  assert.equal(winRes.opened, false)
  assert.ok(winRes.message.includes('Windows'))
  assert.equal(openedUrls.length, 2)

  const linuxRes = await openSystemPermission({ kind: 'screen-recording', platform: 'linux', openExternal })
  assert.equal(linuxRes.opened, false)
  assert.ok(linuxRes.message.includes('X11/XWayland'))
  assert.ok(linuxRes.message.includes('at-spi2-core'))

  assert.throws(() => resolvePermissionDeepLink('https://evil.example', 'darwin'))
  assert.throws(() => resolvePermissionDeepLink('camera', 'darwin'))
  assert.throws(() => resolvePermissionDeepLink(null, 'win32'))
})

test('isTrustedMainFrame and isTrustedOverlayFrame strictly validate sender, mainFrame, and origin/path', () => {
  const mainFrame = { url: 'http://127.0.0.1:45678/sessions/1' }
  const subFrame = { url: 'http://127.0.0.1:45678/embed' }
  const webContents = { mainFrame }
  const mainWindow = { webContents, isDestroyed: () => false }

  assert.equal(
    isTrustedMainFrame({ sender: webContents, senderFrame: mainFrame }, { getWindow: () => mainWindow, backendUrl: 'http://127.0.0.1:45678' }),
    true,
  )
  assert.equal(
    isTrustedMainFrame({ sender: webContents, senderFrame: subFrame }, { getWindow: () => mainWindow, backendUrl: 'http://127.0.0.1:45678' }),
    false,
  )
  assert.equal(
    isTrustedMainFrame(
      { sender: webContents, senderFrame: { url: 'https://evil.example/' } },
      { getWindow: () => ({ webContents: { mainFrame: { url: 'https://evil.example/' } }, isDestroyed: () => false }), backendUrl: 'http://127.0.0.1:45678' },
    ),
    false,
  )
  assert.equal(
    isTrustedMainFrame({ sender: webContents, senderFrame: mainFrame }, { getWindow: () => ({ ...mainWindow, isDestroyed: () => true }), backendUrl: 'http://127.0.0.1:45678' }),
    false,
  )

  const overlayUrl = 'file:///E:/projects/java-harness/harness-desktop/src/desktop-overlay.html'
  const winLowerFrame = { url: 'file:///e:/projects/java-harness/harness-desktop/src/desktop-overlay.html' }
  const overlayWebContents = { mainFrame: winLowerFrame }
  const overlayWindow = { webContents: overlayWebContents, isDestroyed: () => false }

  assert.equal(
    isTrustedOverlayFrame(
      { sender: overlayWebContents, senderFrame: winLowerFrame },
      { getOverlayWindow: () => overlayWindow, overlayUrl, platform: 'win32' },
    ),
    true,
  )
  assert.equal(
    isTrustedOverlayFrame(
      { sender: overlayWebContents, senderFrame: winLowerFrame },
      { getOverlayWindow: () => overlayWindow, overlayUrl, platform: 'linux' },
    ),
    false,
  )
  const otherFileFrame = { url: 'file:///E:/projects/java-harness/harness-desktop/src/loading.html' }
  assert.equal(
    isTrustedOverlayFrame(
      { sender: { mainFrame: otherFileFrame }, senderFrame: otherFileFrame },
      { getOverlayWindow: () => ({ webContents: { mainFrame: otherFileFrame }, isDestroyed: () => false }), overlayUrl, platform: 'win32' },
    ),
    false,
  )
})

test('requestEmergencyStop handles success, HTTP errors, timeout, and missing backendUrl without throwing', async () => {
  const missing = await requestEmergencyStop({ backendUrl: '' })
  assert.equal(missing.ok, false)
  assert.deepEqual(missing.stoppedRunIds, [])
  assert.ok(missing.error)

  const calls = []
  const okRes = await requestEmergencyStop({
    backendUrl: 'http://127.0.0.1:8080/',
    fetchImpl: async (url, init) => {
      calls.push({ url, init })
      return {
        ok: true,
        status: 200,
        json: async () => ({ stoppedRunIds: ['run-1', '', 123, 'run-2'], driverInterrupted: true }),
      }
    },
  })
  assert.equal(calls[0].url, 'http://127.0.0.1:8080/api/desktop-control/emergency-stop')
  assert.equal(calls[0].init.method, 'POST')
  assert.deepEqual(okRes, { ok: true, stoppedRunIds: ['run-1', 'run-2'], driverInterrupted: true })

  const httpErr = await requestEmergencyStop({
    backendUrl: 'http://127.0.0.1:8080',
    fetchImpl: async () => ({
      ok: false,
      status: 503,
      json: async () => ({ message: '驱动正在重启' }),
    }),
  })
  assert.equal(httpErr.ok, false)
  assert.equal(httpErr.error, '驱动正在重启')

  const timeoutErr = await requestEmergencyStop({
    backendUrl: 'http://127.0.0.1:8080',
    fetchImpl: async () => {
      const err = new Error('timed out')
      err.name = 'TimeoutError'
      throw err
    },
  })
  assert.equal(timeoutErr.ok, false)
  assert.ok(timeoutErr.error.includes('超时'))
})

test('DesktopOverlayStateMachine tracks active control, fallback label, emergency stop, stale poll suppression, and expiry', () => {
  const sm = new DesktopOverlayStateMachine({
    shortcut: { accelerator: 'CommandOrControl+Shift+Backspace', registered: true },
    platform: 'win32',
    stoppedBannerMs: 2000,
    errorBannerMs: 3000,
  })

  assert.equal(sm.snapshot().visible, false)
  assert.equal(sm.snapshot().phase, 'hidden')

  const activeDefault = sm.applyStatus({ activeControl: { active: true, runId: 'run-1', targetApp: '' } }, 1000)
  assert.equal(activeDefault.visible, true)
  assert.equal(activeDefault.phase, 'active')
  assert.equal(activeDefault.message, 'AI 正在操控 本机桌面')
  assert.equal(activeDefault.shortcutLabel, 'Ctrl+Shift+Backspace')

  const activeApp = sm.applyStatus({
    activeControl: { active: true, runId: 'run-1', targetApp: 'Visual Studio Code', targetWindowTitle: 'README.md' },
  }, 1100)
  assert.equal(activeApp.message, 'AI 正在操控 Visual Studio Code')
  assert.equal(activeApp.targetWindowTitle, 'README.md')

  // 急停进行中忽略在途轮询。
  const stopping = sm.beginEmergencyStop()
  assert.equal(stopping.phase, 'stopping')
  assert.equal(stopping.message, '正在急停…')
  assert.equal(sm.applyStatus({ activeControl: { active: true, runId: 'run-1', targetApp: 'Visual Studio Code' } }, 1200).phase, 'stopping')

  // 急停完成后显示“已急停”，并忽略同一个旧 runId 的延迟活跃状态。
  const stopped = sm.completeEmergencyStop({ ok: true, stoppedRunIds: ['run-1'], driverInterrupted: true }, 1300)
  assert.equal(stopped.visible, true)
  assert.equal(stopped.phase, 'stopped')
  assert.equal(stopped.message, '已急停')
  assert.equal(stopped.stoppedCount, 1)
  assert.equal(sm.applyStatus({ activeControl: { active: true, runId: 'run-1', targetApp: 'Visual Studio Code' } }, 1800).phase, 'stopped')

  // 若在提示期内有全新 runId 启动，应立即切回操控态。
  const newRun = sm.applyStatus({ activeControl: { active: true, runId: 'run-2', targetApp: '记事本' } }, 1900)
  assert.equal(newRun.phase, 'active')
  assert.equal(newRun.message, 'AI 正在操控 记事本')

  // 停止完成后到期自动隐藏。
  sm.beginEmergencyStop()
  sm.completeEmergencyStop({ ok: true, stoppedRunIds: ['run-2'], driverInterrupted: true }, 2000)
  assert.equal(sm.expireBanner(3999).phase, 'stopped')
  const hidden = sm.expireBanner(4000)
  assert.equal(hidden.visible, false)
  assert.equal(hidden.phase, 'hidden')

  // 空闲时触发无任务急停不应无故弹出悬浮条。
  sm.beginEmergencyStop()
  const stillHidden = sm.completeEmergencyStop({ ok: true, stoppedRunIds: [], driverInterrupted: false }, 5000)
  assert.equal(stillHidden.visible, false)
  assert.equal(stillHidden.phase, 'hidden')
})

test('computeNextPollDelay and DesktopStatusPoller switch cadence, back off on errors, clear stale state, and stop cleanly', async () => {
  assert.equal(computeNextPollDelay({ active: false, consecutiveErrors: 0 }), IDLE_POLL_INTERVAL_MS)
  assert.equal(computeNextPollDelay({ active: true, consecutiveErrors: 0 }), ACTIVE_POLL_INTERVAL_MS)
  assert.equal(computeNextPollDelay({ active: false, consecutiveErrors: 1 }), 3000)
  assert.equal(computeNextPollDelay({ active: false, consecutiveErrors: 2 }), 6000)
  assert.equal(computeNextPollDelay({ active: false, consecutiveErrors: 3 }), 12000)
  assert.equal(computeNextPollDelay({ active: false, consecutiveErrors: 10 }), MAX_ERROR_BACKOFF_MS)

  const scheduled = []
  const statuses = []
  let staleCount = 0
  let mode = 'active'
  const poller = new DesktopStatusPoller({
    read: async () => {
      if (mode === 'error') throw new Error('offline')
      return { activeControl: { active: mode === 'active', runId: 'r1', targetApp: 'Calc' } }
    },
    onStatus: status => statuses.push(status),
    onStale: () => { staleCount += 1 },
    setTimeoutImpl: (fn, delay) => {
      const handle = { fn, delay, cancelled: false }
      scheduled.push(handle)
      return handle
    },
    clearTimeoutImpl: handle => { handle.cancelled = true },
  })

  poller.start()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(statuses.length, 1)
  assert.equal(scheduled[0].delay, ACTIVE_POLL_INTERVAL_MS)

  // 连续失败 3 次触发退避并清理过期活跃态。
  mode = 'error'
  await poller.poll()
  assert.equal(staleCount, 0)
  assert.equal(scheduled.at(-1).delay, 1500)
  await poller.poll()
  assert.equal(staleCount, 0)
  assert.equal(scheduled.at(-1).delay, 3000)
  await poller.poll()
  assert.equal(staleCount, 1)
  assert.equal(scheduled.at(-1).delay, 12000)

  // 恢复空闲状态立即重置退避间隔。
  mode = 'idle'
  await poller.poll()
  assert.equal(scheduled.at(-1).delay, IDLE_POLL_INTERVAL_MS)

  poller.stop()
  assert.equal(scheduled.at(-1).cancelled, true)
})

test('computeOverlayBounds centers horizontally near top of display workArea and clamps on small screens', () => {
  assert.deepEqual(
    computeOverlayBounds({ x: 0, y: 24, width: 1920, height: 1056 }, { width: 560, height: 68 }),
    { x: 680, y: 38, width: 560, height: 68 },
  )
  assert.deepEqual(
    computeOverlayBounds({ x: 100, y: 0, width: 400, height: 600 }, { width: 560, height: 68 }),
    { x: 112, y: 14, width: 376, height: 68 },
  )
})

test('createDesktopControl wires trusted IPC, non-focusable overlay lifecycle, deduplicated emergency stop, notifications, and cleanup', async () => {
  const overlayHtmlPath = path.join(srcDir, 'desktop-overlay.html')
  const overlayUrl = pathToFileURL(overlayHtmlPath).href
  const ipcHandlers = new Map()
  const removedHandlers = []
  const ipcMain = {
    handle(channel, fn) { ipcHandlers.set(channel, fn) },
    removeHandler(channel) { removedHandlers.push(channel); ipcHandlers.delete(channel) },
  }

  let registeredShortcut = null
  let shortcutCallback = null
  const unregisteredShortcuts = []
  const globalShortcut = {
    register(accel, cb) {
      registeredShortcut = accel
      shortcutCallback = cb
      return true
    },
    unregister(accel) { unregisteredShortcuts.push(accel) },
  }

  const mainSent = []
  const mainFrame = { url: 'http://127.0.0.1:9999/' }
  const mainWebContents = { mainFrame, send: (ch, payload) => mainSent.push({ ch, payload }) }
  const mainWindow = { webContents: mainWebContents, isDestroyed: () => false }

  const overlayInstances = []
  class FakeBrowserWindow {
    constructor(options) {
      this.options = options
      this.visible = false
      this.destroyed = false
      this.alwaysOnTopCalls = []
      this.showInactiveCalls = 0
      this.focusCalls = 0
      this.hideCalls = 0
      this.boundsHistory = []
      this.sent = []
      this.events = new Map()
      this.webEvents = new Map()
      this.webContents = {
        mainFrame: { url: overlayUrl },
        send: (ch, payload) => this.sent.push({ ch, payload }),
        on: (name, fn) => this.webEvents.set(name, fn),
        setWindowOpenHandler: fn => { this.windowOpenHandler = fn },
      }
      overlayInstances.push(this)
    }
    setAlwaysOnTop(flag, level) { this.alwaysOnTopCalls.push({ flag, level }) }
    setVisibleOnAllWorkspaces() {}
    setBounds(b) { this.boundsHistory.push(b) }
    isVisible() { return this.visible }
    isDestroyed() { return this.destroyed }
    showInactive() { this.visible = true; this.showInactiveCalls += 1 }
    show() { this.visible = true }
    focus() { this.focusCalls += 1 }
    hide() { this.visible = false; this.hideCalls += 1 }
    destroy() { this.destroyed = true; this.visible = false }
    on(name, fn) { this.events.set(name, fn) }
    async loadFile(file) {
      this.loadedFile = file
      this.webEvents.get('did-finish-load')?.()
    }
  }

  const notifications = []
  class FakeNotification {
    static isSupported() { return true }
    constructor(opts) {
      this.opts = opts
      this.closed = false
      this.shown = false
      notifications.push(this)
    }
    on() {}
    show() { this.shown = true }
    close() { this.closed = true }
  }

  let statusPayload = { activeControl: { active: true, runId: 'run-42', targetApp: 'Notepad', targetWindowTitle: 'notes.txt' } }
  let emergencyPostCount = 0
  let resolveEmergencyPost = null
  const fetchImpl = async (url, init) => {
    if (url.endsWith('/api/desktop-control/status')) {
      return { ok: true, status: 200, json: async () => statusPayload }
    }
    if (url.endsWith('/api/desktop-control/emergency-stop') && init?.method === 'POST') {
      emergencyPostCount += 1
      return new Promise(resolve => {
        resolveEmergencyPost = () => resolve({
          ok: true,
          status: 200,
          json: async () => ({ stoppedRunIds: ['run-42'], driverInterrupted: true }),
        })
      })
    }
    throw new Error(`unexpected url ${url}`)
  }

  const openedExternal = []
  const controller = createDesktopControl({
    BrowserWindow: FakeBrowserWindow,
    globalShortcut,
    ipcMain,
    Notification: FakeNotification,
    screen: { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 1600, height: 900 } }) },
    shell: { openExternal: async url => { openedExternal.push(url) } },
    backendUrl: 'http://127.0.0.1:9999',
    getWindow: () => mainWindow,
    showWindow() {},
    platform: 'darwin',
    fetchImpl,
    overlayHtmlPath,
    idlePollMs: 60_000,
    activePollMs: 60_000,
    stoppedBannerMs: 60_000,
  })

  // 等待首次轮询完成并触发悬浮窗创建。
  await new Promise(resolve => setImmediate(resolve))
  await new Promise(resolve => setImmediate(resolve))

  assert.equal(registeredShortcut, DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES[0])
  assert.equal(overlayInstances.length, 1)
  const overlay = overlayInstances[0]
  assert.equal(overlay.options.frame, false)
  assert.equal(overlay.options.transparent, true)
  assert.equal(overlay.options.alwaysOnTop, true)
  assert.equal(overlay.options.focusable, false)
  assert.equal(overlay.options.skipTaskbar, true)
  assert.equal(overlay.options.resizable, false)
  assert.equal(overlay.options.webPreferences.contextIsolation, true)
  assert.equal(overlay.options.webPreferences.nodeIntegration, false)
  assert.equal(overlay.options.webPreferences.sandbox, true)
  assert.equal(overlay.showInactiveCalls, 1)
  assert.equal(overlay.focusCalls, 0)
  assert.equal(overlay.visible, true)
  assert.equal(overlay.sent.at(-1).payload.message, 'AI 正在操控 Notepad')
  assert.equal(overlay.sent.at(-1).payload.shortcutLabel, '⌘⇧⌫')

  // 受信任的主窗口 IPC 调用通过，非信任源被拒绝。
  const trustedMainEvent = { sender: mainWebContents, senderFrame: mainFrame }
  const untrustedEvent = { sender: mainWebContents, senderFrame: { url: 'https://untrusted.example/' } }

  assert.deepEqual(
    ipcHandlers.get('desktopControl:getShortcut')(trustedMainEvent),
    { accelerator: DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES[0], registered: true },
  )
  assert.throws(() => ipcHandlers.get('desktopControl:getShortcut')(untrustedEvent))
  assert.throws(() => ipcHandlers.get('desktopControl:overlay:emergencyStop')(trustedMainEvent))

  const permResult = await ipcHandlers.get('desktopControl:openPermission')(trustedMainEvent, 'screen-recording')
  assert.deepEqual(permResult, { opened: true, message: '已打开 macOS 系统隐私设置' })
  assert.equal(openedExternal[0], 'x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture')
  await assert.rejects(() => ipcHandlers.get('desktopControl:openPermission')(trustedMainEvent, 'https://evil.example'))

  // 并发触发悬浮窗急停按钮 + 全局快捷键：只发送一次 POST 急停请求。
  const trustedOverlayEvent = { sender: overlay.webContents, senderFrame: overlay.webContents.mainFrame }
  const stopP1 = ipcHandlers.get('desktopControl:overlay:emergencyStop')(trustedOverlayEvent)
  shortcutCallback()
  assert.equal(emergencyPostCount, 1)
  assert.equal(controller.getOverlayState().phase, 'stopping')

  resolveEmergencyPost()
  const stopRes = await stopP1
  assert.deepEqual(stopRes, { ok: true, stoppedRunIds: ['run-42'] })
  assert.equal(controller.getOverlayState().phase, 'stopped')
  assert.equal(controller.getOverlayState().message, '已急停')
  assert.deepEqual(mainSent.at(-1), { ch: 'desktopControl:emergencyStopped', payload: { ok: true, stoppedRunIds: ['run-42'] } })
  assert.equal(notifications.length, 1)
  assert.equal(notifications[0].shown, true)
  assert.ok(notifications[0].opts.body.includes('1'))

  // 主窗口 IPC 触发急停且后端返回失败时，不抛未捕获异常并返回结构化错误。
  const failController = createDesktopControl({
    BrowserWindow: FakeBrowserWindow,
    globalShortcut: { register: () => false, unregister() {} },
    ipcMain: { handle(ch, fn) { ipcHandlers.set(`fail:${ch}`, fn) }, removeHandler() {} },
    Notification: FakeNotification,
    screen: { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 1280, height: 720 } }) },
    shell: { openExternal: async () => {} },
    backendUrl: 'http://127.0.0.1:9999',
    getWindow: () => mainWindow,
    showWindow() {},
    platform: 'win32',
    fetchImpl: async url => {
      if (url.endsWith('/status')) return { ok: true, status: 200, json: async () => ({ activeControl: { active: false } }) }
      return { ok: false, status: 500, json: async () => ({ message: '后端繁忙' }) }
    },
    overlayHtmlPath,
    idlePollMs: 60_000,
    activePollMs: 60_000,
  })
  const failStop = await ipcHandlers.get('fail:desktopControl:emergencyStop')(trustedMainEvent)
  assert.deepEqual(failStop, { ok: false, stoppedRunIds: [], error: '后端繁忙' })
  failController.stop()

  // stop() 清理快捷键、悬浮窗、通知与 IPC 处理器。
  controller.stop()
  assert.deepEqual(unregisteredShortcuts, [DEFAULT_EMERGENCY_SHORTCUT_CANDIDATES[0]])
  assert.equal(overlay.destroyed, true)
  assert.equal(notifications[0].closed, true)
  assert.equal(removedHandlers.length, 5)
})

test('createDesktopControl hides overlay automatically when activeControl becomes false', async () => {
  const overlayHtmlPath = path.join(srcDir, 'desktop-overlay.html')
  const overlayUrl = pathToFileURL(overlayHtmlPath).href
  const overlayInstances = []
  class MinimalWindow {
    constructor() {
      this.visible = false
      this.destroyed = false
      this.hideCalls = 0
      this.webEvents = new Map()
      this.webContents = {
        mainFrame: { url: overlayUrl },
        send() {},
        on: (n, fn) => this.webEvents.set(n, fn),
        setWindowOpenHandler() {},
      }
      overlayInstances.push(this)
    }
    setAlwaysOnTop() {}
    setVisibleOnAllWorkspaces() {}
    setBounds() {}
    isVisible() { return this.visible }
    isDestroyed() { return this.destroyed }
    showInactive() { this.visible = true }
    hide() { this.visible = false; this.hideCalls += 1 }
    destroy() { this.destroyed = true; this.visible = false }
    on() {}
    async loadFile() { this.webEvents.get('did-finish-load')?.() }
  }

  let pollCount = 0
  const controller = createDesktopControl({
    BrowserWindow: MinimalWindow,
    globalShortcut: { register: () => true, unregister() {} },
    ipcMain: { handle() {}, removeHandler() {} },
    Notification: { isSupported: () => false },
    screen: { getPrimaryDisplay: () => ({ workArea: { x: 0, y: 0, width: 1280, height: 720 } }) },
    shell: { openExternal: async () => {} },
    backendUrl: 'http://127.0.0.1:9999',
    getWindow: () => null,
    platform: 'win32',
    fetchImpl: async () => {
      pollCount += 1
      return {
        ok: true,
        status: 200,
        json: async () => ({
          activeControl: pollCount === 1
            ? { active: true, runId: 'r-1', targetApp: 'Excel' }
            : { active: false },
        }),
      }
    },
    overlayHtmlPath,
    idlePollMs: 1000,
    activePollMs: 15,
  })

  await new Promise(resolve => setTimeout(resolve, 60))
  assert.equal(overlayInstances.length, 1)
  assert.equal(overlayInstances[0].visible, false)
  assert.ok(overlayInstances[0].hideCalls >= 1)
  assert.equal(controller.getOverlayState().visible, false)
  controller.stop()
})

test('desktop-overlay renderer assets enforce CSP and never use innerHTML', () => {
  const html = fs.readFileSync(path.join(srcDir, 'desktop-overlay.html'), 'utf8')
  const js = fs.readFileSync(path.join(srcDir, 'desktop-overlay.js'), 'utf8')
  const preload = fs.readFileSync(path.join(srcDir, 'desktop-overlay-preload.cjs'), 'utf8')

  assert.match(html, /Content-Security-Policy/)
  assert.match(html, /script-src 'self'/)
  assert.doesNotMatch(js, /innerHTML|outerHTML|insertAdjacentHTML/)
  assert.match(js, /textContent/)
  assert.match(preload, /contextBridge\.exposeInMainWorld\('harnessDesktopOverlay'/)
})
