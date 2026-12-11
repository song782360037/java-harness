// 内置浏览器管理器：在主窗口内托管多个持久化 WebContentsView，处理 Bounds/遮挡显隐、
// 人机共享状态机、真实用户输入强行接管（before-input-event）、AI 主动交接（handoff）与 IPC 同步。

import { randomUUID } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { CdpDriver } from './cdp-driver.mjs'

export const BROWSER_PARTITION = 'persist:harness-browser'
export const DEFAULT_HOME_URL = 'about:blank'
const BLOCKED_SCHEMES = new Set(['chrome:', 'chrome-extension:', 'devtools:', 'javascript:', 'view-source:', 'vbscript:'])

/**
 * 校验并规范化导航目标地址：
 * - 允许 https://、http://（含本机其他端口开发服务）、file://（方便预览本地 HTML）以及 about:blank；
 * - 硬拦截浏览器内部协议与 Java Harness 自身后端端口，防止 AI 误操作工作台 API。
 */
export function normalizeBrowserUrl(rawUrl, { backendUrl = '' } = {}) {
  const trimmed = String(rawUrl ?? '').trim()
  if (!trimmed) throw new Error('网址不能为空')
  if (trimmed === 'about:blank') return 'about:blank'
  let candidate = trimmed
  // 支持用户输入 Windows 绝对路径或无协议域名（例如 localhost:5173、example.com）。
  if (/^[a-zA-Z]:[\\/]/.test(candidate)) {
    candidate = `file:///${candidate.replaceAll('\\', '/')}`
  } else if (/^(localhost|127\.0\.0\.1|\[::1\]|[a-zA-Z0-9-]+(\.[a-zA-Z0-9-]+)*)(:\d+)(\/.*)?$/i.test(candidate)) {
    const isLocal = /^(localhost|127\.0\.0\.1|\[::1\])/i.test(candidate)
    candidate = `${isLocal ? 'http://' : 'https://'}${candidate}`
  } else if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(candidate)) {
    const looksLikeHost = /^(localhost|127\.0\.0\.1|\[::1\]|[a-zA-Z0-9-]+(\.[a-zA-Z0-9-]+)+)(\/.*)?$/i.test(candidate)
    if (looksLikeHost) {
      const isLocal = /^(localhost|127\.0\.0\.1|\[::1\])/i.test(candidate)
      candidate = `${isLocal ? 'http://' : 'https://'}${candidate}`
    } else {
      candidate = `https://www.bing.com/search?q=${encodeURIComponent(candidate)}`
    }
  }
  let parsed
  try {
    parsed = new URL(candidate)
  } catch {
    throw new Error(`无效网址：${trimmed}`)
  }
  const scheme = parsed.protocol.toLowerCase()
  if (BLOCKED_SCHEMES.has(scheme)) {
    throw new Error(`不允许访问协议 ${scheme}`)
  }
  if (!['http:', 'https:', 'file:'].includes(scheme)) {
    throw new Error(`不支持的协议：${scheme}（仅允许 http / https / file）`)
  }
  if (backendUrl) {
    try {
      const selfOrigin = new URL(backendUrl).origin.toLowerCase()
      if ((scheme === 'http:' || scheme === 'https:') && parsed.origin.toLowerCase() === selfOrigin) {
        throw new Error('不允许在内置浏览器中导航到 Java Harness 自身后端地址')
      }
    } catch (error) {
      if (/不允许在内置浏览器中导航/.test(error.message)) throw error
    }
  }
  return parsed.toString()
}

function sanitizeBounds(bounds) {
  if (!bounds || typeof bounds !== 'object') return null
  const x = Math.round(Number(bounds.x))
  const y = Math.round(Number(bounds.y))
  const width = Math.round(Number(bounds.width))
  const height = Math.round(Number(bounds.height))
  if (![x, y, width, height].every(Number.isFinite)) return null
  return { x: Math.max(0, x), y: Math.max(0, y), width: Math.max(0, width), height: Math.max(0, height) }
}

function resolveBackendUrl(backendUrl, getBackendUrl) {
  if (typeof getBackendUrl === 'function') return getBackendUrl() || ''
  return backendUrl || ''
}

