// eslint-disable-next-line no-control-regex
const ANSI_ESCAPE = /\u001b\[[0-9;?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g

/** 清理终端控制字符（ANSI 颜色/光标转义序列），避免命令输出出现乱码。 */
export function stripAnsi(text: string): string {
  return text ? text.replace(ANSI_ESCAPE, '') : ''
}

export interface FilteredCommandOutput {
  text: string
  totalLines: number
  matchedLines: number
  hiddenLines: number
}

/** 按关键词过滤命令输出行，并在未展开时默认截取尾部若干行便于直接看到结果与报错。 */
export function formatCommandOutput(
  raw: string,
  options: { query?: string; expanded?: boolean; maxTailLines?: number } = {},
): FilteredCommandOutput {
  const cleaned = stripAnsi(raw)
  if (!cleaned) return { text: '', totalLines: 0, matchedLines: 0, hiddenLines: 0 }
  const lines = cleaned.split(/\r?\n/)
  const totalLines = lines.length
  const q = (options.query || '').trim().toLocaleLowerCase()
  const matched = q ? lines.filter(line => line.toLocaleLowerCase().includes(q)) : lines
  const matchedLines = matched.length
  const maxTail = options.maxTailLines ?? 120
  if (!options.expanded && !q && matched.length > maxTail) {
    const hiddenLines = matched.length - maxTail
    return { text: matched.slice(-maxTail).join('\n'), totalLines, matchedLines, hiddenLines }
  }
  return { text: matched.join('\n'), totalLines, matchedLines, hiddenLines: 0 }
}

/** 将项目模板展开到输入框中：若用户已在 /命令 后输入补充内容，则替换 $ARGUMENTS / {{input}} 或拼接到末尾。 */
export function expandPromptTemplate(currentInput: string, templateContent: string): { text: string; caret: number } {
  const spaceIdx = currentInput.search(/\s/)
  const trailing = spaceIdx >= 0 ? currentInput.slice(spaceIdx).trim() : ''
  const body = templateContent.trim()
  let expanded: string
  if (body.includes('$ARGUMENTS') || body.includes('{{input}}')) {
    expanded = body.replaceAll('$ARGUMENTS', trailing).replaceAll('{{input}}', trailing).trim()
  } else {
    expanded = trailing ? `${body}\n\n${trailing}` : body
  }
  return { text: expanded, caret: expanded.length }
}
