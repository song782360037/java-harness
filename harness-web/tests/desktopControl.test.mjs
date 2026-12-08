import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  DesktopControlApiError,
  canGrantSessionAll,
  canGrantSessionApp,
  checkDesktopDriver,
  connectDesktopControlStatus,
  createStatusPoller,
  decideDesktopApproval,
  desktopApprovalDecidedByLabel,
  desktopApprovalScopeLabel,
  desktopApprovalStatusLabel,
  desktopDeliveryModeLabel,
  desktopToolDisplayName,
  driverSourceLabel,
  fetchDesktopControlStatus,
  fetchRunDesktopApprovals,
  formatDesktopControlError,
  formatOsLabel,
  formatShortcutDisplay,
  getDesktopEmergencyShortcut,
  hasDesktopControlBridge,
  installDesktopDriver,
  isLinuxWayland,
  isMacOs,
  normalizeAppList,
  normalizeDesktopControlSettings,
  normalizeDesktopControlStatus,
  openDesktopSystemPermission,
  parseDesktopImageMarkers,
  saveDesktopControlSettings,
  toolImageUrl,
  triggerDesktopEmergencyStop,
} from '../src/desktopControl.ts'

test('parseDesktopImageMarkers extracts unique safe image IDs and cleans standalone marker lines', () => {
  assert.deepEqual(parseDesktopImageMarkers(''), { imageIds: [], cleanedText: '' })
  assert.deepEqual(parseDesktopImageMarkers(null), { imageIds: [], cleanedText: '' })
  assert.deepEqual(parseDesktopImageMarkers('普通文本无图片'), { imageIds: [], cleanedText: '普通文本无图片' })

  const output = [
    '已观测窗口 Notepad (1280x720)',
    '[desktop_image:img_01-abc.png]',
    '',
    '可交互元素：保存按钮',
    '[desktop_image:img_01-abc.png]',
    '[desktop_image:img-02]',
  ].join('\n')

  const parsed = parseDesktopImageMarkers(output)
  assert.deepEqual(parsed.imageIds, ['img_01-abc.png', 'img-02'])
  assert.equal(parsed.cleanedText, '已观测窗口 Notepad (1280x720)\n\n可交互元素：保存按钮')

  // Reject path traversal or invalid image IDs
  const unsafe = 'bad [desktop_image:../secret] [desktop_image:..] [desktop_image:a/b] [desktop_image:valid_99]'
  const parsedUnsafe = parseDesktopImageMarkers(unsafe)
  assert.deepEqual(parsedUnsafe.imageIds, ['valid_99'])

  assert.equal(toolImageUrl('run/1', 'img 2'), '/api/runs/run%2F1/tool-images/img%202')
})

