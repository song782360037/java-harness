import test from 'node:test'
import assert from 'node:assert/strict'
import { expandPromptTemplate, formatCommandOutput, stripAnsi } from '../src/commandOutput.ts'

test('stripAnsi removes ANSI color sequences while keeping text', () => {
  assert.equal(stripAnsi('\u001b[32mPASS\u001b[0m tests/a.test.mjs'), 'PASS tests/a.test.mjs')
})

test('formatCommandOutput filters lines and tails long logs unless expanded', () => {
  const many = Array.from({ length: 150 }, (_, i) => `line-${i + 1}${i === 10 ? ' ERROR' : ''}`).join('\n')
  const tailed = formatCommandOutput(many, { expanded: false, maxTailLines: 50 })
  assert.equal(tailed.totalLines, 150)
  assert.equal(tailed.hiddenLines, 100)
  assert.ok(tailed.text.startsWith('line-101'))

  const filtered = formatCommandOutput(many, { query: 'error' })
  assert.equal(filtered.matchedLines, 1)
  assert.equal(filtered.hiddenLines, 0)
  assert.equal(filtered.text, 'line-11 ERROR')
})

test('expandPromptTemplate substitutes placeholders or appends trailing arguments', () => {
  assert.deepEqual(
    expandPromptTemplate('/review src/App.vue', '请审阅 {{input}} 的改动'),
    { text: '请审阅 src/App.vue 的改动', caret: '请审阅 src/App.vue 的改动'.length },
  )
  assert.deepEqual(
    expandPromptTemplate('/fix 登录超时', '定位并修复以下问题：'),
    { text: '定位并修复以下问题：\n\n登录超时', caret: '定位并修复以下问题：\n\n登录超时'.length },
  )
  assert.deepEqual(
    expandPromptTemplate('/review', '审阅当前 git diff'),
    { text: '审阅当前 git diff', caret: '审阅当前 git diff'.length },
  )
})
