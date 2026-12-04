<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  api,
  type GitChangedFile,
  type GitCommitResponse,
  type GitFileDiff,
  type SessionGitStatus,
  type WorktreeMergeResponse,
  type WorktreeMutation,
} from './api'
import { gitStatusBadge, parseUnifiedDiff, partitionGitFiles } from './gitChanges'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  sessionId: string
  workspace: string
  changeRevision: number
  disabled: boolean
}>()

const emit = defineEmits<{
  worktreeChanged: [mutation: WorktreeMutation]
}>()

const status = ref<SessionGitStatus | null>(null)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')

const selected = ref<{ path: string; staged: boolean } | null>(null)
const diff = ref<GitFileDiff | null>(null)
const diffLoading = ref(false)
const diffError = ref('')

const commitMessage = ref('')
const confirmDiscardPath = ref('')
const removeWorktreeAfterMerge = ref(true)
const deleteBranchAfterMerge = ref(true)
const splitRef = ref<HTMLElement>()
const splitPercent = ref(42)
const splitDragging = ref(false)
const wrapDiff = ref(false)

function startSplitResize(event: PointerEvent) {
  splitDragging.value = true
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
}
function onSplitResizeMove(event: PointerEvent) {
  if (!splitDragging.value || !splitRef.value) return
  const rect = splitRef.value.getBoundingClientRect()
  if (rect.height <= 0) return
  const pct = ((event.clientY - rect.top) / rect.height) * 100
  splitPercent.value = Math.max(18, Math.min(72, Math.round(pct)))
}
function stopSplitResize(event: PointerEvent) {
  if (!splitDragging.value) return
  splitDragging.value = false
  try { (event.currentTarget as HTMLElement).releasePointerCapture(event.pointerId) } catch { /* ignore */ }
}

let statusSeq = 0
let diffSeq = 0

const groups = computed(() => partitionGitFiles(status.value?.files ?? []))
const diffRows = computed(() => parseUnifiedDiff(diff.value?.patch ?? ''))
const totalDirty = computed(() => status.value?.files.length ?? 0)
const hasStaged = computed(() => groups.value.staged.length > 0)

async function loadStatus() {
  if (!props.sessionId) { status.value = null; return }
  const seq = ++statusSeq
  loading.value = true
  error.value = ''
  try {
    const next = await api<SessionGitStatus>(`/sessions/${props.sessionId}/git/status`)
    if (seq !== statusSeq) return
    status.value = next
    if (selected.value) {
      const stillExists = next.files.some(
        f => f.path === selected.value?.path && (selected.value.staged ? f.staged : (f.unstaged || f.untracked)),
      )
      if (stillExists) void openDiff(selected.value.path, selected.value.staged)
      else { selected.value = null; diff.value = null }
    }
  } catch (cause) {
    if (seq === statusSeq) error.value = cause instanceof Error ? cause.message : '读取 Git 状态失败'
  } finally {
    if (seq === statusSeq) loading.value = false
  }
}

async function openDiff(path: string, staged: boolean) {
  selected.value = { path, staged }
  const seq = ++diffSeq
  diffLoading.value = true
  diffError.value = ''
  try {
    const data = await api<GitFileDiff>(
      `/sessions/${props.sessionId}/git/diff?path=${encodeURIComponent(path)}&staged=${staged}`,
    )
    if (seq === diffSeq) diff.value = data
  } catch (cause) {
    if (seq === diffSeq) { diff.value = null; diffError.value = cause instanceof Error ? cause.message : '读取差异失败' }
  } finally {
    if (seq === diffSeq) diffLoading.value = false
  }
}

async function stagePaths(paths: string[], all = false) {
  if (busy.value || props.disabled) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    status.value = await api<SessionGitStatus>(`/sessions/${props.sessionId}/git/stage`, { paths, all })
    if (selected.value) void loadStatus()
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '暂存失败' }
  finally { busy.value = false }
}