test('canGrantSessionApp and canGrantSessionAll enforce highRisk and targetApp eligibility', () => {
  assert.equal(canGrantSessionApp({ highRisk: false, targetApp: 'Notepad' }), true)
  assert.equal(canGrantSessionApp({ highRisk: true, targetApp: 'Notepad' }), false)
  assert.equal(canGrantSessionApp({ highRisk: false, targetApp: '' }), false)
  assert.equal(canGrantSessionApp({ highRisk: false, targetApp: '   ' }), false)
  assert.equal(canGrantSessionApp({ highRisk: true, targetApp: '' }), false)

  assert.equal(canGrantSessionAll({ highRisk: false }), true)
  assert.equal(canGrantSessionAll({ highRisk: true }), false)

  assert.equal(desktopApprovalStatusLabel('PENDING'), '等待审批')
  assert.equal(desktopApprovalStatusLabel('APPROVED'), '已批准')
  assert.equal(desktopApprovalStatusLabel('RUNNING'), '执行中')
  assert.equal(desktopApprovalStatusLabel('COMPLETED'), '已完成')
  assert.equal(desktopApprovalStatusLabel('FAILED'), '执行失败')
  assert.equal(desktopApprovalStatusLabel('REJECTED'), '已拒绝')
  assert.equal(desktopApprovalStatusLabel('TIMED_OUT'), '已超时')
  assert.equal(desktopApprovalScopeLabel('ONCE'), '仅本次')
  assert.equal(desktopApprovalScopeLabel('SESSION_APP'), '本会话允许该应用')
  assert.equal(desktopApprovalScopeLabel('SESSION_ALL'), '本会话自主执行')
  assert.equal(desktopDeliveryModeLabel('BACKGROUND'), '后台不抢焦点')
  assert.equal(desktopDeliveryModeLabel('FOREGROUND'), '前台交付')
  assert.equal(desktopApprovalDecidedByLabel('FULL_ACCESS', 'APPROVED'), '完全访问自动批准')
  assert.equal(desktopApprovalDecidedByLabel('SESSION_GRANT', 'APPROVED'), '本会话允许该应用')
  assert.equal(desktopApprovalDecidedByLabel('SESSION_APP', 'COMPLETED'), '本会话允许该应用')
  assert.equal(desktopApprovalDecidedByLabel('SESSION_ALL', 'COMPLETED'), '本会话自主执行')
  assert.equal(desktopApprovalDecidedByLabel(null, 'APPROVED', 'SESSION_APP'), '本会话允许该应用')
  assert.equal(desktopApprovalDecidedByLabel('USER', 'RUNNING', 'ONCE'), '仅本次')
  assert.equal(desktopApprovalDecidedByLabel('USER', 'COMPLETED', 'SESSION_APP'), '本会话允许该应用')
  assert.equal(desktopApprovalDecidedByLabel('USER', 'COMPLETED', 'SESSION_ALL'), '本会话自主执行')
  assert.equal(desktopApprovalDecidedByLabel('USER', 'FAILED', 'ONCE'), '仅本次')
  assert.equal(desktopApprovalDecidedByLabel('USER', 'REJECTED', 'ONCE'), '')
  assert.equal(desktopToolDisplayName('desktop_observe'), '观测窗口')
  assert.equal(desktopToolDisplayName('desktop_click'), '点击元素')
})

