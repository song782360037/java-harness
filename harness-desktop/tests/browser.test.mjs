import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import test from 'node:test'
import { createBrowserManager, normalizeBrowserUrl } from '../src/browser/browser-manager.mjs'
import { CdpDriver, parseKeyChord } from '../src/browser/cdp-driver.mjs'
import { startBrowserBridgeServer } from '../src/browser/bridge-server.mjs'

function createFakeEnv() {
  const sentMessages = []
  const ipcHandlers = new Map()
  const childViews = []

  const mainWebContents = {
    mainFrame: { url: 'http://127.0.0.1:18080/' },
    send(channel, payload) {
      sentMessages.push({ channel, payload })
    },
  }
  const mainWindow = {
    webContents: mainWebContents,
    isDestroyed: () => false,
    contentView: {
      addChildView(view) { childViews.push(view) },
      removeChildView(view) {
        const idx = childViews.indexOf(view)
        if (idx >= 0) childViews.splice(idx, 1)
      },
    },
  }

  class FakeWebContents extends EventEmitter {
    constructor() {
      super()
      this._url = 'about:blank'
      this._title = ''
      this._loading = false
      this.debugger = new EventEmitter()
      this.debugger._attached = false
      this.debugger.isAttached = () => this.debugger._attached
      this.debugger.attach = () => { this.debugger._attached = true }
      this.debugger.detach = () => { this.debugger._attached = false }
      this.debugger.sendCommand = async (method, params) => {
        if (method === 'Page.getFrameTree') return { frameTree: { frame: { id: 'main-frame' } } }
        if (method === 'Page.createIsolatedWorld') return { executionContextId: 42 }
        if (method === 'Runtime.evaluate') {
          if (String(params.expression || '').includes('__harnessBrowserRefStore')) {
            return {
              result: {
                value: {
                  snapshotId: 'snap_1',
                  url: this._url,
                  title: this._title,
                  viewport: { width: 800, height: 600 },
                  scroll: { x: 0, y: 0, maxY: 0 },
                  interactiveCount: 1,
                  truncated: false,
                  tree: '@e1 [button] "Submit"',
                },
              },
            }
          }
          return { result: { value: { ok: true, x: 100, y: 120, rect: { x: 80, y: 100, width: 40, height: 40 } } } }
        }
        if (method === 'Page.captureScreenshot') {
          return { data: Buffer.from('fake-png').toString('base64') }
        }
        return {}
      }
      this.navigationHistory = {
        canGoBack: () => false,
        canGoForward: () => false,
        goBack: () => {},
        goForward: () => {},
      }
    }

    async loadURL(url) {
      this._url = url
      this._title = `Title of ${url}`
      this.emit('did-navigate', {}, url)
    }

    getURL() { return this._url }
    getTitle() { return this._title }
    isLoading() { return this._loading }
    isDestroyed() { return false }
    setWindowOpenHandler(fn) { this._windowOpenHandler = fn }
    stop() { this._loading = false }
    reload() {}
    close() {}
    async capturePage() { return { toDataURL: () => 'data:image/png;base64,ZmFrZQ==' } }
  }

  class FakeWebContentsView {
    constructor() {
      this.webContents = new FakeWebContents()
      this.visible = false
      this.bounds = null
    }
    setVisible(v) { this.visible = !!v }
    setBounds(b) { this.bounds = b }
  }

  const fakeSession = {
    cleared: false,
    fromPartition() {
      return {
        on() {},
        async clearStorageData() { fakeSession.cleared = true },
        async clearCache() {},
      }
    },
  }

  const ipcMain = {
    handle(channel, fn) { ipcHandlers.set(channel, fn) },
    removeHandler(channel) { ipcHandlers.delete(channel) },
  }

  const trustedEvent = { sender: mainWebContents, senderFrame: mainWebContents.mainFrame }

  return {
    mainWindow,
    FakeWebContentsView,
    fakeSession,
    ipcMain,
    ipcHandlers,
    trustedEvent,
    sentMessages,
    childViews,
  }
}

test('normalizeBrowserUrl allows http/https/localhost/file and blocks internal schemes and harness backend origin', () => {
  assert.equal(normalizeBrowserUrl('https://example.com/a'), 'https://example.com/a')
  assert.equal(normalizeBrowserUrl('localhost:5173/app', { backendUrl: 'http://127.0.0.1:18080' }), 'http://localhost:5173/app')
  assert.equal(normalizeBrowserUrl('file:///E:/demo/index.html'), 'file:///E:/demo/index.html')
  assert.equal(normalizeBrowserUrl('E:\\demo\\index.html'), 'file:///E:/demo/index.html')
  assert.equal(normalizeBrowserUrl('example.com'), 'https://example.com/')
  assert.match(normalizeBrowserUrl('java harness docs'), /^https:\/\/www\.bing\.com\/search\?q=/)

  assert.throws(() => normalizeBrowserUrl('chrome://settings'), /不允许访问协议/)
  assert.throws(() => normalizeBrowserUrl('devtools://devtools/bundled/inspector.html'), /不允许访问协议/)
  assert.throws(() => normalizeBrowserUrl('javascript:alert(1)'), /不允许访问协议/)
  assert.throws(
    () => normalizeBrowserUrl('http://127.0.0.1:18080/api/sessions', { backendUrl: 'http://127.0.0.1:18080' }),
    /自身后端地址/,
  )
})

