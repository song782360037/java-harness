import type { RunStep, ToolExecution } from './api'

export type TimelineItem =
  | { kind: 'reasoning'; key: string; text: string; seconds: number; live: boolean }
  | { kind: 'text'; key: string; text: string }
  | { kind: 'tool'; key: string; tool: ToolExecution }
  | { kind: 'explore'; key: string; tools: ToolExecution[] }
export interface Timeline { items: TimelineItem[]; answer: string }

const exploreTools = new Set(['read_file', 'list_directory', 'find_files', 'search_files', 'git_status', 'git_diff', 'web_search', 'web_fetch'])
export const isBusy = (tool: ToolExecution) => ['PENDING', 'RUNNING'].includes(tool.status)
const seconds = (from: string | null, to: string | null) => from && to ? Math.max(1, Math.round((Date.parse(to) - Date.parse(from)) / 1000)) : 0

/** 连续的只读探索合并为一组，其余工具单独成行；待办更新由进度清单展示，不进入时间线。 */
function pushTool(items: TimelineItem[], tool: ToolExecution) {
  if (tool.name === 'update_todos') return
  const last = items.at(-1)
  if (!exploreTools.has(tool.name)) { items.push({ kind: 'tool', key: tool.callId, tool }); return }
  if (last?.kind === 'explore') last.tools.push(tool)
  else if (last?.kind === 'tool' && exploreTools.has(last.tool.name)) items[items.length - 1] = { kind: 'explore', key: last.key, tools: [last.tool, tool] }
  else items.push({ kind: 'tool', key: tool.callId, tool })
}

/**
 * 按步骤把思考、文本和工具交错排列。结束后最后一步若没有工具，其文本作为回答放在过程之外；
 * 旧记录没有步骤边界，只能把工具放在过程里、整段输出作为回答。
 */
export function buildTimeline(output: string, steps: RunStep[], tools: ToolExecution[], active: boolean): Timeline {
  const items: TimelineItem[] = []
  if (!steps.length) {
    for (const tool of tools) pushTool(items, tool)
    return { items, answer: output }
  }
  let answer = ''
  steps.forEach((step, index) => {
    const last = index === steps.length - 1
    const text = output.slice(step.outputStart, last ? output.length : steps[index + 1].outputStart)
    const stepTools = tools.filter(tool => tool.step === step.step)
    if (step.reasoning.trim()) items.push({ kind: 'reasoning', key: `reasoning-${step.step}`, text: step.reasoning.trim(),
      seconds: seconds(step.startedAt, step.reasoningAt), live: last && active && !text && !stepTools.length })
    if (last && !active && !stepTools.length) answer = text
    else if (text.trim()) items.push({ kind: 'text', key: `text-${step.step}`, text })
    for (const tool of stepTools) pushTool(items, tool)
  })
  // 步骤记录之前发生的工具（理论上不存在）仍需展示，避免丢失。
  for (const tool of tools) if (!steps.some(step => step.step === tool.step)) pushTool(items, tool)
  return { items, answer }
}

const exploreToolsOf = (item: TimelineItem | undefined) => item?.kind === 'explore' ? item.tools : item?.kind === 'tool' && exploreTools.has(item.tool.name) ? [item.tool] : undefined

/** 隐藏已结束的简短思考（10 秒内），并合并因此相邻的只读探索。 */
export function condenseTimeline(items: TimelineItem[]) {
  const result: TimelineItem[] = []
  let hidden = 0
  for (const item of items) {
    if (item.kind === 'reasoning' && !item.live && item.seconds < 10) { hidden++; continue }
    const last = result.at(-1)
    const previous = exploreToolsOf(last), current = exploreToolsOf(item)
    if (previous && current) result[result.length - 1] = { kind: 'explore', key: last!.key, tools: [...previous, ...current] }
    else result.push(item)
  }
  return { items: result, hidden }
}

