<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { effortShortLabel, isActive, type FollowUp, type ModelProfile, type Run, type RunStatus, type SubagentRun } from './api'
import { isImage, type Attachment } from './composer'
import { workspaceSummary } from './workspaces'
import ArtifactCards from './ArtifactCards.vue'
import BrowserApprovals from './BrowserApprovals.vue'
import Commands from './Commands.vue'
import DesktopApprovals from './DesktopApprovals.vue'
import ExternalAgentRequests from './ExternalAgentRequests.vue'
import FileChanges from './FileChanges.vue'
import MemoryUsage from './MemoryUsage.vue'
import PluginRunDetails from './PluginRunDetails.vue'
import Questions from './Questions.vue'
import RunTimeline from './RunTimeline.vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  run: Run
  fresh: boolean
  attachments: Attachment[]
  subagents?: SubagentRun[]
  profiles: ModelProfile[]
  connected: boolean
  sessionWorkspace: string
  sessionLocked: boolean
  commentsDisabled: boolean
  verified: boolean
  ordinary: boolean
  supplements?: FollowUp[]
  forking?: boolean
  toolRevision: number
  stepRevision: number
  changeRevision: number
  commandRevision: number
  questionRevision: number
  desktopApprovalRevision: number
}>()

const emit = defineEmits<{
  freshEnd: []
  timelineLoaded: []
  fork: [run: Run]
  rewind: [run: Run]
  comment: [text: string]
  verify: [runId: string]
  resume: [runId: string]
}>()

const labels: Record<RunStatus, string> = {
  QUEUED: '排队中', RUNNING: '正在执行', CANCELLING: '正在停止', COMPLETED: '已完成',
  CANCELLED: '已停止', FAILED: '执行失败', TIMED_OUT: '已超时', INTERRUPTED: '已中断',
}

const answer = ref<string>()
const questionActivity = ref('')
const commandActivity = ref('')
const pluginActivity = ref('')
const desktopActivity = ref('')
const browserActivity = ref('')
const copied = ref(false)
const copyError = ref('')
let copyTimer: ReturnType<typeof setTimeout> | undefined

const active = computed(() => isActive(props.run))
const canRecover = computed(() => props.ordinary && !props.sessionLocked && !props.run.recoveryOf && props.run.scenario === 'NORMAL'
  && props.run.provider !== 'external-acp' && props.sessionWorkspace === props.run.workspace
  && ['CANCELLED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED'].includes(props.run.status))
const desktopActive = computed(() => props.run.status === 'RUNNING' || (props.subagents ?? []).some(sub => sub.run.status === 'RUNNING'))
const subagentRunIds = computed(() => (props.subagents ?? []).map(sub => sub.run.id))
const effectiveAnswer = computed(() => answer.value ?? props.run.output)
const activityLabel = computed(() =>
  props.run.status === 'RUNNING'
    ? browserActivity.value || desktopActivity.value || questionActivity.value || pluginActivity.value || commandActivity.value || labels[props.run.status]
    : labels[props.run.status],
)
// 上下文字符数随每个新步骤变化，SSE 静默失效时快照轮询仍能触发时间线刷新。
const timelineRevision = computed(() =>
  `${props.run.status}:${props.run.context?.characters ?? 0}:${props.toolRevision}:${props.stepRevision}:${props.connected}`,
)
const modelLabel = computed(() => {
  if (props.run.provider === 'external-acp') return props.run.model
  const profile = props.profiles.find(item => item.id === props.run.modelProfileId)
  return profile?.displayName || profile?.modelName || props.run.model
})
const contextTitle = computed(() => {
  const context = props.run.context
  const compacted = context?.compactedTurns ?? 0
  const parts = context
    ? [
        `携带 ${context.includedTurns} 轮历史`,
        compacted ? `已压缩 ${compacted} 轮为摘要` : '',
        context.droppedTurns > compacted ? `已裁剪 ${context.droppedTurns - compacted} 轮` : '',
        context.excludedTurns ? `已跳过 ${context.excludedTurns} 条` : '',
      ]
    : []
  if (props.run.workspace) parts.push(`工作区：${workspaceSummary(props.run.workspace)}`)
  return parts.filter(Boolean).join('，')
})

async function copyAnswer() {
  try {
    await navigator.clipboard.writeText(effectiveAnswer.value)
    copied.value = true
    copyError.value = ''
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copied.value = false }, 2000)
  } catch {
    copyError.value = '复制失败，请选择回答内容手动复制。'
  }
}

onUnmounted(() => clearTimeout(copyTimer))
</script>

