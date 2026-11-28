import type { WorktreeStatus, WorktreeView } from './api'

const SAFE_BRANCH_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}$/

/** 前端即时校验 Worktree 分支名，与后端 GitWorktreeManager 规则保持一致。 */
export function validateWorktreeBranchName(value: string): string {
  const normalized = value.trim()
  if (!normalized) return '请输入分支名'
  if (normalized.length > 120) return '分支名长度不能超过 120 个字符'
  if (normalized.startsWith('-') || normalized.startsWith('.') || normalized.startsWith('/')) {
    return '分支名不能以 -、. 或 / 开头'
  }
  if (normalized.endsWith('.') || normalized.endsWith('/') || normalized.endsWith('.lock')) {
    return '分支名不能以 .、/ 或 .lock 结尾'
  }
  if (normalized.includes('..') || normalized.includes('//') || normalized.includes('@{') || normalized.includes('\\')) {
    return '分支名不能包含 ..、//、@{ 或反斜杠'
  }
  if (!SAFE_BRANCH_PATTERN.test(normalized)) {
    return '分支名仅支持字母、数字及 . _ / -'
  }
  for (const segment of normalized.split('/')) {
    if (!segment || segment.startsWith('.') || segment.endsWith('.') || segment.endsWith('.lock')) {
      return '分支路径段格式无效'
    }
  }
  return ''
}

export function worktreeBadgeLabel(view: WorktreeView | null): string {
  if (!view?.enabled) return '隔离'
  return view.status?.branch || view.worktree?.branchName || 'Worktree'
}

export function worktreeStatusSummary(status: WorktreeStatus | null): string {
  if (!status) return '状态未知'
  if (!status.exists) return 'Worktree 目录已缺失'
  const parts: string[] = []
  parts.push(status.dirtyCount > 0 ? `${status.dirtyCount} 处未提交改动` : '工作树干净')
  if (status.aheadCount > 0) parts.push(`领先 ${status.aheadCount}`)
  if (status.behindCount > 0) parts.push(`落后 ${status.behindCount}`)
  return parts.join(' · ')
}

/** 优先使用会话当前生效目录（支持 Worktree 隔离路径），未绑定时回退到工作区配置目录。 */
export function resolveExplorerDirectories(rawWorkspace: string, workspaceDirectories: string[] = []): string[] {
  const raw = rawWorkspace.trim()
  if (raw) {
    if (raw.startsWith('[')) {
      try {
        const parsed = JSON.parse(raw)
        if (Array.isArray(parsed)) {
          const valid = parsed.filter((item): item is string => typeof item === 'string' && item.length > 0)
          if (valid.length) return valid
        }
      } catch {
        /* 退回单路径处理 */
      }
    }
    return [raw]
  }
  return workspaceDirectories.filter(Boolean)
}