async function unstagePaths(paths: string[], all = false) {
  if (busy.value || props.disabled) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    status.value = await api<SessionGitStatus>(`/sessions/${props.sessionId}/git/unstage`, { paths, all })
    if (selected.value) void loadStatus()
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '取消暂存失败' }
  finally { busy.value = false }
}

async function discardFile(path: string) {
  if (busy.value || props.disabled) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    status.value = await api<SessionGitStatus>(`/sessions/${props.sessionId}/git/discard`, { path })
    confirmDiscardPath.value = ''
    if (selected.value?.path === path) { selected.value = null; diff.value = null }
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '丢弃改动失败' }
  finally { busy.value = false }
}

async function submitCommit() {
  if (busy.value || props.disabled || !commitMessage.value.trim()) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const res = await api<GitCommitResponse>(`/sessions/${props.sessionId}/git/commit`, {
      message: commitMessage.value.trim(),
      stageAll: !hasStaged.value,
    })
    status.value = res.status
    commitMessage.value = ''
    selected.value = null; diff.value = null
    notice.value = `已提交 ${res.commit.sha}：${res.commit.summary}`
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '提交失败' }
  finally { busy.value = false }
}

async function mergeWorktree() {
  if (busy.value || props.disabled || !status.value?.worktree) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const res = await api<WorktreeMergeResponse>(`/sessions/${props.sessionId}/worktree/merge`, {
      removeWorktree: removeWorktreeAfterMerge.value,
      deleteBranch: removeWorktreeAfterMerge.value && deleteBranchAfterMerge.value,
    })
    notice.value = res.merge.message
    emit('worktreeChanged', { session: res.session, worktree: res.worktree })
    await loadStatus()
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '合并分支失败' }
  finally { busy.value = false }
}

function fileName(path: string) {
  const idx = path.lastIndexOf('/')
  return idx >= 0 ? path.slice(idx + 1) : path
}

function dirName(path: string) {
  const idx = path.lastIndexOf('/')
  return idx >= 0 ? path.slice(0, idx) : ''
}

function fileBadge(file: GitChangedFile) {
  return gitStatusBadge(file)
}

watch(() => [props.sessionId, props.workspace], () => {
  selected.value = null
  diff.value = null
  confirmDiscardPath.value = ''
  notice.value = ''
  void loadStatus()
}, { immediate: true })

watch(() => props.changeRevision, (next, prev) => {
  if (next > 0 && next !== prev) void loadStatus()
})

defineExpose({ refresh: loadStatus })
</script>

