import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  HTML_PREVIEW_SANDBOX,
  isHtmlCodeLanguage,
  isHtmlFilePath,
  prepareHtmlForPreview,
} from '../src/htmlPreview.ts'

test('sandbox enables interactive features without allow-same-origin', () => {
  assert.ok(HTML_PREVIEW_SANDBOX.includes('allow-scripts'))
  assert.ok(HTML_PREVIEW_SANDBOX.includes('allow-forms'))
  assert.ok(HTML_PREVIEW_SANDBOX.includes('allow-modals'))
  assert.ok(HTML_PREVIEW_SANDBOX.includes('allow-downloads'))
  assert.ok(!HTML_PREVIEW_SANDBOX.includes('allow-same-origin'))
})

test('detects html file paths and code languages', () => {
  assert.equal(isHtmlFilePath('reports/summary.html'), true)
  assert.equal(isHtmlFilePath('index.HTM'), true)
  assert.equal(isHtmlFilePath('page.xhtml'), true)
  assert.equal(isHtmlFilePath('notes.md'), false)
  assert.equal(isHtmlFilePath('app.ts'), false)

  assert.equal(isHtmlCodeLanguage('html'), true)
  assert.equal(isHtmlCodeLanguage('HTML'), true)
  assert.equal(isHtmlCodeLanguage('htm'), true)
  assert.equal(isHtmlCodeLanguage('javascript'), false)
})

test('prepares full html document with storage shim inside head', () => {
  const input = '<!doctype html><html><head><title>Demo</title></head><body><h1>Hi</h1></body></html>'
  const prepared = prepareHtmlForPreview(input)
  assert.ok(prepared.includes('shimStorage(\'localStorage\')'))
  assert.ok(prepared.includes('shimStorage(\'sessionStorage\')'))
  assert.ok(prepared.indexOf('shimStorage') < prepared.indexOf('<title>Demo</title>'))
})

test('wraps bare html snippet into complete utf-8 document', () => {
  const prepared = prepareHtmlForPreview('<div class="card">你好</div>')
  assert.ok(prepared.startsWith('<!doctype html>'))
  assert.ok(prepared.includes('<meta charset="utf-8">'))
  assert.ok(prepared.includes('<div class="card">你好</div>'))
  assert.ok(prepared.includes('shimStorage(\'localStorage\')'))
})