test('settings normalization trims, deduplicates case-insensitively, clamps bounds, and defaults unsafe writes off', () => {
  assert.deepEqual(normalizeAppList(['  1Password ', '1password', '', 'Bitwarden', 'BITWARDEN', '  ']), [
    '1Password',
    'Bitwarden',
  ])

  const defaults = normalizeDesktopControlSettings()
  assert.equal(defaults.revision, 0)
  assert.equal(defaults.enabled, false)
  assert.equal(defaults.driverMode, 'AUTO_MANAGED')
  assert.equal(defaults.defaultDeliveryMode, 'BACKGROUND')
  assert.equal(defaults.approvalPolicy, 'AUTONOMOUS')
  assert.equal(defaults.allowUnattendedWrite, false)
  assert.equal(defaults.allowLanCompanionWrite, false)
  assert.equal(defaults.maxImageEdge, 1280)
  assert.equal(defaults.keepRecentScreenshots, 2)
  assert.deepEqual(defaults.sensitiveAppBlocklist, [])
  assert.deepEqual(defaults.allowedApps, [])

  assert.equal(normalizeDesktopControlSettings({ approvalPolicy: 'PER_APP' }).approvalPolicy, 'PER_APP')
  assert.equal(normalizeDesktopControlSettings({ approvalPolicy: 'MANUAL' }).approvalPolicy, 'MANUAL')
  assert.equal(normalizeDesktopControlSettings({ approvalPolicy: 'INVALID' }).approvalPolicy, 'AUTONOMOUS')

  const clamped = normalizeDesktopControlSettings({
    revision: -5,
    enabled: true,
    driverMode: 'CUSTOM_PATH',
    customDriverPath: '  C:\\tools\\cua-driver.exe  ',
    defaultDeliveryMode: 'FOREGROUND',
    approvalPolicy: 'PER_APP',
    allowUnattendedWrite: true,
    allowLanCompanionWrite: false,
    maxImageEdge: 99999,
    keepRecentScreenshots: 0,
    sensitiveAppBlocklist: [' 1Password ', '1PASSWORD', 'KeePass'],
    allowedApps: ['Notepad', 'notepad ', ''],
  })
  assert.equal(clamped.revision, 0)
  assert.equal(clamped.driverMode, 'CUSTOM_PATH')
  assert.equal(clamped.customDriverPath, 'C:\\tools\\cua-driver.exe')
  assert.equal(clamped.defaultDeliveryMode, 'FOREGROUND')
  assert.equal(clamped.approvalPolicy, 'PER_APP')
  assert.equal(clamped.allowUnattendedWrite, true)
  assert.equal(clamped.allowLanCompanionWrite, false)
  assert.equal(clamped.maxImageEdge, 4096)
  assert.equal(clamped.keepRecentScreenshots, 1)
  assert.deepEqual(clamped.sensitiveAppBlocklist, ['1Password', 'KeePass'])
  assert.deepEqual(clamped.allowedApps, ['Notepad'])

  const normalizedStatus = normalizeDesktopControlStatus({
    driver: { installed: true, version: '0.2.0', executablePath: '/bin/cua-driver', source: 'MANAGED', expectedVersion: '0.2.0', downloadSupported: true, downloading: true, downloadProgress: 140, downloadError: '' },
    health: { available: false, os: 'linux', sessionType: 'wayland', accessibilityGranted: false, screenCaptureGranted: true, message: 'Wayland limited', hints: ['  ', 'Use XWayland'] },
  })
  assert.equal(normalizedStatus.driver.downloadProgress, 100)
  assert.deepEqual(normalizedStatus.health.hints, ['Use XWayland'])
  assert.equal(normalizedStatus.activeControl.active, false)
})

test('platform and shortcut format helpers identify macOS, Linux Wayland, and driver sources', () => {
  assert.equal(isMacOs('macOS'), true)
  assert.equal(isMacOs('darwin'), true)
  assert.equal(isMacOs('windows'), false)
  assert.equal(isLinuxWayland('linux', 'wayland'), true)
  assert.equal(isLinuxWayland('linux', 'x11'), false)
  assert.equal(isLinuxWayland('windows', 'wayland'), false)
  assert.equal(formatOsLabel('win32'), 'Windows')
  assert.equal(formatOsLabel('darwin'), 'macOS')
  assert.equal(formatOsLabel('linux'), 'Linux')
  assert.equal(driverSourceLabel('MANAGED'), '托管安装')
  assert.equal(driverSourceLabel('CUSTOM'), '自定义路径')
  assert.equal(driverSourceLabel('PATH'), '系统 PATH')
  assert.equal(formatShortcutDisplay('CommandOrControl+Shift+Backspace', 'darwin'), '⌘⇧⌫')
  assert.equal(formatShortcutDisplay('CommandOrControl+Shift+Backspace', 'windows'), 'Ctrl + Shift + Backspace')
})

