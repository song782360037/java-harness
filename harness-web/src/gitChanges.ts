import type { GitChangedFile } from './api'

export interface UnifiedDiffLine {
  kind: 'meta' | 'hunk' | 'add' | 'remove' | 'context'
  text: string
  oldLine?: number
  newLine?: number
}

const HUNK_HEADER = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/

/** 将统一格式 git diff 文本解析为带行号的渲染行，便于前端高亮展示。 */
export function parseUnifiedDiff(patch: string): UnifiedDiffLine[] {
  if (!patch) return []
  const rows: UnifiedDiffLine[] = []
  let oldLine = 0
  let newLine = 0
  let inHunk = false
  for (const raw of patch.split(/\r?\n/)) {
    if (rows.length >= 3000) break
    const match = HUNK_HEADER.exec(raw)
    if (match) {
      oldLine = Number(match[1])
      newLine = Number(match[2])
      inHunk = true
      rows.push({ kind: 'hunk', text: raw })
      continue
    }
    if (!inHunk) {
      if (raw.startsWith('diff --git') || raw.startsWith('index ') || raw.startsWith('--- ') || raw.startsWith('+++ ') || raw.startsWith('new file') || raw.startsWith('deleted file') || raw.startsWith('rename ')) {
        rows.push({ kind: 'meta', text: raw })
      }
      continue
    }
    if (raw.startsWith('\\')) {
      rows.push({ kind: 'meta', text: raw })
    } else if (raw.startsWith('+')) {
      rows.push({ kind: 'add', text: raw.slice(1), newLine: newLine++ })
    } else if (raw.startsWith('-')) {
      rows.push({ kind: 'remove', text: raw.slice(1), oldLine: oldLine++ })
    } else if (raw.startsWith(' ')) {
      rows.push({ kind: 'context', text: raw.slice(1), oldLine: oldLine++, newLine: newLine++ })
    } else if (raw.length > 0) {
      rows.push({ kind: 'meta', text: raw })
    }
  }
  return rows
}

export function gitStatusBadge(file: GitChangedFile): { label: string; tone: 'add' | 'modify' | 'delete' | 'rename' } {
  if (file.untracked || file.status === 'A') return { label: file.untracked ? 'U' : 'A', tone: 'add' }
  if (file.status === 'D') return { label: 'D', tone: 'delete' }
  if (file.status === 'R' || file.status === 'C') return { label: file.status, tone: 'rename' }
  return { label: file.status || 'M', tone: 'modify' }
}

export function partitionGitFiles(files: GitChangedFile[]) {
  const staged = files.filter(file => file.staged)
  const unstaged = files.filter(file => file.unstaged || file.untracked)
  return { staged, unstaged }
}
