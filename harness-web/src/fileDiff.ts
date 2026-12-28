import { structuredPatch } from 'diff'

export interface DiffRow { kind: 'context' | 'add' | 'remove' | 'note'; text: string; before?: number; after?: number; block?: number }
export interface ReviewBlock { oldStart: number; oldEnd: number; newStart: number; newEnd: number }
export interface ReviewComment { path: string; changeId: string; location: string; snippet: string; message: string }

// 直接按服务端块边界显示，重复行场景下勾选的块与实际落盘的块保持一致。
export function blockRows(before: string, after: string, blocks: ReviewBlock[]): DiffRow[] | null {
  const oldLines = before.split(/(?<=\n)/)
  const newLines = after.split(/(?<=\n)/)
  const rows: DiffRow[] = []
  // 行号只对应源文件与完整提案，末尾换行单列提示。
  function line(kind: DiffRow['kind'], raw: string, before?: number, after?: number) {
    rows.push({ kind, text: raw.replace(/\r?\n$/, ''), before, after })
    if (!raw.endsWith('\n')) rows.push({ kind: 'note', text: '文件末尾无换行' })
  }
  let prevEnd = 0
  for (let index = 0; index < blocks.length; index++) {
    const { oldStart, oldEnd, newStart, newEnd } = blocks[index]!
    const head = Math.max(prevEnd, oldStart - 3)
    if (head > prevEnd) rows.push({ kind: 'note', text: '…' })
    for (let i = head; i < oldStart; i++) line('context', oldLines[i]!, i + 1, newStart - oldStart + i + 1)
    rows.push({ kind: 'note', text: '修改 ' + (index + 1), block: index })
    for (let i = oldStart; i < oldEnd; i++) line('remove', oldLines[i]!, i + 1)
    for (let i = newStart; i < newEnd; i++) line('add', newLines[i]!, undefined, i + 1)
    const tail = Math.min(blocks[index + 1]?.oldStart ?? oldLines.length, oldEnd + 3)
    for (let i = oldEnd; i < tail; i++) line('context', oldLines[i]!, i + 1, newEnd - oldEnd + i + 1)
    prevEnd = tail
    if (rows.length > 2500) return null
  }
  return rows
}

// 同一轮可跨文件汇总，代码位置基于原提案，提醒后续任务重新核实磁盘版本。
export function reviewPrompt(comments: ReviewComment[]): string {
  const body = comments.filter(item => item.message.trim()).map(item =>
    JSON.stringify({ 文件: item.path, 提案: item.changeId, 位置: item.location, 原文: item.snippet, 意见: item.message.trim() }))
  return body.length ? ['请根据以下行内批注继续修改。先核对文件现状，原提案行号仅供定位，保留无关改动。', ...body].join('\n') : ''
}

// 整组只剩最后一份待审或全部应用时才允许显式续验。
export function verificationAction(changes: { status: string; blockStates: string; decidedBy: string | null }[]) {
  if (!changes.length || !changes.some(item => item.decidedBy == null)
    || changes.some(item => item.blockStates || !['PENDING', 'APPLIED'].includes(item.status))) return null
  const count = changes.filter(item => item.status === 'PENDING').length
  return count === 0 ? 'verify' : count === 1 ? 'apply' : null
}

export function fileDiff(before: string | null, after: string): DiffRow[] | null {
  const patch = structuredPatch('before', 'after', before ?? '', after, undefined, undefined,
    { context: 3, timeout: 80, maxEditLength: 20000 })
  if (!patch) return null
  const rows: DiffRow[] = []
  for (const hunk of patch.hunks) {
    let oldLine = hunk.oldStart, newLine = hunk.newStart
    rows.push({ kind: 'note', text: `@@ -${hunk.oldStart},${hunk.oldLines} +${hunk.newStart},${hunk.newLines} @@` })
    for (const line of hunk.lines) {
      if (line.startsWith('\\')) { rows.push({ kind: 'note', text: '文件末尾无换行' }); continue }
      const kind = line[0] === '+' ? 'add' : line[0] === '-' ? 'remove' : 'context'
      rows.push({ kind, text: line.slice(1).replace(/\r$/, ''),
        before: kind === 'add' ? undefined : oldLine++, after: kind === 'remove' ? undefined : newLine++ })
      if (rows.length > 2500) return null
    }
  }
  return rows
}