test('REST API helpers call canonical endpoints, handle 409 conflicts, and normalize payloads', async t => {
  const originalFetch = globalThis.fetch
  t.after(() => { globalThis.fetch = originalFetch })

  const calls = []
  const sampleStatus = {
    settings: {
      revision: 3,
      enabled: true,
      driverMode: 'AUTO_MANAGED',
      customDriverPath: '',
      defaultDeliveryMode: 'BACKGROUND',
      allowUnattendedWrite: false,
      allowLanCompanionWrite: false,
      maxImageEdge: 1280,
      keepRecentScreenshots: 2,
      sensitiveAppBlocklist: ['1Password'],
      allowedApps: ['Notepad'],
    },
    driver: {
      installed: true,
      version: '0.3.1',
      executablePath: '/opt/cua-driver',
      source: 'MANAGED',
      expectedVersion: '0.3.1',
      downloadSupported: true,
      downloading: false,
      downloadProgress: 0,
      downloadError: '',
    },
    health: {
      available: true,
      os: 'windows',
      sessionType: 'win32',
      accessibilityGranted: true,
      screenCaptureGranted: true,
      message: 'ok',
      hints: [],
    },
    activeControl: {
      active: true,
      runId: 'run-1',
      sessionId: 'sess-1',
      targetApp: 'Notepad',
      targetWindowTitle: 'Untitled',
      action: 'desktop_click',
      startedAt: '2026-12-07T09:00:00Z',
    },
  }

  let nextResponse = () => ({ ok: true, status: 200, json: async () => sampleStatus })
  globalThis.fetch = async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', body: init?.body ? JSON.parse(init.body) : undefined })
    return nextResponse()
  }

  const fetched = await fetchDesktopControlStatus()
  assert.equal(calls.at(-1).url, '/api/desktop-control/status')
  assert.equal(calls.at(-1).method, 'GET')
  assert.equal(fetched.activeControl.targetApp, 'Notepad')

  await saveDesktopControlSettings({
    ...sampleStatus.settings,
    sensitiveAppBlocklist: [' 1Password ', '1password'],
  })
  assert.equal(calls.at(-1).url, '/api/desktop-control/settings')
  assert.equal(calls.at(-1).method, 'PUT')
  assert.deepEqual(calls.at(-1).body.sensitiveAppBlocklist, ['1Password'])
  assert.equal(calls.at(-1).body.revision, 3)

  await installDesktopDriver()
  assert.equal(calls.at(-1).url, '/api/desktop-control/driver/install')
  assert.equal(calls.at(-1).method, 'POST')

  await checkDesktopDriver()
  assert.equal(calls.at(-1).url, '/api/desktop-control/driver/check')
  assert.equal(calls.at(-1).method, 'POST')

  // 409 conflict handling
  nextResponse = () => ({
    ok: false,
    status: 409,
    json: async () => ({ message: 'revision mismatch' }),
  })
  await assert.rejects(
    () => saveDesktopControlSettings(sampleStatus.settings),
    err => {
      assert.ok(err instanceof DesktopControlApiError)
      assert.equal(err.status, 409)
      assert.equal(err.isConflict, true)
      const formatted = formatDesktopControlError(err)
      assert.equal(formatted.isConflict, true)
      assert.match(formatted.message, /409/)
      return true
    },
  )

  // Approvals endpoints
  nextResponse = () => ({
    ok: true,
    status: 200,
    json: async () => [{ id: 'ap-1', runId: 'run-1', status: 'PENDING', highRisk: false, targetApp: 'Notepad' }],
  })
  const list = await fetchRunDesktopApprovals('run-1')
  assert.equal(calls.at(-1).url, '/api/runs/run-1/desktop-approvals')
  assert.equal(list.length, 1)

  nextResponse = () => ({
    ok: true,
    status: 200,
    json: async () => ({ id: 'ap-1', status: 'APPROVED', grantScope: 'SESSION_APP' }),
  })
  await decideDesktopApproval('ap-1', true, 'SESSION_APP')
  assert.equal(calls.at(-1).url, '/api/desktop-approvals/ap-1/decision')
  assert.equal(calls.at(-1).method, 'POST')
  assert.deepEqual(calls.at(-1).body, { approved: true, scope: 'SESSION_APP' })

  await decideDesktopApproval('ap-1', true, 'SESSION_ALL')
  assert.deepEqual(calls.at(-1).body, { approved: true, scope: 'SESSION_ALL' })

  await decideDesktopApproval('ap-1', false)
  assert.deepEqual(calls.at(-1).body, { approved: false })
})

