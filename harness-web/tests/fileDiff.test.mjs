import { test } from 'node:test'
import assert from 'node:assert/strict'
import { blockRows, fileDiff, reviewPrompt, verificationAction } from '../src/fileDiff.ts'

test('replacement shows original and new line numbers', () => {
  const rows = fileDiff('one\ntwo\nthree\n', 'one\nchanged\nthree\n')
  assert.deepEqual(rows.filter(r => r.kind === 'remove'), [{ kind: 'remove', text: 'two', before: 2, after: undefined }])
  assert.deepEqual(rows.filter(r => r.kind === 'add'), [{ kind: 'add', text: 'changed', before: undefined, after: 2 }])
})
test('new and empty files are reviewable', () => {
  assert.equal(fileDiff(null, 'new\n').filter(r => r.kind === 'add').length, 1)
  assert.deepEqual(fileDiff(null, ''), [])
})
test('missing final newline is explicit and HTML remains plain text', () => {
  const rows = fileDiff('', '<script>alert(1)</script>')
  assert.equal(rows.find(r => r.kind === 'add').text, '<script>alert(1)</script>')
  assert.ok(rows.some(r => r.kind === 'note' && r.text.includes('无换行')))
})
test('CRLF changes retain correct line numbers and avoid stray carriage returns', () => {
  const rows = fileDiff('one\r\ntwo\r\n', 'one\r\nnew\r\n')
  assert.equal(rows.find(r => r.kind === 'remove').text, 'two')
  assert.equal(rows.find(r => r.kind === 'add').after, 2)
})
test('large diffs fall back to full content instead of rendering excessive rows', () => {
  assert.equal(fileDiff('', 'line\n'.repeat(2600)), null)
})

test('server-defined blocks retain line numbers, gaps and newline state without duplicate context', () => {
  const rows = blockRows('a\r\nb\r\nc\r\nd\r\ne\r\n', 'a\r\nX\r\nb\r\nc\r\nY\r\ne\r\nz', [
    { oldStart: 1, oldEnd: 1, newStart: 1, newEnd: 2 },
    { oldStart: 3, oldEnd: 4, newStart: 4, newEnd: 5 },
    { oldStart: 5, oldEnd: 5, newStart: 6, newEnd: 7 },
  ])
  assert.deepEqual(rows.filter(row => row.block !== undefined).map(row => row.block), [0, 1, 2])
  assert.deepEqual(rows.filter(row => row.kind === 'context').map(row => row.text), ['a', 'b', 'c', 'e'])
  assert.deepEqual(rows.filter(row => row.kind === 'add').map(row => row.after), [2, 5, 7])
  assert.equal(rows.find(row => row.kind === 'remove').before, 4)
  assert.match(rows.at(-1).text, /无换行/)
})
test('inline review collects feedback across files and keeps code and instructions distinct', () => {
  const prompt = reviewPrompt([
    { changeId: 'c1', path: 'a.java', location: '原文件第 1 行', snippet: '"a"', message: ' 保留这个方法 ' },
    { changeId: 'c2', path: 'b.vue', location: '提案第 4 行', snippet: '<p>Hello</p>', message: '改成中文' },
    { changeId: 'c3', path: 'c.vue', location: '提案第 5 行', snippet: 'unused', message: '   ' },
  ])
  const entries = prompt.split('\n').slice(1).map(line => JSON.parse(line))
  assert.deepEqual(entries.map(entry => entry.文件), ['a.java', 'b.vue'])
  assert.equal(entries[0].原文, '"a"')
  assert.equal(entries[1].位置, '提案第 4 行')
  assert.deepEqual(entries.map(entry => entry.意见), ['保留这个方法', '改成中文'])
})
test('only a complete set of applied edits can continue, with explicit opt-in on the final pending proposal', () => {
  const item = (status, blockStates = '', decidedBy = null) => ({ status, blockStates, decidedBy })
  assert.equal(verificationAction([]), null)
  assert.equal(verificationAction([item('PENDING'), item('PENDING')]), null)
  assert.equal(verificationAction([item('APPLIED'), item('PENDING')]), 'apply')
  assert.equal(verificationAction([item('APPLIED'), item('APPLIED')]), 'verify')
  assert.equal(verificationAction([item('APPLIED', '', 'RULE')]), null)
  for (const state of ['REJECTED', 'REVERTED', 'CONFLICT', 'UNCERTAIN', 'APPLYING']) {
    assert.equal(verificationAction([item('APPLIED'), item(state)]), null)
  }
  assert.equal(verificationAction([item('APPLIED', 'ARA'), item('PENDING')]), null)
})