/** raw 表示未知工具（如插件 MCP 工具），展开时需展示原始参数。 */
export interface ToolLabel { icon: string; verb: string; target: string; raw?: boolean }
function parse(value: string): Record<string, unknown> {
  try { const parsed = JSON.parse(value); return parsed && typeof parsed === 'object' ? parsed : {} } catch { return {} }
}
const text = (value: unknown) => typeof value === 'string' ? value : value === undefined || value === null ? '' : String(value)

/** 把工具名和参数转换为一行可读的动作描述。 */
export function toolLabel(tool: ToolExecution): ToolLabel {
  const args = parse(tool.arguments)
  const path = text(args.path)
  switch (tool.name) {
    case 'external_agent_tool': return { icon: 'puzzle', verb: '调用', target: text(args.title) || '外部工具', raw: true }
    case 'read_file': {
      const range = args.start_line ? `:${text(args.start_line)}${args.end_line ? `-${text(args.end_line)}` : ''}` : ''
      return { icon: 'file', verb: '读取', target: path + range }
    }
    case 'list_directory': return { icon: 'folder', verb: '浏览', target: path || '.' }
    case 'find_files': return { icon: 'search', verb: '查找文件', target: `${text(args.pattern)}${path && path !== '.' ? ` · ${path}` : ''}` }
    case 'search_files': {
      const extras = [args.regex ? '正则' : '', text(args.file_glob)].filter(Boolean).join(' · ')
      const scope = path && path !== '.' ? ` · ${path}` : ''
      return { icon: 'search', verb: '搜索', target: `"${text(args.query)}"${extras ? ` (${extras})` : ''}${scope}` }
    }
    case 'web_search': return { icon: 'globe', verb: '联网搜索', target: text(args.query) }
    case 'web_fetch': return { icon: 'globe', verb: '读取网页', target: text(args.url) }
    case 'git_status': return { icon: 'branch', verb: '查看 Git 状态', target: '' }
    case 'git_diff': return { icon: 'branch', verb: '查看 Git 差异', target: path }
    case 'propose_command': return { icon: 'terminal', verb: '请求运行', target: text(args.command) }
    case 'propose_file_change': return { icon: 'edit', verb: args.operation === 'create' ? '提议新建' : args.operation === 'delete' ? '提议删除' : '提议修改', target: path }
    case 'load_skill': return { icon: 'puzzle', verb: '加载技能', target: text(args.id) }
    case 'read_plugin_resource': return { icon: 'puzzle', verb: '读取插件资源', target: text(args.id) }
    case 'ask_user_question': return { icon: 'chat', verb: '向你提问', target: text(args.question) }
    case 'delegate_task': return { icon: 'branch', verb: `委派 ${text(args.agent) || '子智能体'}`, target: text(args.description) }
    case 'desktop_windows': return { icon: 'monitor', verb: '列出桌面窗口', target: '' }
    case 'desktop_observe': return { icon: 'eye', verb: '观测桌面', target: text(args.app) || text(args.window_title) || text(args.windowTitle) || text(args.window_id) || text(args.windowId) || '当前窗口' }
    case 'desktop_click': {
      const token = text(args.element_token) || text(args.elementToken)
      const x = args.logical_x ?? args.logicalX ?? args.x
      const y = args.logical_y ?? args.logicalY ?? args.y
      const coords = x !== undefined && y !== undefined ? `(${text(x)}, ${text(y)})` : ''
      return { icon: 'monitor', verb: '点击桌面元素', target: token || coords || text(args.target) }
    }
    case 'desktop_type': return { icon: 'edit', verb: '输入桌面文本', target: text(args.element_token) || text(args.elementToken) || text(args.window_id) || text(args.windowId) || '' }
    case 'desktop_key': {
      const keys = Array.isArray(args.keys) ? args.keys.map(text).filter(Boolean).join(' + ') : text(args.keys) || text(args.key)
      return { icon: 'terminal', verb: '发送快捷键', target: keys }
    }
    case 'desktop_scroll': return { icon: 'monitor', verb: args.drag ? '拖拽桌面' : '滚动桌面', target: text(args.window_id) || text(args.windowId) || '' }
    case 'desktop_app': {
      const action = text(args.action)
      const target = text(args.app) || text(args.app_or_window_id) || text(args.appOrWindowId) || text(args.target)
      return { icon: 'monitor', verb: action ? `桌面应用 ${action}` : '管理桌面应用', target }
    }
    case 'browser_tabs': return { icon: 'globe', verb: `浏览器标签 ${text(args.action) || 'list'}`, target: text(args.url) || text(args.tab_id) }
    case 'browser_navigate': return { icon: 'globe', verb: args.action && args.action !== 'goto' ? `浏览器 ${text(args.action)}` : '打开网页', target: text(args.url) || text(args.tab_id) }
    case 'browser_snapshot': return { icon: 'eye', verb: '读取页面快照', target: text(args.root_ref) || text(args.tab_id) || '当前页' }
    case 'browser_screenshot': return { icon: 'image', verb: '截取浏览器画面', target: text(args.ref) || text(args.selector) || (args.full_page ? '整页' : '当前视口') }
    case 'browser_act': {
      const steps = Array.isArray(args.steps)
        ? args.steps.map(step => (step && typeof step === 'object' ? text((step as Record<string, unknown>).action) : '')).filter(Boolean)
        : [text(args.action)].filter(Boolean)
      return { icon: 'globe', verb: '浏览器交互', target: steps.join(' → ') || '页面操作' }
    }
    case 'browser_eval': return { icon: 'code', verb: '执行页面脚本', target: text(args.expression).slice(0, 60) }
    case 'browser_console_network': return { icon: 'terminal', verb: '查看控制台与网络', target: args.only_errors ? '仅错误' : '全部日志' }
    case 'browser_handoff': return { icon: 'shield', verb: '请求人工协助', target: text(args.reason) }
    default: return { icon: 'puzzle', verb: '调用', target: tool.name, raw: true }
  }
}

