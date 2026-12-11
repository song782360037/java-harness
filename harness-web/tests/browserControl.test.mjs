import assert from 'node:assert/strict'
import test from 'node:test'
import {
  browserToolDisplayName,
  browserToolImageUrl,
  browserTriggerLabel,
  computeBrowserOccluded,
  parseAllToolImageMarkers,
} from '../src/browserControl.ts'
import { toolLabel } from '../src/executionTimeline.ts'

test('computeBrowserOccluded hides native WebContentsView whenever any overlay, page, or dialog is active', () => {
  const clear = {
    panelOpen: true,
    showSettings: false,
    showAutomations: false,
    showMemories: false,
    showFlows: false,
    showBots: false,
    showCommandPalette: false,
    hasRewindDialog: false,
    browsingWorkspace: false,
    splashActive: false,
    hasOpenModalDialog: false,
    mobileSidebarOpen: false,
  }
  assert.equal(computeBrowserOccluded(clear), false)
  assert.equal(computeBrowserOccluded({ ...clear, panelOpen: false }), true)
  assert.equal(computeBrowserOccluded({ ...clear, showCommandPalette: true }), true)
  assert.equal(computeBrowserOccluded({ ...clear, showSettings: true }), true)
  assert.equal(computeBrowserOccluded({ ...clear, hasOpenModalDialog: true }), true)
  assert.equal(computeBrowserOccluded({ ...clear, showBots: true }), true)
})

test('parseAllToolImageMarkers extracts both desktop and browser screenshot markers cleanly', () => {
  const parsed = parseAllToolImageMarkers(
    '已截取画面\n[browser_image:img-b1]\n[desktop_image:img-d2]\n[browser_image:img-b1]',
  )
  assert.deepEqual(parsed.images, [
    { kind: 'browser', imageId: 'img-b1' },
    { kind: 'desktop', imageId: 'img-d2' },
  ])
  assert.equal(parsed.cleanedText, '已截取画面')
  assert.equal(browserToolImageUrl('run-1', 'img-b1'), '/api/runs/run-1/browser-images/img-b1')
})

test('browser labels and executionTimeline tool labels format cleanly', () => {
  assert.equal(browserTriggerLabel('SENSITIVE_DOMAIN'), '敏感域名访问')
  assert.equal(browserTriggerLabel('FILE_UPLOAD'), '本地文件上传')
  assert.equal(browserTriggerLabel('PAGE_EVAL'), '页面脚本执行')
  assert.equal(browserToolDisplayName('browser_act'), '页面交互')

  const navLabel = toolLabel({
    callId: 'c1',
    name: 'browser_navigate',
    arguments: JSON.stringify({ action: 'goto', url: 'file:///E:/demo/index.html' }),
    status: 'COMPLETED',
    output: '',
    startedAt: null,
    finishedAt: null,
    step: 1,
  })
  assert.equal(navLabel.verb, '打开网页')
  assert.equal(navLabel.target, 'file:///E:/demo/index.html')

  const actLabel = toolLabel({
    callId: 'c2',
    name: 'browser_act',
    arguments: JSON.stringify({ steps: [{ action: 'fill' }, { action: 'click' }, { action: 'wait' }] }),
    status: 'COMPLETED',
    output: '',
    startedAt: null,
    finishedAt: null,
    step: 1,
  })
  assert.equal(actLabel.verb, '浏览器交互')
  assert.equal(actLabel.target, 'fill → click → wait')
})
