import test from 'node:test'
import assert from 'node:assert/strict'
import { gitStatusBadge, parseUnifiedDiff, partitionGitFiles } from '../src/gitChanges.ts'

test('parseUnifiedDiff tracks old/new line numbers and hunk headers accurately', () => {
  const patch = [
    'diff --git a/README.md b/README.md',
    'index 111..222 100644',
    '--- a/README.md',
    '+++ b/README.md',
    '@@ -1,3 +1,3 @@',
    ' line 1',
    '-old line 2',
    '+new line 2',
    ' line 3',
  ].join('\n')
  const rows = parseUnifiedDiff(patch)
  assert.equal(rows.filter(r => r.kind === 'hunk').length, 1)
  const removed = rows.find(r => r.kind === 'remove')
  const added = rows.find(r => r.kind === 'add')
  assert.deepEqual(removed, { kind: 'remove', text: 'old line 2', oldLine: 2 })
  assert.deepEqual(added, { kind: 'add', text: 'new line 2', newLine: 2 })
})

test('partitionGitFiles and gitStatusBadge classify staged, unstaged, and untracked files', () => {
  const files = [
    { path: 'a.ts', originalPath: '', status: 'M', staged: true, unstaged: true, untracked: false },
    { path: 'b.ts', originalPath: '', status: '?', staged: false, unstaged: false, untracked: true },
    { path: 'c.ts', originalPath: '', status: 'D', staged: true, unstaged: false, untracked: false },
  ]
  const { staged, unstaged } = partitionGitFiles(files)
  assert.equal(staged.length, 2)
  assert.equal(unstaged.length, 2)
  assert.deepEqual(gitStatusBadge(files[1]), { label: 'U', tone: 'add' })
  assert.deepEqual(gitStatusBadge(files[2]), { label: 'D', tone: 'delete' })
})
