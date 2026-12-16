import type { ApprovalMode } from './api'

export type ScheduleKind = 'HOURLY' | 'DAILY' | 'WEEKDAYS' | 'WEEKLY' | 'CUSTOM' | 'MANUAL'
export interface Automation {
  id: string; name: string; prompt: string; workspaceId: string; modelProfileId: string; reasoningEffort: string | null
  scheduleKind: ScheduleKind; scheduleTime: string; scheduleWeekday: number; cron: string
  allowCommands: boolean; approvalMode: ApprovalMode; enabled: boolean; nextRunAt: string | null; createdAt: string; revision: number
  flowId: string
}
export interface AutomationExecution {
  id: string; automationId: string; trigger: 'SCHEDULED' | 'CATCH_UP' | 'MANUAL'; scheduledFor: string | null; startedAt: string
  status: 'STARTED' | 'SKIPPED' | 'FAILED'; detail: string; sessionId: string | null; runId: string | null; runStatus: string | null
  flowId?: string | null; flowItemId?: string | null; flowItemStatus?: string | null
}
export type AutomationDraft = Omit<Automation, 'id' | 'nextRunAt' | 'createdAt'>

export const scheduleOptions: { value: ScheduleKind; label: string }[] = [
  { value: 'DAILY', label: '每天' }, { value: 'WEEKDAYS', label: '工作日' }, { value: 'WEEKLY', label: '每周' },
  { value: 'HOURLY', label: '每小时' }, { value: 'CUSTOM', label: '自定义 cron' }, { value: 'MANUAL', label: '仅手动运行' },
]
export const weekdays = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

export function emptyDraft(workspaceId = '', modelProfileId = 'default'): AutomationDraft {
  return { revision: 0, name: '', prompt: '', workspaceId, modelProfileId, reasoningEffort: null, scheduleKind: 'DAILY',
    scheduleTime: '09:00', scheduleWeekday: 1, cron: '', allowCommands: false, approvalMode: 'MANUAL', enabled: true, flowId: '' }
}

export const automationTemplates = [
  { name: '每日变更摘要', icon: 'branch', scheduleKind: 'WEEKDAYS', scheduleTime: '09:00', scheduleWeekday: 1,
    prompt: '只读查看当前工作区已暂存和未暂存的改动，按模块归纳变化，列出值得关注的风险和相关文件。' },
  { name: '每周测试回顾', icon: 'scan', scheduleKind: 'WEEKLY', scheduleTime: '16:00', scheduleWeekday: 5,
    prompt: '对照当前工作区的核心代码与现有测试，列出缺少测试的关键路径，按风险排序并给出具体用例。不要修改文件。' },
  { name: '提交前检查', icon: 'check', scheduleKind: 'MANUAL', scheduleTime: '09:00', scheduleWeekday: 1,
    prompt: '审阅工作区中已暂存和未暂存的改动，检查潜在缺陷和遗漏的边界条件，给出文件位置。不要修改文件或提交。' },
] as const

/** 模板只预填任务内容和时间，沿用新任务的权限与当前工作区。 */
export function templateDraft(template: typeof automationTemplates[number], workspaceId: string, profileId: string): AutomationDraft {
  const { name, prompt, scheduleKind, scheduleTime, scheduleWeekday } = template
  return { ...emptyDraft(workspaceId, profileId), name, prompt, scheduleKind, scheduleTime, scheduleWeekday }
}

/** 列表与详情中展示的调度说明。 */
export function scheduleLabel(value: Pick<Automation, 'scheduleKind' | 'scheduleTime' | 'scheduleWeekday' | 'cron'>) {
  switch (value.scheduleKind) {
    case 'HOURLY': return `每小时第 ${Number(value.scheduleTime.slice(3))} 分`
    case 'DAILY': return `每天 ${value.scheduleTime}`
    case 'WEEKDAYS': return `工作日 ${value.scheduleTime}`
    case 'WEEKLY': return `每${weekdays[value.scheduleWeekday] ?? ''} ${value.scheduleTime}`
    case 'CUSTOM': return `cron ${value.cron}`
    default: return '仅手动运行'
  }
}

export const triggerLabel = (trigger: AutomationExecution['trigger']) => ({ SCHEDULED: '按计划', CATCH_UP: '补跑', MANUAL: '手动' })[trigger]

/** 合并触发状态与运行或流水线状态，返回展示文案与语气。 */
export function executionState(
  value: Pick<AutomationExecution, 'status' | 'runStatus' | 'flowItemId' | 'flowItemStatus'>,
): { label: string; tone: 'active' | 'waiting' | 'success' | 'muted' | 'danger' } {
  if (value.status === 'SKIPPED') return { label: '已跳过', tone: 'muted' }
  if (value.status === 'FAILED') return { label: '触发失败', tone: 'danger' }
  if (value.flowItemId) {
    switch (value.flowItemStatus) {
      case 'RUNNING': return { label: '流转中', tone: 'active' }
      case 'WAITING': return { label: '待你处理', tone: 'waiting' }
      case 'COMPLETED': return { label: '已完成', tone: 'success' }
      case 'STOPPED': return { label: '已停止', tone: 'muted' }
      case 'FAILED': return { label: '流转失败', tone: 'danger' }
      default: return { label: '事项已删除', tone: 'muted' }
    }
  }
  switch (value.runStatus) {
    case 'QUEUED': case 'RUNNING': case 'CANCELLING': return { label: '运行中', tone: 'active' }
    case 'COMPLETED': return { label: '已完成', tone: 'success' }
    case 'CANCELLED': return { label: '已停止', tone: 'muted' }
    case 'TIMED_OUT': return { label: '已超时', tone: 'danger' }
    case 'FAILED': case 'INTERRUPTED': return { label: '运行失败', tone: 'danger' }
    default: return { label: '会话已删除', tone: 'muted' }
  }
}

export function formatTime(value: string | null) {
  if (!value) return '—'
  return new Date(value).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}
