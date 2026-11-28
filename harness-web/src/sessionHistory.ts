import type { Run } from './api'

/** 计算回退检查点将被移除的对话轮数。 */
export function countRewindRuns(runs: Pick<Run, 'id'>[], targetRunId: string, inclusive: boolean): number {
  const index = runs.findIndex(run => run.id === targetRunId)
  if (index < 0) return 0
  const startRemove = inclusive ? index : index + 1
  return Math.max(0, runs.length - startRemove)
}

/** 生成分叉会话默认标题，保持 100 字符上限。 */
export function defaultForkTitle(originTitle: string): string {
  const suffix = '（分支）'
  const base = originTitle.trim() || '新会话'
  const maxBase = 100 - suffix.length
  return (base.length > maxBase ? base.slice(0, maxBase) : base) + suffix
}