<template>
  <article class="run-card" :class="{ 'is-fresh': fresh }">
    <div class="user-message-wrap" @animationend="emit('freshEnd')"><p class="user-message">{{ run.prompt }}</p><ul v-if="attachments.length" class="message-attachments" aria-label="消息附件"><li v-for="item in attachments" :key="item.id"><a :href="`/api/attachments/${item.id}/content`" target="_blank" rel="noopener" :title="item.name"><img v-if="isImage(item.mediaType)" :src="`/api/attachments/${item.id}/content`" :alt="item.name" loading="lazy" /><template v-else><UiIcon name="file" :size="15" /><span>{{ item.name }}</span></template></a></li></ul></div>
    <section class="response" :aria-label="run.model + ' 的回答'">
      <p v-for="item in supplements" :key="item.requestId" class="run-supplement"><span>已补充</span>{{ item.prompt }}</p>
      <div class="assistant-heading"><UiIcon v-if="run.provider === 'external-acp'" name="puzzle" :size="22" /><img v-else class="brand-icon" src="/harness-icon.svg" width="22" height="22" alt="" /><strong>{{ run.provider === 'external-acp' ? run.model : 'Harness' }}</strong><span v-if="active" class="working-label"><span class="activity-dot"></span>{{ activityLabel }}</span></div>
      <RunTimeline :run="run" :revision="timelineRevision" :subagents="subagents" @answer="answer = $event" @loaded="emit('timelineLoaded')" />
      <MemoryUsage v-if="run.provider !== 'external-acp'" :run-id="run.id" :revision="`${run.status}:${run.context ? 'prepared' : 'pending'}`" />
      <p v-if="active ? !run.output && (browserActivity || desktopActivity || questionActivity || pluginActivity || commandActivity) : !effectiveAnswer" class="output-placeholder">{{ active ? `${activityLabel}，请查看下方操作卡片。` : '本次没有生成回答。' }}</p>
      <p v-if="run.detail" class="run-notice" :class="{ 'has-error': ['FAILED', 'TIMED_OUT', 'INTERRUPTED'].includes(run.status) }">{{ run.detail }}</p>
      <button v-if="canRecover" type="button" class="composer-chip" title="核对执行记录和当前工作区，不会重新执行旧操作" @click="emit('resume', run.id)"><UiIcon name="refresh" :size="14" />只读恢复</button>
      <ExternalAgentRequests v-if="run.provider === 'external-acp'" :run-id="run.id" :revision="`${run.status}:${questionRevision}:${connected}`" :active="run.status === 'RUNNING'" @activity="questionActivity = $event" />
      <template v-else>
        <ArtifactCards v-if="run.workspace" :run-id="run.id" :workspace="run.workspace" :revision="`${run.status}:${changeRevision}:${connected}`" />
        <FileChanges v-if="run.workspace" :run-id="run.id" :revision="`${run.status}:${changeRevision}:${connected}`" :can-apply="run.status === 'COMPLETED' && !sessionLocked && sessionWorkspace === run.workspace" :can-revert="!active && !sessionLocked && sessionWorkspace === run.workspace"
          :comment-disabled="commentsDisabled" :verify-disabled="verified || run.interactive === false" @comment="emit('comment', $event)" @verify="emit('verify', $event)" />
        <Questions :run-id="run.id" :revision="`${run.status}:${questionRevision}:${connected}`" :active="run.status === 'RUNNING'" @activity="questionActivity = $event" />
        <DesktopApprovals :run-id="run.id" :subagent-run-ids="subagentRunIds" :revision="`${run.status}:${desktopApprovalRevision}:${toolRevision}:${connected}`" :active="desktopActive" @activity="desktopActivity = $event" />
        <BrowserApprovals :run-id="run.id" :subagent-run-ids="subagentRunIds" :revision="`${run.status}:${desktopApprovalRevision}:${toolRevision}:${connected}`" :active="desktopActive" @activity="browserActivity = $event" />
        <Commands v-if="run.workspace" :run-id="run.id" :revision="`${run.status}:${commandRevision}:${connected}`" :active="run.status === 'RUNNING'" @activity="commandActivity = $event" />
        <PluginRunDetails :run-id="run.id" :revision="`${run.status}:${commandRevision}:${connected}`" :active="run.status === 'RUNNING'" @activity="pluginActivity = $event" />
      </template>
      <div v-if="!active" class="response-footer"><button class="icon-button footer-copy-btn" :class="{ copied }" :disabled="!effectiveAnswer" :aria-label="copied ? '已复制回答' : '复制回答'" :title="copied ? '已复制' : '复制回答'" @click="copyAnswer"><UiIcon :name="copied ? 'check' : 'copy'" :size="15" /><span v-if="copied" class="footer-copied-label">已复制</span></button><button v-if="!sessionLocked" type="button" class="icon-button" :disabled="forking" :aria-label="forking ? '正在分叉会话' : '从本轮分叉出新会话'" :title="forking ? '正在分叉…' : '从本轮分叉出新会话'" @click="emit('fork', run)"><span v-if="forking" class="loading-indicator" aria-hidden="true"></span><UiIcon v-else name="branch" :size="14" /></button><button v-if="!sessionLocked" type="button" class="icon-button" :disabled="forking" aria-label="回退到此检查点" title="回退到此检查点" @click="emit('rewind', run)"><UiIcon name="back" :size="14" /></button><span :title="contextTitle || undefined">{{ modelLabel }}<template v-if="run.provider !== 'external-acp'"><span class="response-effort">{{ effortShortLabel(run.reasoningEffort) }}</span></template></span><time>{{ new Date(run.createdAt).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' }) }}</time></div>
      <p v-if="copyError" role="alert" class="run-notice has-error">{{ copyError }}</p>
    </section>
  </article>
</template>
<style scoped>
.run-supplement { margin: 0 0 12px auto; width: fit-content; max-width: 92%; padding: 8px 12px; background: var(--subtle); border-radius: var(--radius-md); white-space: pre-wrap; overflow-wrap: anywhere; }
.run-supplement span { margin-right: 8px; color: var(--muted); font-size: var(--font-caption); }
.footer-copy-btn.copied {
  width: auto;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0 8px;
  color: var(--success);
  background: var(--success-bg);
}
.footer-copied-label {
  font-size: var(--font-caption);
  font-weight: 550;
}
</style>