<template>
  <div class="git-panel">
    <div v-if="loading && !status" class="git-empty"><span class="loading-indicator"></span><span>读取 Git 状态…</span></div>
    <p v-else-if="status && !status.isRepo" class="git-empty">{{ status.reason || '当前目录不是 Git 仓库' }}</p>
    <template v-else-if="status">
      <div class="git-summary-bar">
        <span class="git-branch-chip"><UiIcon name="branch" :size="13" /><strong>{{ status.branch }}</strong><small v-if="status.headCommit">{{ status.headCommit }}</small></span>
        <span class="git-dirty-count">{{ totalDirty ? `${totalDirty} 个变更文件` : '工作树干净' }}</span>
      </div>

      <section v-if="status.worktree" class="git-merge-card" aria-label="Worktree 合并回主分支">
        <div class="git-merge-head">
          <span>Worktree → <code>{{ status.worktree.baseRef }}</code></span>
          <span v-if="status.aheadCount > 0" class="git-ahead-badge">领先 {{ status.aheadCount }} 提交</span>
          <span v-else class="git-ahead-muted">暂无新提交</span>
        </div>
        <div class="git-merge-options">
          <label><input v-model="removeWorktreeAfterMerge" type="checkbox" :disabled="busy || disabled" /><span>合并后移除 Worktree 并回到主目录</span></label>
          <label v-if="removeWorktreeAfterMerge"><input v-model="deleteBranchAfterMerge" type="checkbox" :disabled="busy || disabled" /><span>同时删除分支 <code>{{ status.worktree.branchName }}</code></span></label>
        </div>
        <button
          type="button"
          class="git-merge-btn"
          :disabled="busy || disabled || totalDirty > 0 || status.aheadCount === 0"
          :title="totalDirty > 0 ? '请先提交未提交改动后再合并' : status.aheadCount === 0 ? '当前分支暂无领先提交' : '合并回主工作区基准分支'"
          @click="mergeWorktree"
        >
          {{ busy ? '正在合并…' : `合并到 ${status.worktree.baseRef}` }}
        </button>
      </section>

      <p v-if="notice" class="git-notice" role="status">{{ notice }}</p>
      <p v-if="error" class="git-error" role="alert">{{ error }}</p>

      <div v-if="totalDirty > 0" class="git-commit-box">
        <textarea
          v-model="commitMessage"
          rows="2"
          placeholder="输入提交说明（Ctrl/Cmd + Enter 提交）…"
          :disabled="busy || disabled"
          @keydown.ctrl.enter.prevent="submitCommit"
          @keydown.meta.enter.prevent="submitCommit"
        ></textarea>
        <div class="git-commit-actions">
          <small>{{ hasStaged ? `提交已暂存的 ${groups.staged.length} 个文件` : `自动暂存并提交全部 ${totalDirty} 个文件` }}</small>
          <button type="button" class="git-commit-btn" :disabled="busy || disabled || !commitMessage.trim()" @click="submitCommit">
            {{ busy ? '提交中…' : hasStaged ? '提交' : '全部提交' }}
          </button>
        </div>
      </div>

      <div ref="splitRef" class="git-split" :class="{ 'has-diff': !!selected }" :style="selected ? { '--git-split-pct': `${splitPercent}%` } : undefined">
        <div class="git-file-lists">
          <section v-if="groups.staged.length" class="git-section">
            <header class="git-section-head">
              <strong>已暂存（{{ groups.staged.length }}）</strong>
              <button type="button" class="git-mini-btn" :disabled="busy || disabled" @click="unstagePaths([], true)">全部取消</button>
            </header>
            <div
              v-for="file in groups.staged"
              :key="`staged:${file.path}`"
              class="git-file-row"
              :class="{ selected: selected?.path === file.path && selected.staged }"
            >
              <button type="button" class="git-file-main" :title="file.path" @click="openDiff(file.path, true)">
                <span class="git-badge" :class="`tone-${fileBadge(file).tone}`">{{ fileBadge(file).label }}</span>
                <span class="git-file-copy">
                  <span class="git-file-name">{{ fileName(file.path) }}</span>
                  <small v-if="dirName(file.path)" class="git-file-dir">{{ dirName(file.path) }}</small>
                </span>
              </button>
              <button type="button" class="git-row-action" title="取消暂存" :disabled="busy || disabled" @click.stop="unstagePaths([file.path])">−</button>
            </div>
          </section>

          <section v-if="groups.unstaged.length" class="git-section">
            <header class="git-section-head">
              <strong>工作区变更（{{ groups.unstaged.length }}）</strong>
              <button type="button" class="git-mini-btn" :disabled="busy || disabled" @click="stagePaths([], true)">全部暂存</button>
            </header>
            <div
              v-for="file in groups.unstaged"
              :key="`unstaged:${file.path}`"
              class="git-file-row"
              :class="{ selected: selected?.path === file.path && !selected.staged }"
            >
              <button type="button" class="git-file-main" :title="file.path" @click="openDiff(file.path, false)">
                <span class="git-badge" :class="`tone-${fileBadge(file).tone}`">{{ fileBadge(file).label }}</span>
                <span class="git-file-copy">
                  <span class="git-file-name">{{ fileName(file.path) }}</span>
                  <small v-if="dirName(file.path)" class="git-file-dir">{{ dirName(file.path) }}</small>
                </span>
              </button>
              <template v-if="confirmDiscardPath === file.path">
                <button type="button" class="git-row-action danger" title="确认丢弃" :disabled="busy || disabled" @click.stop="discardFile(file.path)">确认</button>
                <button type="button" class="git-row-action" title="取消" @click.stop="confirmDiscardPath = ''">取消</button>
              </template>
              <template v-else>
                <button type="button" class="git-row-action" title="暂存" :disabled="busy || disabled" @click.stop="stagePaths([file.path])">+</button>
                <button type="button" class="git-row-action danger" title="丢弃改动" :disabled="busy || disabled" @click.stop="confirmDiscardPath = file.path">↺</button>
              </template>
            </div>
          </section>

          <p v-if="!totalDirty" class="git-clean-note">当前工作区没有任何未提交改动。</p>

          <section v-if="status.recentCommits.length" class="git-section git-commits">
            <header class="git-section-head"><strong>最近提交</strong></header>
            <ul class="git-commit-list">
              <li v-for="item in status.recentCommits" :key="item.sha">
                <code>{{ item.sha }}</code>
                <span class="git-commit-summary" :title="item.summary">{{ item.summary }}</span>
                <small>{{ item.relativeTime }}</small>
              </li>
            </ul>
          </section>
        </div>

        <div
          v-if="selected"
          class="git-split-handle"
          :class="{ dragging: splitDragging }"
          role="separator"
          aria-orientation="horizontal"
          aria-label="调整变更列表与差异预览高度"
          @pointerdown="startSplitResize"
          @pointermove="onSplitResizeMove"
          @pointerup="stopSplitResize"
          @pointercancel="stopSplitResize"
        ></div>

        <section v-if="selected" class="git-diff-pane" :class="{ 'is-loading': diffLoading && !!diff }" aria-label="文件差异预览">
          <header class="git-diff-head">
            <div class="git-diff-title">
              <strong :title="selected.path">{{ fileName(selected.path) }}</strong>
              <small :title="selected.path">{{ dirName(selected.path) ? `${dirName(selected.path)} · ` : '' }}{{ selected.staged ? '已暂存' : '工作区' }}</small>
            </div>
            <div class="git-diff-head-actions">
              <span v-if="diffLoading && diff" class="loading-indicator" aria-label="读取差异中"></span>
              <button type="button" class="git-mini-btn" :class="{ active: wrapDiff }" @click="wrapDiff = !wrapDiff">换行</button>
              <button type="button" class="icon-button" aria-label="关闭差异预览" @click="selected = null; diff = null"><UiIcon name="close" :size="14" /></button>
            </div>
          </header>
          <div v-if="diffLoading && !diff" class="git-empty"><span class="loading-indicator"></span><span>读取差异…</span></div>
          <p v-else-if="diffError" class="git-error" role="alert">{{ diffError }}</p>
          <p v-else-if="diff?.binary" class="git-empty">二进制文件差异，暂不支持文本显示。</p>
          <p v-else-if="diff && !diffRows.length" class="git-empty">该视图下无文本差异。</p>
          <div v-else-if="diff" class="git-diff-viewer" :class="{ 'is-wrap': wrapDiff }" tabindex="0">
            <p v-if="diff.truncated" class="git-diff-truncated">差异内容较大，仅展示前段内容。</p>
            <table>
              <tbody>
                <tr v-for="(row, index) in diffRows" :key="index" :class="`diff-${row.kind}`">
                  <td v-if="row.kind === 'hunk'" colspan="4" class="diff-hunk-cell"><code>{{ row.text }}</code></td>
                  <template v-else>
                    <td class="diff-ln">{{ row.oldLine ?? '' }}</td>
                    <td class="diff-ln">{{ row.newLine ?? '' }}</td>
                    <td class="diff-sign">{{ row.kind === 'add' ? '+' : row.kind === 'remove' ? '−' : '' }}</td>
                    <td class="diff-code"><code>{{ row.text || ' ' }}</code></td>
                  </template>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.git-panel {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  font-size: var(--font-caption);
}
.git-empty {
  padding: 20px 14px;
  color: var(--muted);
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0;
}
.git-summary-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 0.5px solid var(--border);
  background: var(--subtle);
}
.git-branch-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}
.git-branch-chip strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.git-branch-chip small {
  font-family: var(--mono);
  color: var(--muted);
}
.git-dirty-count {
  color: var(--muted);
  flex-shrink: 0;
}
.git-merge-card {
  margin: 10px 12px 0;
  padding: 10px 11px;
  border: 0.5px solid color-mix(in srgb, var(--accent) 30%, var(--border));
  border-radius: var(--radius-md);
  background: var(--accent-soft);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.git-merge-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-weight: 500;
}
.git-merge-head code,
.git-merge-options code {
  font-family: var(--mono);
  font-size: 11px;
}
.git-ahead-badge {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--accent);
  color: var(--on-accent);
  font-size: var(--font-caption);
}
.git-ahead-muted {
  color: var(--muted);
  font-size: 11px;
}
.git-merge-options {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.git-merge-options label {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
}
.git-merge-btn {
  min-height: 30px;
  height: 30px;
  padding: 0 12px;
  border: none;
  border-radius: var(--radius-md);
  background: var(--accent);
  color: var(--on-accent);
  font-size: var(--font-caption);
  font-weight: 500;
  cursor: pointer;
}
.git-merge-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.git-notice {
  margin: 8px 12px 0;
  padding: 7px 9px;
  border-radius: var(--radius-md);
  background: color-mix(in srgb, var(--accent) 12%, transparent);
  color: var(--accent);
}
.git-error {
  margin: 8px 12px 0;
  padding: 7px 9px;
  border-radius: var(--radius-md);
  background: color-mix(in srgb, var(--danger) 10%, transparent);
  color: var(--danger);
}
.git-commit-box {
  padding: 10px 12px;
  border-bottom: 0.5px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.git-commit-box textarea {
  width: 100%;
  box-sizing: border-box;
  resize: vertical;
  min-height: 48px;
  padding: 7px 9px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--subtle);
  color: var(--text);
  font-family: inherit;
  font-size: 12px;
}
.git-commit-box textarea:focus {
  outline: none;
  border-color: var(--accent);
  background: var(--surface);
}
.git-commit-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.git-commit-actions small {
  color: var(--muted);
  font-size: 11px;
}
.git-commit-btn {
  min-height: 28px;
  height: 28px;
  padding: 0 12px;
  border: none;
  border-radius: var(--radius-md);
  background: var(--accent);
  color: var(--on-accent);
  font-size: var(--font-caption);
  font-weight: 500;
  cursor: pointer;
}
.git-commit-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.git-split {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.git-file-lists {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 6px 0;
}
.git-split.has-diff .git-file-lists {
  flex: 0 0 var(--git-split-pct, 42%);
  min-height: 88px;
}
.git-split-handle {
  height: 5px;
  flex-shrink: 0;
  cursor: row-resize;
  background: var(--border);
  background-clip: content-box;
  padding: 2px 0;
  touch-action: none;
  transition: background-color .14s ease;
}
.git-split-handle:hover,
.git-split-handle.dragging {
  background: var(--accent);
  padding: 1px 0;
}
.git-section {
  margin-bottom: 8px;
}
.git-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 12px;
  color: var(--muted);
  font-size: var(--font-caption);
}
.git-mini-btn {
  min-height: 22px;
  height: 22px;
  padding: 0 6px;
  border: 0.5px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--accent);
  font-size: var(--font-caption);
  cursor: pointer;
}
.git-mini-btn.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 30%, transparent);
}
.git-file-row {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px 2px 10px;
}
.git-file-row:hover {
  background: var(--subtle);
}
.git-file-row.selected {
  background: var(--accent-soft);
}
.git-file-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 7px;
  border: none;
  background: transparent;
  color: var(--text);
  text-align: left;
  padding: 4px 2px;
  cursor: pointer;
}
.git-badge {
  width: 17px;
  height: 17px;
  border-radius: 4px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-family: var(--mono);
  font-size: 10.5px;
  font-weight: 700;
  flex-shrink: 0;
}
.tone-add { background: var(--success-bg); color: var(--success); }
.tone-modify { background: var(--warning-bg); color: var(--warning); }
.tone-delete { background: var(--danger-bg); color: var(--danger); }
.tone-rename { background: var(--info-bg); color: var(--info); }
.git-file-copy {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.git-file-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.git-file-dir {
  color: var(--muted);
  font-size: 10.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.git-row-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 0.5px solid var(--border);
  border-radius: 5px;
  background: var(--surface);
  color: var(--muted);
  font-size: var(--font-caption);
  min-width: 24px;
  min-height: 24px;
  height: 24px;
  padding: 0 6px;
  cursor: pointer;
  flex-shrink: 0;
}
.git-row-action:hover:not(:disabled) {
  color: var(--text);
  border-color: var(--border-strong);
}
.git-row-action.danger {
  color: var(--danger);
}
.git-clean-note {
  margin: 8px 12px;
  color: var(--muted);
}
.git-commit-list {
  list-style: none;
  margin: 0;
  padding: 0 12px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.git-commit-list li {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
}
.git-commit-list code {
  font-family: var(--mono);
  font-size: 10.5px;
  color: var(--accent);
  flex-shrink: 0;
}
.git-commit-summary {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.git-commit-list small {
  color: var(--muted);
  font-size: 10.5px;
  flex-shrink: 0;
}
.git-diff-pane {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--code-bg);
}
.git-diff-pane.is-loading .git-diff-viewer {
  opacity: 0.55;
  transition: opacity .14s ease;
}
.git-diff-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px 6px 12px;
  border-bottom: 0.5px solid var(--border);
  background: var(--subtle);
}
.git-diff-title {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.git-diff-title strong,
.git-diff-title small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.git-diff-title small {
  color: var(--muted);
  font-weight: 400;
}
.git-diff-head-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.git-diff-head-actions .icon-button {
  width: 26px;
  height: 26px;
  min-height: 26px;
}
.git-diff-viewer {
  flex: 1;
  min-height: 0;
  overflow: auto;
  font-family: var(--font-mono);
  font-size: var(--font-caption);
  line-height: 1.62;
  tab-size: 4;
}
.git-diff-truncated {
  margin: 6px 12px;
  color: var(--muted);
}
.git-diff-viewer table {
  width: 100%;
  border-collapse: collapse;
}
.git-diff-viewer tr {
  background: var(--code-bg);
}
.git-diff-viewer td {
  padding: 1px 4px;
  vertical-align: top;
  white-space: pre;
}
.git-diff-viewer.is-wrap .diff-code {
  white-space: pre-wrap;
  word-break: break-word;
}
.diff-ln {
  position: sticky;
  left: 0;
  z-index: 1;
  background: inherit;
  width: 34px;
  min-width: 34px;
  text-align: right;
  color: var(--muted);
  user-select: none;
  font-variant-numeric: tabular-nums;
}
.diff-ln + .diff-ln {
  left: 34px;
}
.diff-sign {
  position: sticky;
  left: 68px;
  z-index: 1;
  background: inherit;
  width: 16px;
  min-width: 16px;
  text-align: center;
  user-select: none;
}
.diff-add {
  background: var(--success-bg);
}
.diff-add .diff-sign {
  color: var(--success);
}
.diff-remove {
  background: var(--danger-bg);
}
.diff-remove .diff-sign {
  color: var(--danger);
}
.diff-hunk {
  background: var(--subtle);
  color: var(--accent);
}
.diff-hunk-cell {
  padding: 4px 10px !important;
}
.diff-meta {
  color: var(--muted);
}
</style>