test('Electron bridge wrapper degrades cleanly in browser mode and delegates when preload exists', async t => {
  const originalWindow = globalThis.window
  const originalFetch = globalThis.fetch
  const originalDocument = globalThis.document
  t.after(() => {
    globalThis.window = originalWindow
    globalThis.fetch = originalFetch
    globalThis.document = originalDocument
  })

  // Browser mode (no harnessDesktop)
  globalThis.window = {}
  globalThis.fetch = async (url, init) => {
    if (url === '/api/desktop-control/emergency-stop' && init?.method === 'POST') {
      return { ok: true, status: 200, json: async () => ({ stoppedRunIds: ['run-9'], driverInterrupted: true }) }
    }
    return { ok: true, status: 200, json: async () => ({}) }
  }

  assert.equal(hasDesktopControlBridge(), false)
  assert.equal(await getDesktopEmergencyShortcut(), null)
  const browserStop = await triggerDesktopEmergencyStop()
  assert.deepEqual(browserStop, { stoppedRunIds: ['run-9'], driverInterrupted: true, viaElectron: false })
  const browserPerm = await openDesktopSystemPermission('accessibility')
  assert.equal(browserPerm.opened, false)
  assert.match(browserPerm.message, /辅助功能/)

  // Electron preload mode
  let emergencyListener
  let unsubscribed = false
  globalThis.window = {
    addEventListener() {},
    removeEventListener() {},
    harnessDesktop: {
      desktopControl: {
        getEmergencyShortcut: async () => ({ accelerator: 'CommandOrControl+Shift+Backspace', registered: true }),
        triggerEmergencyStop: async () => ({ ok: true, stoppedRunIds: ['run-7'] }),
        openSystemPermission: async kind => ({ opened: true, message: `opened ${kind}` }),
        onEmergencyStopped: fn => {
          emergencyListener = fn
          return () => { unsubscribed = true }
        },
      },
    },
  }
  globalThis.document = { hidden: false, addEventListener() {}, removeEventListener() {} }

  assert.equal(hasDesktopControlBridge(), true)
  assert.deepEqual(await getDesktopEmergencyShortcut(), {
    accelerator: 'CommandOrControl+Shift+Backspace',
    registered: true,
  })
  const electronStop = await triggerDesktopEmergencyStop()
  assert.deepEqual(electronStop, { stoppedRunIds: ['run-7'], driverInterrupted: true, viaElectron: true })
  assert.deepEqual(await openDesktopSystemPermission('screen-recording'), {
    opened: true,
    message: 'opened screen-recording',
  })

  let notified = 0
  const disconnect = connectDesktopControlStatus(() => { notified++ })
  await new Promise(resolve => setImmediate(resolve))
  emergencyListener({ stoppedRunIds: ['run-7'] })
  assert.equal(notified, 1)
  disconnect()
  assert.equal(unsubscribed, true)
})