test('parseKeyChord parses special keys and modifier combinations', () => {
  assert.deepEqual(parseKeyChord('Enter'), {
    modifiers: 0,
    key: 'Enter',
    code: 'Enter',
    windowsVirtualKeyCode: 13,
    text: '\r',
  })
  const ctrlA = parseKeyChord('Control+a')
  assert.equal(ctrlA.modifiers, 2)
  assert.equal(ctrlA.code, 'KeyA')
  assert.equal(ctrlA.text, undefined)
  assert.throws(() => parseKeyChord('Bogus+a'), /不支持的修饰键/)
})

test('BrowserManager enforces user tab protection and occlusion visibility guard', async () => {
  const env = createFakeEnv()
  const manager = createBrowserManager({
    WebContentsView: env.FakeWebContentsView,
    session: env.fakeSession,
    ipcMain: env.ipcMain,
    getWindow: () => env.mainWindow,
    backendUrl: 'http://127.0.0.1:18080',
  })

  const userTab = await manager.openTab({ url: 'https://example.com', openedBy: 'user', activate: true })
  const aiTab = await manager.openTab({ url: 'https://news.ycombinator.com', openedBy: 'ai', activate: false })

  await assert.rejects(() => manager.rpc('tabs.close', { tabId: userTab.id, actor: 'ai' }), /不能关闭用户手动打开的标签页/)
  const closedAi = await manager.rpc('tabs.close', { tabId: aiTab.id, actor: 'ai' })
  assert.equal(closedAi.closed, aiTab.id)

  await env.ipcHandlers.get('browser:setPanelOpen')(env.trustedEvent, true)
  await env.ipcHandlers.get('browser:setBounds')(env.trustedEvent, { x: 600, y: 80, width: 500, height: 700 })
  assert.equal(env.childViews[0].visible, true)
  assert.deepEqual(env.childViews[0].bounds, { x: 600, y: 80, width: 500, height: 700 })

  // 打开命令面板或设置页触发遮挡时立即隐藏原生 WebContentsView，恢复后重新显示。
  await env.ipcHandlers.get('browser:setOccluded')(env.trustedEvent, true)
  assert.equal(env.childViews[0].visible, false)
  await env.ipcHandlers.get('browser:setOccluded')(env.trustedEvent, false)
  assert.equal(env.childViews[0].visible, true)

  manager.stop()
})

test('BrowserManager triggers immediate takeover on real user input during AI_DRIVING and supports handoff', async () => {
  const env = createFakeEnv()
  let slowWaitResolve = null
  const manager = createBrowserManager({
    WebContentsView: env.FakeWebContentsView,
    session: env.fakeSession,
    ipcMain: env.ipcMain,
    getWindow: () => env.mainWindow,
    backendUrl: 'http://127.0.0.1:18080',
    createDriver: wc => {
      const driver = new CdpDriver(wc)
      const origAct = driver.act.bind(driver)
      driver.act = async (steps, opts) => {
        if (steps[0]?.action === 'wait') {
          await new Promise((resolve, reject) => {
            slowWaitResolve = resolve
            opts.signal?.addEventListener('abort', () => reject(opts.signal.reason), { once: true })
          })
          return { ok: true, completedSteps: 1, totalSteps: 1, results: [] }
        }
        return origAct(steps, opts)
      }
      return driver
    },
  })

  const tab = await manager.openTab({ url: 'https://example.com', openedBy: 'ai', activate: true })
  const wc = env.childViews[0].webContents

  const runningAct = manager.rpc('act', { tabId: tab.id, runId: 'run-1', steps: [{ action: 'wait', ms: 5000 }] })
  await new Promise(r => setTimeout(r, 20))
  // 真实鼠标点击触发立即接管并中断正在执行的 AI 动作。
  wc.emit('before-input-event', {}, { type: 'mouseDown' })
  await assert.rejects(() => runningAct, /用户已接管当前标签页/)
  if (slowWaitResolve) slowWaitResolve()

  // AI 请求人工协助（handoff）自动打开分屏并等待用户确认交还。
  const handoffPromise = manager.rpc('handoff.request', { tabId: tab.id, runId: 'run-2', reason: '请扫码登录' })
  await new Promise(r => setTimeout(r, 20))
  const snap = manager.snapshot()
  assert.equal(snap.panelOpen, true)
  assert.equal(snap.activeControl.state, 'WAITING_USER')
  assert.equal(snap.activeControl.handoffReason, '请扫码登录')

  manager.resolveHandoff(snap.activeControl.handoffId, { resumed: true, note: '已登录' })
  const outcome = await handoffPromise
  assert.equal(outcome.resumed, true)
  assert.equal(outcome.note, '已登录')

  manager.stop()
})

test('BrowserBridgeServer enforces Bearer token authentication and serves RPC', async () => {
  const env = createFakeEnv()
  const manager = createBrowserManager({
    WebContentsView: env.FakeWebContentsView,
    session: env.fakeSession,
    getWindow: () => env.mainWindow,
    backendUrl: 'http://127.0.0.1:18080',
  })
  const bridge = await startBrowserBridgeServer({ manager, token: 'secret-token-123' })
  try {
    const unauthorized = await fetch(`${bridge.url}/health`)
    assert.equal(unauthorized.status, 401)

    const okHealth = await fetch(`${bridge.url}/health`, {
      headers: { Authorization: 'Bearer secret-token-123' },
    })
    assert.equal(okHealth.status, 200)
    const healthBody = await okHealth.json()
    assert.equal(healthBody.ok, true)

    const rpcRes = await fetch(`${bridge.url}/rpc`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer secret-token-123',
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ method: 'tabs.open', params: { url: 'https://example.com' } }),
    })
    assert.equal(rpcRes.status, 200)
    const rpcBody = await rpcRes.json()
    assert.equal(rpcBody.ok, true)
    assert.equal(rpcBody.data.url, 'https://example.com/')
  } finally {
    await bridge.close()
    manager.stop()
  }
})
