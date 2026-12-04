<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type WorktreeMutation, type WorktreeView } from './api'
import { validateWorktreeBranchName, worktreeBadgeLabel, worktreeStatusSummary } from './worktree'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  sessionId: string
  view: WorktreeView | null
  loading: boolean
  disabled: boolean
}>()

const emit = defineEmits<{
  changed: [mutation: WorktreeMutation]
  refresh: []
  openGit: []
}>()

const root = ref<HTMLElement>()
const open = ref(false)
const busy = ref(false)
const error = ref('')
const branchName = ref('')
const baseRef = ref('')
const deleteBranch = ref(false)
const forceRemove = ref(false)
const copied = ref(false)
let copyTimer: number | undefined

const visible = computed(() => !!props.sessionId && !!props.view && (props.view.enabled || props.view.eligible))
const badgeLabel = computed(() => worktreeBadgeLabel(props.view))
const statusText = computed(() => worktreeStatusSummary(props.view?.status ?? null))
const branchValidationError = computed(() => branchName.value.trim() ? validateWorktreeBranchName(branchName.value) : '')
const isDirty = computed(() => (props.view?.status?.dirtyCount ?? 0) > 0)
const isMissing = computed(() => !!props.view?.enabled && props.view.status?.exists === false)

function syncDefaults() {
  if (!props.view) return
  if (!props.view.enabled) {
    branchName.value = props.view.suggestedBranch || ''
    baseRef.value = props.view.currentBranch || ''
  }
  deleteBranch.value = false
  forceRemove.value = false
  error.value = ''
}

watch(() => props.sessionId, () => {
  open.value = false
  error.value = ''
  copied.value = false
})

watch(() => props.view, () => {
  if (!open.value) syncDefaults()
})

function toggle() {
  if (open.value) {
    open.value = false
    return
  }
  syncDefaults()
  open.value = true
  emit('refresh')
}

async function enableWorktree() {
  if (!props.sessionId || busy.value || props.disabled) return
  const candidate = branchName.value.trim() || props.view?.suggestedBranch || ''
  const invalid = validateWorktreeBranchName(candidate)
  if (invalid) { error.value = invalid; return }
  busy.value = true
  error.value = ''
  try {
    const result = await api<WorktreeMutation>(`/sessions/${props.sessionId}/worktree`, {
      branchName: candidate,
      baseRef: baseRef.value.trim() || undefined,
    })
    emit('changed', result)
    open.value = false
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '开启 Git Worktree 隔离失败'
  } finally {
    busy.value = false
  }
}

async function removeWorktree() {
  if (!props.sessionId || busy.value || props.disabled) return
  busy.value = true
  error.value = ''
  try {
    const result = await api<WorktreeMutation>(`/sessions/${props.sessionId}/worktree/remove`, {
      force: forceRemove.value,
      deleteBranch: deleteBranch.value,
    })
    emit('changed', result)
    open.value = false
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '移除 Git Worktree 失败'
  } finally {
    busy.value = false
  }
}

async function copyPath() {
  const path = props.view?.worktree?.worktreePath
  if (!path) return
  try {
    await navigator.clipboard.writeText(path)
    copied.value = true
    clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => { copied.value = false }, 1600)
  } catch { /* 剪贴板不可用时静默忽略 */ }
}

function onPointerDown(event: PointerEvent) {
  if (!open.value) return
  if (!root.value?.contains(event.target as Node)) open.value = false
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && open.value && !busy.value) {
    event.preventDefault()
    open.value = false
  }
}

onMounted(() => {
  document.addEventListener('pointerdown', onPointerDown)
  document.addEventListener('keydown', onKeydown)
})