function isTrustedMainFrame(event, { getWindow, backendUrl, getBackendUrl }) {
  const win = getWindow?.()
  const resolvedUrl = resolveBackendUrl(backendUrl, getBackendUrl)
  if (!win || win.isDestroyed?.() || !resolvedUrl) return false
  if (event.sender !== win.webContents || event.senderFrame !== win.webContents.mainFrame) return false
  try {
    return new URL(event.senderFrame.url).origin === new URL(resolvedUrl).origin
  } catch {
    return false
  }
}

export function createBrowserManager({
  WebContentsView,
  session,
  nativeImage = null,
  ipcMain = null,
  shell = null,
  getWindow,
  backendUrl = '',
  getBackendUrl = null,
  downloadsDir = '',
  createDriver = (wc, deps) => new CdpDriver(wc, deps),
  now = () => Date.now(),
} = {}) {
  const currentBackendUrl = () => resolveBackendUrl(backendUrl, getBackendUrl)
  const tabs = new Map()
  const recentDownloads = []
  let activeTabId = ''
  let panelOpen = false
  let occluded = false
  let dragging = false
  let bounds = null
  let browserSession = null
  let downloadListenerAttached = false
  let disposed = false

  function getBrowserSession() {
    if (!browserSession && session?.fromPartition) {
      browserSession = session.fromPartition(BROWSER_PARTITION)
      if (!downloadListenerAttached && typeof browserSession.on === 'function') {
        downloadListenerAttached = true
        browserSession.on('will-download', (_event, item) => {
          if (!downloadsDir) return
          try {
            fs.mkdirSync(downloadsDir, { recursive: true })
            const base = path.basename(item.getFilename?.() || `download-${Date.now()}`)
            const target = path.join(downloadsDir, `${Date.now()}-${base}`)
            item.setSavePath?.(target)
            const entry = {
              id: randomUUID(),
              filename: base,
              savePath: target,
              url: item.getURL?.() || '',
              state: 'progressing',
              startedAt: new Date(now()).toISOString(),
            }
            recentDownloads.push(entry)
            if (recentDownloads.length > 30) recentDownloads.shift()
            item.once?.('done', (_doneEvent, state) => {
              entry.state = state || 'completed'
              emitState()
            })
            emitState()
          } catch {
            // 下载目录不可写时交由默认处理。
          }
        })
      }
    }
    return browserSession
  }

  function serializeTab(tab) {
    return {
      id: tab.id,
      title: tab.title || (tab.url && tab.url !== 'about:blank' ? tab.url : '新标签页'),
      url: tab.url || 'about:blank',
      loading: !!tab.loading,
      canGoBack: !!tab.canGoBack,
      canGoForward: !!tab.canGoForward,
      favicon: tab.favicon || '',
      openedBy: tab.openedBy,
      sessionId: tab.sessionId || '',
      controlState: tab.controlState,
      activeRunId: tab.activeRunId || '',
      activeAction: tab.activeAction || '',
      handoffId: tab.handoff?.id || '',
      handoffReason: tab.handoff?.reason || '',
    }
  }

  function snapshot() {
    const activeTab = tabs.get(activeTabId) || null
    const aiActiveTab = [...tabs.values()].find(t => t.controlState === 'AI_DRIVING' || t.controlState === 'WAITING_USER') || null
    return {
      available: true,
      panelOpen,
      occluded,
      dragging,
      activeTabId,
      tabs: [...tabs.values()].map(serializeTab),
      activeControl: aiActiveTab
        ? {
            active: true,
            tabId: aiActiveTab.id,
            state: aiActiveTab.controlState,
            runId: aiActiveTab.activeRunId || '',
            sessionId: aiActiveTab.sessionId || '',
            action: aiActiveTab.activeAction || '',
            handoffId: aiActiveTab.handoff?.id || '',
            handoffReason: aiActiveTab.handoff?.reason || '',
            url: aiActiveTab.url || '',
            title: aiActiveTab.title || '',
          }
        : {
            active: false,
            tabId: activeTab?.id || '',
            state: 'IDLE',
            runId: '',
            sessionId: '',
            action: '',
            handoffId: '',
            handoffReason: '',
            url: activeTab?.url || '',
            title: activeTab?.title || '',
          },
      recentDownloads: recentDownloads.slice(-10),
    }
  }

  function emitState() {
    if (disposed) return
    const win = getWindow?.()
    if (win && !win.isDestroyed?.()) {
      win.webContents?.send?.('browser:state', snapshot())
    }
  }

  function syncViews() {
    const win = getWindow?.()
    const contentView = win && !win.isDestroyed?.() ? win.contentView : null
    const canShow = !!(panelOpen && !occluded && !dragging && bounds && bounds.width >= 20 && bounds.height >= 20 && contentView)
    for (const tab of tabs.values()) {
      const isVisibleTarget = canShow && tab.id === activeTabId
      if (!tab.attachedToWindow && contentView) {
        try {
          contentView.addChildView(tab.view)
          tab.attachedToWindow = true
        } catch {
          // 窗口已销毁时跳过。
        }
      }
      if (isVisibleTarget) {
        tab.view.setBounds?.(bounds)
        tab.view.setVisible?.(true)
      } else {
        tab.view.setVisible?.(false)
      }
    }
  }

  function ensureWindowAttached() {
    const win = getWindow?.()
    if (!win || win.isDestroyed?.()) return
    for (const tab of tabs.values()) {
      if (!tab.attachedToWindow) {
        try {
          win.contentView?.addChildView?.(tab.view)
          tab.attachedToWindow = true
        } catch { /* ignore */ }
      }
    }
    syncViews()
  }

  function attachTabListeners(tab) {
    const wc = tab.view.webContents
    if (!wc) return
    const syncNavState = () => {
      tab.url = wc.getURL?.() || tab.url
      tab.title = wc.getTitle?.() || tab.title
      tab.canGoBack = Boolean(wc.navigationHistory?.canGoBack?.() ?? wc.canGoBack?.())
      tab.canGoForward = Boolean(wc.navigationHistory?.canGoForward?.() ?? wc.canGoForward?.())
      emitState()
    }
    wc.on?.('did-start-loading', () => { tab.loading = true; syncNavState() })
    wc.on?.('did-stop-loading', () => { tab.loading = false; syncNavState() })
    wc.on?.('did-navigate', (_e, url) => { tab.url = url || tab.url; syncNavState() })
    wc.on?.('did-navigate-in-page', (_e, url) => { tab.url = url || tab.url; syncNavState() })
    wc.on?.('page-title-updated', (_e, title) => { tab.title = title || ''; emitState() })
    wc.on?.('page-favicon-updated', (_e, favicons) => {
      if (Array.isArray(favicons) && favicons[0]) {
        tab.favicon = favicons[0]
        emitState()
      }
    })
    wc.on?.('will-navigate', (event, targetUrl) => {
      try {
        normalizeBrowserUrl(targetUrl, { backendUrl: currentBackendUrl() })
      } catch {
        event.preventDefault?.()
      }
    })
    // target="_blank" / window.open 统一收编为内置浏览器的新标签页，避免跳出系统浏览器。
    wc.setWindowOpenHandler?.(({ url }) => {
      try {
        const safeUrl = normalizeBrowserUrl(url, { backendUrl: currentBackendUrl() })
        void openTab({
          url: safeUrl,
          openedBy: tab.controlState === 'AI_DRIVING' ? 'ai' : 'user',
          sessionId: tab.sessionId,
          activate: tab.id === activeTabId,
        })
      } catch {
        // 被拦截的协议直接忽略。
      }
      return { action: 'deny' }
    })
    // 真实用户输入即时接管：当 AI 正在操控此标签页而人类点击/按键，立即中止 AI 写操作防止抢鼠标。
    wc.on?.('before-input-event', (_event, input) => {
      if (tab.controlState !== 'AI_DRIVING') return
      if (tab.cdp?.isDispatchingInput?.()) return
      const type = String(input?.type || '')
      if (type === 'mouseDown' || type === 'keyDown') {
        triggerUserTakeOver(tab.id)
      }
    })
  }

  async function openTab({ url = DEFAULT_HOME_URL, openedBy = 'user', sessionId = '', activate = true } = {}) {
    if (disposed) throw new Error('内置浏览器已关闭')
    if (typeof WebContentsView !== 'function') throw new Error('当前环境缺少 Electron WebContentsView')
    const normalized = normalizeBrowserUrl(url || DEFAULT_HOME_URL, { backendUrl: currentBackendUrl() })
    const id = `tab_${randomUUID().slice(0, 8)}`
    const view = new WebContentsView({
      webPreferences: {
        session: getBrowserSession(),
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: true,
        spellcheck: true,
      },
    })
    view.setVisible?.(false)
    const cdp = createDriver(view.webContents, { nativeImage, now })
    const tab = {
      id,
      view,
      cdp,
      title: normalized === 'about:blank' ? '新标签页' : normalized,
      url: normalized,
      loading: false,
      canGoBack: false,
      canGoForward: false,
      favicon: '',
      openedBy: openedBy === 'ai' ? 'ai' : 'user',
      sessionId: sessionId || '',
      controlState: 'IDLE',
      activeRunId: '',
      activeAction: '',
      activeAbort: null,
      handoff: null,
      attachedToWindow: false,
    }
    tabs.set(id, tab)
    attachTabListeners(tab)
    if (activate || !activeTabId) {
      activeTabId = id
    }
    syncViews()
    emitState()
    if (normalized !== 'about:blank') {
      await loadTabUrl(tab, normalized)
    } else {
      await view.webContents?.loadURL?.('about:blank')?.catch?.(() => {})
    }
    return serializeTab(tab)
  }

  async function loadTabUrl(tab, normalizedUrl, { signal, timeoutMs = 20_000 } = {}) {
    const wc = tab.view.webContents
    if (!wc) throw new Error('标签页 WebContents 不可用')
    tab.loading = true
    tab.url = normalizedUrl
    emitState()
    const loadPromise = wc.loadURL(normalizedUrl)
    await new Promise((resolve, reject) => {
      let settled = false
      const timer = setTimeout(() => {
        if (settled) return
        settled = true
        signal?.removeEventListener('abort', onAbort)
        resolve()
      }, timeoutMs)
      const onAbort = () => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        try { wc.stop?.() } catch { /* ignore */ }
        reject(signal?.reason instanceof Error ? signal.reason : new Error('导航已中止'))
      }
      signal?.addEventListener('abort', onAbort, { once: true })
      Promise.resolve(loadPromise).then(
        () => {
          if (settled) return
          settled = true
          clearTimeout(timer)
          signal?.removeEventListener('abort', onAbort)
          resolve()
        },
        error => {
          if (settled) return
          settled = true
          clearTimeout(timer)
          signal?.removeEventListener('abort', onAbort)
          // ERR_ABORTED(-3) 在快速重定向或 SPA 跳转时常见，不必直接报错。
          if (error?.code === 'ERR_ABORTED' || error?.errno === -3) resolve()
          else reject(error)
        },
      )
    })
    tab.loading = Boolean(wc.isLoading?.())
    tab.url = wc.getURL?.() || tab.url
    tab.title = wc.getTitle?.() || tab.title
    emitState()
  }

  function resolveTab(tabId, { allowFallback = true } = {}) {
    if (tabId && tabs.has(tabId)) return tabs.get(tabId)
    if (allowFallback && activeTabId && tabs.has(activeTabId)) return tabs.get(activeTabId)
    if (allowFallback && tabs.size > 0) return tabs.values().next().value
    return null
  }

  async function ensureTab({ tabId = '', sessionId = '', openedBy = 'ai', autoActivate = false } = {}) {
    let tab = resolveTab(tabId, { allowFallback: !tabId })
    if (!tab && sessionId) {
      tab = [...tabs.values()].find(t => t.sessionId === sessionId) || null
    }
    if (!tab) {
      const created = await openTab({ url: DEFAULT_HOME_URL, openedBy, sessionId, activate: autoActivate || !activeTabId })
      tab = tabs.get(created.id)
    }
    return tab
  }

  function focusTab(tabId) {
    if (!tabs.has(tabId)) throw new Error(`未找到标签页：${tabId}`)
    activeTabId = tabId
    syncViews()
    emitState()
    return serializeTab(tabs.get(tabId))
  }

  function closeTab(tabId, { actor = 'user' } = {}) {
    const tab = tabs.get(tabId)
    if (!tab) throw new Error(`未找到标签页：${tabId}`)
    if (actor === 'ai' && tab.openedBy === 'user') {
      throw new Error('不能关闭用户手动打开的标签页，仅允许关闭 AI 打开的标签页。')
    }
    abortTabControl(tab, '标签页已关闭')
    tab.cdp?.detach?.()
    const win = getWindow?.()
    if (tab.attachedToWindow && win && !win.isDestroyed?.()) {
      try { win.contentView?.removeChildView?.(tab.view) } catch { /* ignore */ }
    }
    try { tab.view.webContents?.close?.() } catch { /* ignore */ }
    tabs.delete(tabId)
    if (activeTabId === tabId) {
      const remaining = [...tabs.keys()]
      activeTabId = remaining[remaining.length - 1] || ''
    }
    syncViews()
    emitState()
    return { closed: tabId, activeTabId }
  }

  function abortTabControl(tab, reason, nextState = 'IDLE') {
    if (tab.activeAbort) {
      const err = new Error(reason)
      err.code = nextState === 'USER_TOOK_OVER' ? 'USER_TOOK_OVER' : 'ABORTED'
      try { tab.activeAbort.abort(err) } catch { /* ignore */ }
      tab.activeAbort = null
    }
    if (tab.handoff) {
      const h = tab.handoff
      tab.handoff = null
      h.resolve({ resumed: false, reason })
    }
    tab.controlState = nextState === 'USER_TOOK_OVER' ? 'USER_TOOK_OVER' : 'IDLE'
    tab.activeAction = ''
    tab.activeRunId = ''
  }

  function triggerUserTakeOver(tabId) {
    const tab = resolveTab(tabId)
    if (!tab) return { ok: false }
    if (tab.controlState === 'AI_DRIVING' || tab.controlState === 'WAITING_USER') {
      abortTabControl(tab, '用户已接管当前标签页，AI 操作已停止', 'USER_TOOK_OVER')
      emitState()
      // 稍后恢复为空闲显示，避免横幅常驻。
      setTimeout(() => {
        if (tabs.get(tab.id)?.controlState === 'USER_TOOK_OVER') {
          tab.controlState = 'IDLE'
          emitState()
        }
      }, 2500)
      return { ok: true, tabId: tab.id }
    }
    return { ok: true, tabId: tab.id }
  }

  function resolveHandoff(handoffId, { resumed = true, note = '' } = {}) {
    for (const tab of tabs.values()) {
      if (tab.handoff && (!handoffId || tab.handoff.id === handoffId || tab.id === handoffId)) {
        const h = tab.handoff
        tab.handoff = null
        tab.controlState = resumed ? 'AI_DRIVING' : 'IDLE'
        tab.activeAction = resumed ? '等待 AI 继续' : ''
        emitState()
        h.resolve({ resumed: !!resumed, note: String(note || '') })
        return { ok: true, tabId: tab.id, resumed: !!resumed }
      }
    }
    return { ok: false, message: '未找到等待中的人工接管请求' }
  }

  async function runWithAiControl(tab, { runId = '', action = '', signal } = {}, fn) {
    const controller = new AbortController()
    const onOuterAbort = () => {
      const err = signal?.reason instanceof Error ? signal.reason : new Error('任务已取消')
      err.code = 'ABORTED'
      controller.abort(err)
    }
    if (signal?.aborted) onOuterAbort()
    signal?.addEventListener('abort', onOuterAbort, { once: true })
    tab.controlState = 'AI_DRIVING'
    tab.activeRunId = runId || ''
    tab.activeAction = action || ''
    tab.activeAbort = controller
    emitState()
    try {
      return await fn(controller.signal, () => {
        if (tab.controlState === 'USER_TOOK_OVER') {
          const err = new Error('用户已接管当前标签页，AI 操作已停止')
          err.code = 'USER_TOOK_OVER'
          throw err
        }
      })
    } finally {
      signal?.removeEventListener('abort', onOuterAbort)
      if (tab.activeAbort === controller) {
        tab.activeAbort = null
      }
      if (tab.controlState === 'AI_DRIVING') {
        tab.controlState = 'IDLE'
        tab.activeAction = ''
        tab.activeRunId = ''
        emitState()
      }
    }
  }

  // ---- 面向 AI Bridge 的高级操作方法 ----

  async function rpc(method, params = {}, { signal } = {}) {
    if (method === 'state') return snapshot()

    if (method === 'tabs.list') {
      return { activeTabId, tabs: [...tabs.values()].map(serializeTab) }
    }

    if (method === 'tabs.open') {
      const autoShow = !panelOpen && tabs.size === 0
      const created = await openTab({
        url: params.url || DEFAULT_HOME_URL,
        openedBy: params.actor === 'user' ? 'user' : 'ai',
        sessionId: params.sessionId || '',
        activate: params.activate !== undefined ? !!params.activate : tabs.size === 0,
      })
      if (autoShow) {
        panelOpen = true
        syncViews()
        emitState()
      }
      return created
    }

    if (method === 'tabs.focus') {
      const tab = focusTab(params.tabId)
      if (params.openPanel) {
        panelOpen = true
        syncViews()
        emitState()
      }
      return tab
    }

    if (method === 'tabs.close') {
      return closeTab(params.tabId, { actor: params.actor === 'user' ? 'user' : 'ai' })
    }

    if (method === 'navigate') {
      const hadTabs = tabs.size > 0
      const tab = await ensureTab({
        tabId: params.tabId,
        sessionId: params.sessionId,
        openedBy: 'ai',
        autoActivate: !hadTabs,
      })
      if (!hadTabs && !panelOpen) {
        panelOpen = true
        syncViews()
      }
      const action = String(params.action || 'goto').toLowerCase()
      return await runWithAiControl(tab, { runId: params.runId, action: `导航：${params.url || action}`, signal }, async ctrlSignal => {
        const wc = tab.view.webContents
        if (action === 'goto') {
          const safeUrl = normalizeBrowserUrl(params.url, { backendUrl: currentBackendUrl() })
          await loadTabUrl(tab, safeUrl, { signal: ctrlSignal })
        } else if (action === 'back') {
          if (wc.navigationHistory?.canGoBack?.() ?? wc.canGoBack?.()) {
            wc.navigationHistory?.goBack ? wc.navigationHistory.goBack() : wc.goBack?.()
          }
        } else if (action === 'forward') {
          if (wc.navigationHistory?.canGoForward?.() ?? wc.canGoForward?.()) {
            wc.navigationHistory?.goForward ? wc.navigationHistory.goForward() : wc.goForward?.()
          }
        } else if (action === 'reload') {
          wc.reload?.()
        } else {
          throw new Error(`不支持的导航动作：${action}`)
        }
        await tab.cdp.ensureAttached()
        await tab.cdp.waitForSettled({ timeoutMs: 3500, signal: ctrlSignal }).catch(() => {})
        const snap = params.includeSnapshot !== false
          ? await tab.cdp.snapshot({ interactiveOnly: !!params.interactiveOnly, signal: ctrlSignal }).catch(() => null)
          : null
        return { tab: serializeTab(tab), snapshot: snap }
      })
    }

    if (method === 'snapshot') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai' })
      const data = await tab.cdp.snapshot({
        interactiveOnly: !!params.interactiveOnly,
        rootRef: params.rootRef || '',
        maxChars: params.maxChars,
        signal,
      })
      return { tab: serializeTab(tab), ...data }
    }

    if (method === 'screenshot') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai' })
      const data = await tab.cdp.screenshot({
        ref: params.ref || '',
        selector: params.selector || '',
        maxEdge: params.maxEdge,
        fullPage: !!params.fullPage,
        signal,
      })
      return { tab: serializeTab(tab), ...data }
    }

    if (method === 'act') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai' })
      const steps = Array.isArray(params.steps) ? params.steps : [params]
      const summary = steps.map(s => s?.action || '').filter(Boolean).join(' → ')
      return await runWithAiControl(tab, { runId: params.runId, action: summary || '页面交互', signal }, async (ctrlSignal, checkControl) => {
        const res = await tab.cdp.act(steps, {
          includeSnapshot: params.includeSnapshot !== false,
          interactiveOnly: !!params.interactiveOnly,
          signal: ctrlSignal,
          checkControl,
        })
        return { tab: serializeTab(tab), ...res }
      })
    }

    if (method === 'eval') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai' })
      const res = await tab.cdp.evalScript(params.expression, { timeoutMs: params.timeoutMs, signal })
      return { tab: serializeTab(tab), ...res }
    }

    if (method === 'consoleNetwork') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai' })
      await tab.cdp.ensureAttached()
      const res = tab.cdp.consoleAndNetwork({
        limit: params.limit,
        onlyErrors: !!params.onlyErrors,
        clear: !!params.clear,
      })
      return { tab: serializeTab(tab), ...res }
    }

    if (method === 'handoff.request') {
      const tab = await ensureTab({ tabId: params.tabId, sessionId: params.sessionId, openedBy: 'ai', autoActivate: true })
      const reason = String(params.reason || '请在内置浏览器中完成人工操作，然后点击「我已完成，交还 AI」。')
      const timeoutMs = Math.max(10_000, Math.min(600_000, Number(params.timeoutMs) || 300_000))
      const handoffId = `ho_${randomUUID().slice(0, 8)}`
      // 请求人工协助时主动展开右侧分屏并切到对应标签页。
      activeTabId = tab.id
      panelOpen = true
      syncViews()
      const outcome = await new Promise(resolve => {
        let settled = false
        const finish = value => {
          if (settled) return
          settled = true
          clearTimeout(timer)
          signal?.removeEventListener('abort', onAbort)
          if (tab.handoff?.id === handoffId) tab.handoff = null
          if (tab.controlState === 'WAITING_USER') {
            tab.controlState = 'IDLE'
            tab.activeAction = ''
            tab.activeRunId = ''
          }
          emitState()
          resolve(value)
        }
        const timer = setTimeout(() => finish({ resumed: false, reason: '等待人工操作超时' }), timeoutMs)
        const onAbort = () => finish({ resumed: false, reason: '任务已取消' })
        signal?.addEventListener('abort', onAbort, { once: true })
        tab.controlState = 'WAITING_USER'
        tab.activeRunId = params.runId || ''
        tab.activeAction = '等待人工协助'
        tab.handoff = { id: handoffId, reason, resolve: finish }
        emitState()
      })
      let snap = null
      if (outcome.resumed && !signal?.aborted) {
        try { snap = await tab.cdp.snapshot({ signal }) } catch { /* ignore */ }
      }
      return { tab: serializeTab(tab), handoffId, ...outcome, snapshot: snap }
    }

    if (method === 'handoff.resolve') {
      return resolveHandoff(params.handoffId, { resumed: params.resumed !== false, note: params.note })
    }

    if (method === 'interrupt') {
      return interrupt(params.runId || '')
    }

    if (method === 'clearData') {
      await clearBrowsingData()
      return { ok: true }
    }

    throw new Error(`未知的内置浏览器 RPC 方法：${method}`)
  }

  function interrupt(runId = '') {
    const affected = []
    for (const tab of tabs.values()) {
      if (tab.controlState === 'AI_DRIVING' || tab.controlState === 'WAITING_USER') {
        if (!runId || tab.activeRunId === runId) {
          affected.push({ tabId: tab.id, runId: tab.activeRunId })
          abortTabControl(tab, '内置浏览器操作已急停中断', 'IDLE')
        }
      }
    }
    if (affected.length) emitState()
    return { interrupted: affected.length, affected }
  }

  async function clearBrowsingData() {
    const sess = getBrowserSession()
    if (!sess) return
    await Promise.allSettled([
      sess.clearStorageData?.(),
      sess.clearCache?.(),
    ])
  }

  // ---- Electron 主窗口 IPC（Vue 浏览器面板直接调用） ----

  const ipcChannels = [
    ['browser:getState', () => snapshot()],
    ['browser:setPanelOpen', async open => {
      panelOpen = !!open
      if (panelOpen && tabs.size === 0) {
        await openTab({ url: DEFAULT_HOME_URL, openedBy: 'user', activate: true })
      }
      syncViews()
      emitState()
      return snapshot()
    }],
    ['browser:setBounds', nextBounds => {
      bounds = sanitizeBounds(nextBounds)
      syncViews()
      return { ok: true }
    }],
    ['browser:setOccluded', value => {
      const next = !!value
      if (occluded !== next) {
        occluded = next
        syncViews()
      }
      return { ok: true }
    }],
    ['browser:setDragging', async value => {
      const next = !!value
      let preview = ''
      if (next && !dragging) {
        const tab = resolveTab(activeTabId, { allowFallback: false })
        if (tab?.view?.webContents?.capturePage) {
          try {
            const img = await tab.view.webContents.capturePage()
            preview = img?.toDataURL?.() || ''
          } catch { /* ignore */ }
        }
      }
      dragging = next
      syncViews()
      return { ok: true, preview }
    }],
    ['browser:openTab', opts => openTab({ ...(opts || {}), openedBy: 'user', activate: true })],
    ['browser:focusTab', tabId => focusTab(tabId)],
    ['browser:closeTab', tabId => closeTab(tabId, { actor: 'user' })],
    ['browser:navigate', async ({ tabId, url }) => {
      const tab = resolveTab(tabId) || (await openTab({ url: DEFAULT_HOME_URL, openedBy: 'user', activate: true }).then(t => tabs.get(t.id)))
      const safeUrl = normalizeBrowserUrl(url, { backendUrl: currentBackendUrl() })
      await loadTabUrl(tab, safeUrl)
      return serializeTab(tab)
    }],
    ['browser:goBack', tabId => {
      const tab = resolveTab(tabId)
      const wc = tab?.view?.webContents
      if (wc && (wc.navigationHistory?.canGoBack?.() ?? wc.canGoBack?.())) {
        wc.navigationHistory?.goBack ? wc.navigationHistory.goBack() : wc.goBack?.()
      }
      return { ok: true }
    }],
    ['browser:goForward', tabId => {
      const tab = resolveTab(tabId)
      const wc = tab?.view?.webContents
      if (wc && (wc.navigationHistory?.canGoForward?.() ?? wc.canGoForward?.())) {
        wc.navigationHistory?.goForward ? wc.navigationHistory.goForward() : wc.goForward?.()
      }
      return { ok: true }
    }],
    ['browser:reload', tabId => {
      const tab = resolveTab(tabId)
      const wc = tab?.view?.webContents
      if (wc) {
        if (tab.loading) wc.stop?.()
        else wc.reload?.()
      }
      return { ok: true }
    }],
    ['browser:openDevTools', tabId => {
      const tab = resolveTab(tabId)
      const wc = tab?.view?.webContents
      if (wc) {
        if (wc.isDevToolsOpened?.()) wc.closeDevTools?.()
        else wc.openDevTools?.({ mode: 'detach' })
      }
      return { ok: true }
    }],
    ['browser:openExternal', tabId => {
      const tab = resolveTab(tabId)
      if (tab?.url && /^https?:\/\//i.test(tab.url)) {
        shell?.openExternal?.(tab.url)
      }
      return { ok: true }
    }],
    ['browser:takeOver', tabId => triggerUserTakeOver(tabId)],
    ['browser:resolveHandoff', ({ handoffId, resumed, note } = {}) => resolveHandoff(handoffId, { resumed, note })],
    ['browser:clearData', async () => { await clearBrowsingData(); return { ok: true } }],
  ]

  if (ipcMain && typeof ipcMain.handle === 'function') {
    for (const [channel, handler] of ipcChannels) {
      ipcMain.handle(channel, (event, arg) => {
        if (!isTrustedMainFrame(event, { getWindow, backendUrl, getBackendUrl })) {
          throw new Error('无效的内置浏览器请求')
        }
        return handler(arg)
      })
    }
  }

  function stop() {
    if (disposed) return
    disposed = true
    interrupt()
    for (const tabId of [...tabs.keys()]) {
      try { closeTab(tabId, { actor: 'user' }) } catch { /* ignore */ }
    }
    if (ipcMain && typeof ipcMain.removeHandler === 'function') {
      for (const [channel] of ipcChannels) {
        ipcMain.removeHandler(channel)
      }
    }
  }

  return {
    snapshot,
    rpc,
    openTab,
    focusTab,
    closeTab,
    interrupt,
    triggerUserTakeOver,
    resolveHandoff,
    ensureWindowAttached,
    clearBrowsingData,
    stop,
  }
}