test('desktop control views avoid unsafe v-html, wire standalone settings sidebar, and use only theme variables', () => {
  for (const rel of ['../src/DesktopControlSettings.vue', '../src/DesktopApprovals.vue', '../src/RunTimeline.vue']) {
    const source = readFileSync(new URL(rel, import.meta.url), 'utf8')
    assert.equal(/\bv-html\b/.test(source), false, `${rel} must not use v-html`)
  }
  const settingsPage = readFileSync(new URL('../src/SettingsPage.vue', import.meta.url), 'utf8')
  assert.ok(settingsPage.includes("id: 'desktop'"), 'SettingsPage sidebar must include standalone desktop section')
  assert.ok(settingsPage.includes('<DesktopControlSettings'), 'SettingsPage must mount DesktopControlSettings')
  const extensionCenter = readFileSync(new URL('../src/ExtensionCenter.vue', import.meta.url), 'utf8')
  assert.equal(extensionCenter.includes('DesktopControlSettings'), false, 'ExtensionCenter must not host DesktopControlSettings')
  const dcSettings = readFileSync(new URL('../src/DesktopControlSettings.vue', import.meta.url), 'utf8')
  assert.equal(dcSettings.includes('error.value = updated.driver.downloadError'), false, 'driver.downloadError must only render inside the driver card')
  assert.ok(dcSettings.includes('intervalMs: 1000'), 'DesktopControlSettings must poll every 1000ms while downloading')
  assert.ok(dcSettings.includes('statusPoller.stop()'), 'DesktopControlSettings must clean up poller on unmount')
  assert.ok(dcSettings.includes('draft.approvalPolicy'), 'DesktopControlSettings must expose 3-option approvalPolicy selector')

  const dcApprovals = readFileSync(new URL('../src/DesktopApprovals.vue', import.meta.url), 'utf8')
  assert.ok(dcApprovals.includes('desktop-settled-fold'), 'DesktopApprovals must collapse settled history into a single fold')
  assert.ok(dcApprovals.includes("'SESSION_ALL'"), 'DesktopApprovals must support SESSION_ALL grant scope')

  const css = readFileSync(new URL('../src/styles/desktop-control.css', import.meta.url), 'utf8')
  assert.equal(/#[0-9a-fA-F]{3,8}\b/.test(css), false, 'desktop-control.css must not hardcode hex colors')
  assert.equal(/\brgba?\s*\(/.test(css), false, 'desktop-control.css must not hardcode rgb/rgba colors')
})

test('createStatusPoller polls until downloading completes, recovers from transient errors, and aborts cleanly on stop', async () => {
  const snapshots = [
    normalizeDesktopControlStatus({ driver: { installed: false, version: '', executablePath: '', source: 'NONE', expectedVersion: '0.73.3', downloadSupported: true, downloading: true, downloadProgress: 42, downloadError: '' } }),
    'error',
    normalizeDesktopControlStatus({ driver: { installed: true, version: '0.73.3', executablePath: '/bin/cua-driver', source: 'MANAGED', expectedVersion: '0.73.3', downloadSupported: true, downloading: false, downloadProgress: 100, downloadError: '' } }),
  ]
  let idx = 0
  const seen = []
  let doneResolve
  const done = new Promise(resolve => { doneResolve = resolve })

  const poller = createStatusPoller({
    intervalMs: 15,
    fetchStatus: async () => {
      const next = snapshots[idx++]
      if (next === 'error') throw new Error('transient')
      return next
    },
    shouldContinue: s => s.driver.downloading,
    onStatus: s => {
      seen.push(s.driver.downloadProgress)
      if (!s.driver.downloading) doneResolve()
    },
  })

  poller.sync(normalizeDesktopControlStatus({ driver: { installed: false, version: '', executablePath: '', source: 'NONE', expectedVersion: '0.73.3', downloadSupported: true, downloading: true, downloadProgress: 5, downloadError: '' } }))
  assert.equal(poller.isRunning(), true)
  await done
  assert.deepEqual(seen, [42, 100])
  assert.equal(poller.isRunning(), false)

  // Verify stop() aborts inflight requests cleanly
  let aborted = false
  const abortPoller = createStatusPoller({
    intervalMs: 10,
    fetchStatus: signal => new Promise((_resolve, reject) => {
      signal.addEventListener('abort', () => {
        aborted = true
        reject(new Error('aborted'))
      })
    }),
    shouldContinue: s => s.driver.downloading,
    onStatus: () => {},
  })
  abortPoller.sync(normalizeDesktopControlStatus({ driver: { installed: false, version: '', executablePath: '', source: 'NONE', expectedVersion: '0.73.3', downloadSupported: true, downloading: true, downloadProgress: 10, downloadError: '' } }))
  await new Promise(resolve => setTimeout(resolve, 25))
  abortPoller.stop()
  assert.equal(abortPoller.isRunning(), false)
  assert.equal(aborted, true)
})
