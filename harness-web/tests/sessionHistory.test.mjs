import test from 'node:test'
import assert from 'node:assert/strict'
import { countRewindRuns, defaultForkTitle } from '../src/sessionHistory.ts'

test('countRewindRuns handles inclusive and exclusive checkpoints cleanly', () => {
  const runs = [{ id: 'r1' }, { id: 'r2' }, { id: 'r3' }]
  assert.equal(countRewindRuns(runs, 'r2', true), 2)
  assert.equal(countRewindRuns(runs, 'r2', false), 1)
  assert.equal(countRewindRuns(runs, 'r3', false), 0)
  assert.equal(countRewindRuns(runs, 'r1', true), 3)
  assert.equal(countRewindRuns(runs, 'missing', true), 0)
})

test('defaultForkTitle appends suffix and respects 100 char limit', () => {
  assert.equal(defaultForkTitle('接口重构'), '接口重构（分支）')
  assert.equal(defaultForkTitle('   '), '新会话（分支）')
  const longTitle = 'a'.repeat(100)
  const forked = defaultForkTitle(longTitle)
  assert.equal(forked.length, 100)
  assert.ok(forked.endsWith('（分支）'))
})