onUnmounted(() => {
  clearTimeout(copyTimer)
  document.removeEventListener('pointerdown', onPointerDown)
  document.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <div v-if="visible" ref="root" class="worktree-control">
    <button
      type="button"
      class="worktree-trigger"
      :class="{ active: view?.enabled, warning: isMissing }"
      :aria-expanded="open"
      aria-haspopup="dialog"
      :title="view?.enabled ? `Git Worktree 隔离：${badgeLabel}（${statusText}）` : '开启 Git Worktree 隔离'"
      @click="toggle"
    >
      <UiIcon name="branch" :size="14" />
      <span class="worktree-trigger-label">{{ badgeLabel }}</span>
      <span v-if="view?.enabled && isMissing" class="worktree-pill-warn">缺失</span>
      <span v-else-if="view?.enabled && isDirty" class="worktree-pill-dirty">{{ view.status?.dirtyCount }}</span>
    </button>

    <Transition name="ui-pop">
    <div v-if="open && view" class="worktree-popover" role="dialog" aria-label="Git Worktree 隔离管理">
      <template v-if="view.enabled && view.worktree">
        <div class="worktree-popover-head">
          <div class="worktree-popover-title">
            <UiIcon name="branch" :size="15" />
            <strong>Worktree 隔离中</strong>
          </div>
          <button type="button" class="icon-button" :disabled="loading || busy" aria-label="刷新 Worktree 状态" title="刷新状态" @click="emit('refresh')">
            <UiIcon :class="{ 'is-spinning': loading }" name="refresh" :size="14" />
          </button>
        </div>

        <dl class="worktree-meta">
          <div>
            <dt>分支</dt>
            <dd>
              <code>{{ view.status?.branch || view.worktree.branchName }}</code>
              <span v-if="view.status?.headCommit" class="worktree-sha">{{ view.status.headCommit }}</span>
            </dd>
          </div>
          <div>
            <dt>基准</dt>
            <dd><code>{{ view.worktree.baseRef }}</code></dd>
          </div>
          <div>
            <dt>状态</dt>
            <dd :class="{ 'text-warn': isDirty || isMissing }">{{ statusText }}</dd>
          </div>
          <div>
            <dt>目录</dt>
            <dd class="worktree-path-row">
              <code class="worktree-path" :title="view.worktree.worktreePath">{{ view.worktree.worktreePath }}</code>
              <button type="button" class="worktree-copy" :title="copied ? '已复制' : '复制路径'" @click="copyPath">
                <UiIcon :name="copied ? 'check' : 'copy'" :size="13" />
              </button>
            </dd>
          </div>
        </dl>

        <div class="worktree-quick-actions">
          <button type="button" class="worktree-secondary-button" @click="open = false; emit('openGit')">查看变更 / 提交与合并</button>
        </div>

        <div class="worktree-remove-box">
          <label class="worktree-check">
            <input v-model="deleteBranch" type="checkbox" :disabled="busy || disabled" />
            <span>同时删除本地分支 <code>{{ view.worktree.branchName }}</code></span>
          </label>
          <label class="worktree-check">
            <input v-model="forceRemove" type="checkbox" :disabled="busy || disabled" />
            <span>强制移除（丢弃未提交改动 / 未合并提交）</span>
          </label>
          <p v-if="error" class="worktree-error" role="alert">{{ error }}</p>
          <button
            type="button"
            class="worktree-danger-button"
            :disabled="busy || disabled"
            @click="removeWorktree"
          >
            {{ busy ? '正在移除…' : '移除 Worktree 并回到主目录' }}
          </button>
          <p v-if="disabled" class="worktree-hint">任务运行期间无法变更 Worktree。</p>
        </div>
      </template>

      <template v-else>
        <div class="worktree-popover-head">
          <div class="worktree-popover-title">
            <UiIcon name="branch" :size="15" />
            <strong>开启 Git Worktree 隔离</strong>
          </div>
        </div>
        <p class="worktree-desc">为当前会话创建独立的工作目录与本地分支，并行修改代码不会污染主工作区。</p>
        <form class="worktree-form" @submit.prevent="enableWorktree">
          <label class="worktree-field">
            <span>新分支名称</span>
            <input v-model="branchName" type="text" :placeholder="view.suggestedBranch" :disabled="busy || disabled" autocomplete="off" />
          </label>
          <label class="worktree-field">
            <span>基准分支或提交</span>
            <input v-model="baseRef" type="text" :placeholder="view.currentBranch || 'HEAD'" :disabled="busy || disabled" autocomplete="off" />
          </label>
          <p v-if="branchValidationError || error" class="worktree-error" role="alert">{{ branchValidationError || error }}</p>
          <button
            type="submit"
            class="worktree-primary-button"
            :disabled="busy || disabled || !!branchValidationError"
          >
            {{ busy ? '正在创建 Worktree…' : '创建并切换到 Worktree' }}
          </button>
          <p v-if="disabled" class="worktree-hint">任务运行期间无法开启 Worktree。</p>
        </form>
      </template>
    </div>
    </Transition>
  </div>
</template>

<style scoped>
.worktree-control {
  position: relative;
}
.worktree-trigger {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  min-height: 30px;
  max-width: 210px;
  padding: 0 9px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--subtle);
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
}
.worktree-trigger:hover {
  border-color: var(--border-strong);
  background: var(--surface);
  color: var(--text);
  box-shadow: var(--card-shadow);
}
.worktree-trigger.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 32%, transparent);
  color: var(--accent);
}
.worktree-trigger.warning {
  color: var(--danger);
  border-color: color-mix(in srgb, var(--danger) 35%, transparent);
}
.worktree-trigger-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.worktree-pill-dirty,
.worktree-pill-warn {
  padding: 0 5px;
  border-radius: 999px;
  font-size: 10.5px;
  line-height: 16px;
  font-weight: 600;
}
.worktree-pill-dirty {
  background: color-mix(in srgb, var(--accent) 18%, transparent);
  color: var(--accent);
}
.worktree-pill-warn {
  background: color-mix(in srgb, var(--danger) 15%, transparent);
  color: var(--danger);
}
.worktree-popover {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  width: 340px;
  max-width: calc(100vw - 24px);
  max-height: calc(100dvh - 80px);
  overflow-y: auto;
  padding: 14px;
  border: 0.5px solid var(--border-strong);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--popover-shadow);
  z-index: 60;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.worktree-popover-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.worktree-popover-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text);
}
.worktree-desc {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--muted);
}
.worktree-meta {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
  font-size: 12px;
}
.worktree-meta > div {
  display: grid;
  grid-template-columns: 44px minmax(0, 1fr);
  gap: 8px;
  align-items: center;
}
.worktree-meta dt {
  color: var(--muted);
}
.worktree-meta dd {
  margin: 0;
  color: var(--text);
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.worktree-meta code {
  font-family: var(--mono);
  font-size: 11.5px;
  background: var(--subtle);
  padding: 1px 5px;
  border-radius: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.worktree-sha {
  font-family: var(--mono);
  font-size: 11px;
  color: var(--muted);
  flex-shrink: 0;
}
.worktree-path-row {
  justify-content: space-between;
}
.worktree-path {
  flex: 1;
  min-width: 0;
}
.worktree-copy {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  min-height: 24px;
  padding: 0;
  border: 0.5px solid var(--border);
  border-radius: 6px;
  background: var(--subtle);
  color: var(--muted);
  cursor: pointer;
  flex-shrink: 0;
}
.worktree-copy:hover {
  color: var(--text);
  border-color: var(--border-strong);
}
.text-warn {
  color: var(--warning, #b45309);
}
.worktree-quick-actions {
  display: flex;
}
.worktree-secondary-button {
  width: 100%;
  min-height: 30px;
  height: 30px;
  padding: 0 10px;
  border: 0.5px solid color-mix(in srgb, var(--accent) 34%, var(--border));
  border-radius: var(--radius-md);
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.worktree-secondary-button:hover {
  border-color: var(--accent);
}
.worktree-remove-box {
  padding-top: 10px;
  border-top: 0.5px solid var(--border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.worktree-check {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 12px;
  color: var(--text);
  cursor: pointer;
}
.worktree-check input {
  margin-top: 2px;
}
.worktree-check code {
  font-family: var(--mono);
  font-size: 11px;
}
.worktree-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.worktree-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--muted);
}
.worktree-field input {
  width: 100%;
  box-sizing: border-box;
  height: 32px;
  padding: 0 9px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--subtle);
  color: var(--text);
  font-family: var(--mono);
  font-size: 12px;
}
.worktree-field input:focus {
  outline: none;
  border-color: var(--accent);
  background: var(--surface);
}
.worktree-primary-button,
.worktree-danger-button {
  min-height: 32px;
  height: 32px;
  padding: 0 12px;
  border-radius: var(--radius-md);
  font-size: var(--font-caption);
  font-weight: 500;
  cursor: pointer;
}
.worktree-primary-button {
  border: none;
  background: var(--accent);
  color: var(--on-accent);
}
.is-spinning {
  animation: spin .8s linear infinite;
}
.worktree-primary-button:disabled,
.worktree-danger-button:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.worktree-danger-button {
  border: 0.5px solid color-mix(in srgb, var(--danger) 42%, transparent);
  background: color-mix(in srgb, var(--danger) 8%, transparent);
  color: var(--danger);
}
.worktree-danger-button:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 14%, transparent);
}
.worktree-error {
  margin: 0;
  font-size: 12px;
  line-height: 1.45;
  color: var(--danger);
}
.worktree-hint {
  margin: 0;
  font-size: 11.5px;
  color: var(--muted);
}
</style>
