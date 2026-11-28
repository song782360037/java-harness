import test from 'node:test'
import assert from 'node:assert/strict'
import {
  resolveExplorerDirectories,
  validateWorktreeBranchName,
  worktreeBadgeLabel,
  worktreeStatusSummary,
} from '../src/worktree.ts'

test('validateWorktreeBranchName accepts safe names and rejects unsafe refs', () => {
  assert.equal(validateWorktreeBranchName('harness/wt-a1b2c3d4'), '')
  assert.equal(validateWorktreeBranchName('feature/login_v2.1'), '')
  assert.notEqual(validateWorktreeBranchName(''), '')
  assert.notEqual(validateWorktreeBranchName('-leading-dash'), '')
  assert.notEqual(validateWorktreeBranchName('bad..range'), '')
  assert.notEqual(validateWorktreeBranchName('a//b'), '')
  assert.notEqual(validateWorktreeBranchName('branch.lock'), '')
  assert.notEqual(validateWorktreeBranchName('has space'), '')
})

test('worktreeBadgeLabel and worktreeStatusSummary format status cleanly', () => {
  assert.equal(worktreeBadgeLabel(null), '隔离')
  assert.equal(
    worktreeBadgeLabel({
      enabled: true,
      eligible: false,
      reason: '',
      repoRoot: '/repo',
      currentBranch: 'harness/wt-1',
      suggestedBranch: 'harness/wt-1',
      worktree: {
        sessionId: 's1',
        workspaceId: 'w1',
        repoRoot: '/repo',
        worktreePath: '/data/worktrees/s1',
        branchName: 'harness/wt-1',
        baseRef: 'main',
        createdAt: '2026-01-01T00:00:00Z',
      },
      status: { exists: true, branch: 'harness/wt-1', headCommit: 'abc1234', dirtyCount: 0, aheadCount: 0, behindCount: 0 },
    }),
    'harness/wt-1',
  )
  assert.equal(worktreeStatusSummary(null), '状态未知')
  assert.equal(worktreeStatusSummary({ exists: false, branch: '', headCommit: '', dirtyCount: 0, aheadCount: 0, behindCount: 0 }), 'Worktree 目录已缺失')
  assert.equal(worktreeStatusSummary({ exists: true, branch: 'wt', headCommit: 'abc', dirtyCount: 0, aheadCount: 0, behindCount: 0 }), '工作树干净')
  assert.equal(worktreeStatusSummary({ exists: true, branch: 'wt', headCommit: 'abc', dirtyCount: 2, aheadCount: 3, behindCount: 1 }), '2 处未提交改动 · 领先 3 · 落后 1')
})

test('resolveExplorerDirectories prefers active session workspace path over parent workspace dirs', () => {
  assert.deepEqual(resolveExplorerDirectories('/data/worktrees/s1', ['/repo']), ['/data/worktrees/s1'])
  assert.deepEqual(resolveExplorerDirectories('["/a","/b"]', ['/fallback']), ['/a', '/b'])
  assert.deepEqual(resolveExplorerDirectories('', ['/repo']), ['/repo'])
})