export interface TodoItem { content: string; status: 'pending' | 'in_progress' | 'completed' }
/** 本次运行最后一次成功提交的待办清单；没有时为空。 */
export function latestTodos(tools: ToolExecution[]): TodoItem[] {
  const latest = tools.filter(tool => tool.name === 'update_todos' && tool.status === 'COMPLETED').at(-1)
  const todos = latest ? parse(latest.arguments).todos : undefined
  return Array.isArray(todos) ? todos.filter((todo): todo is TodoItem => typeof todo?.content === 'string'
    && ['pending', 'in_progress', 'completed'].includes(todo?.status)) : []
}

/** 探索组摘要，例如"已探索 3 个文件，1 次搜索"。 */
export function exploreSummary(tools: ToolExecution[]) {
  const files = new Set(tools.filter(tool => tool.name === 'read_file').map(tool => text(parse(tool.arguments).path))).size
  const count = (name: string) => tools.filter(tool => tool.name === name).length
  const parts = [files && `${files} 个文件`, count('find_files') && `${count('find_files')} 次查找`, count('search_files') && `${count('search_files')} 次搜索`,
    count('list_directory') && `${count('list_directory')} 个目录`, count('git_status') + count('git_diff') && `${count('git_status') + count('git_diff')} 次 Git 查看`,
    count('web_search') + count('web_fetch') && `${count('web_search') + count('web_fetch')} 次联网检索`]
  const failed = tools.filter(tool => tool.status === 'FAILED').length
  return `${tools.some(isBusy) ? '正在探索' : '已探索'} ${parts.filter(Boolean).join('，')}${failed ? `（${failed} 次失败）` : ''}`
}

/** 秒数转为简短中文时长。 */
export function formatDuration(total: number) {
  if (total < 60) return `${Math.max(1, total)} 秒`
  const minutes = Math.floor(total / 60)
  return total % 60 ? `${minutes} 分 ${total % 60} 秒` : `${minutes} 分钟`
}

/** 运行时长：第一步开始到最后一步结束，运行中以当前时间为终点。 */
export function elapsedSeconds(steps: RunStep[], now: number) {
  if (!steps.length) return 0
  const end = steps.at(-1)!.finishedAt
  return Math.max(1, Math.round(((end ? Date.parse(end) : now) - Date.parse(steps[0].startedAt)) / 1000))
}
