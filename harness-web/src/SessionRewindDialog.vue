<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, type Run, type SessionRewindResult } from './api'
import { countRewindRuns } from './sessionHistory'

const props = defineProps<{
  sessionId: string
  runs: Run[]
  targetRun: Run
  hasWorkspace: boolean
}>()

const emit = defineEmits<{
  rewound: [result: SessionRewindResult]
  close: []
}>()

const dialog = ref<HTMLDialogElement>()
const targetIndex = computed(() => props.runs.findIndex(run => run.id === props.targetRun.id))
const hasFollowingRuns = computed(() => targetIndex.value >= 0 && targetIndex.value < props.runs.length - 1)
const inclusive = ref(true)
const revertFiles = ref(props.hasWorkspace)
const busy = ref(false)
const error = ref('')
let closeTimer: ReturnType<typeof setTimeout> | undefined
function onDialogClose() {
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  if (reduced) { emit('close'); return }
  clearTimeout(closeTimer)
  closeTimer = setTimeout(() => emit('close'), 160)
}

const removedCount = computed(() => countRewindRuns(props.runs, props.targetRun.id, inclusive.value))

async function confirm() {
  if (busy.value || removedCount.value === 0) return
  busy.value = true
  error.value = ''
  try {
    const result = await api<SessionRewindResult>(`/sessions/${props.sessionId}/rewind`, {
      targetRunId: props.targetRun.id,
      inclusive: inclusive.value,
      revertFiles: props.hasWorkspace && revertFiles.value,
    })
    emit('rewound', result)
    dialog.value?.close()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '回退检查点失败'
  } finally {
    busy.value = false
  }
}

onMounted(() => dialog.value?.showModal())
onUnmounted(() => clearTimeout(closeTimer))
</script>

<template>
  <dialog ref="dialog" class="rename-dialog rewind-dialog" aria-labelledby="rewind-heading" @close="onDialogClose" @click="$event.target === dialog && !busy && dialog?.close()" @keydown.esc.stop @cancel="busy && $event.preventDefault()">
    <form @submit.prevent="confirm">
      <h2 id="rewind-heading">回退到此检查点</h2>
      <p class="dialog-note">检查点提问：<strong>{{ targetRun.prompt.slice(0, 80) }}{{ targetRun.prompt.length > 80 ? '…' : '' }}</strong></p>

      <div class="rewind-options" role="radiogroup" aria-label="回退范围">
        <label class="rewind-radio">
          <input v-model="inclusive" type="radio" :value="true" :disabled="busy" />
          <span><strong>撤销本轮及之后</strong><small>移除 {{ countRewindRuns(runs, targetRun.id, true) }} 轮对话，并将本轮提问回填输入框以便修改重发</small></span>
        </label>
        <label v-if="hasFollowingRuns" class="rewind-radio">
          <input v-model="inclusive" type="radio" :value="false" :disabled="busy" />
          <span><strong>保留本轮，仅清理后续对话</strong><small>保留到本轮为止的上下文，移除其后的 {{ countRewindRuns(runs, targetRun.id, false) }} 轮对话</small></span>
        </label>
      </div>

      <label v-if="hasWorkspace" class="rewind-checkbox">
        <input v-model="revertFiles" type="checkbox" :disabled="busy" />
        <span>同时撤销被回退轮次中已写入工作区的文件修改（按时间逆序安全还原）</span>
      </label>

      <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
      <div class="dialog-actions">
        <button type="button" :disabled="busy" @click="dialog?.close()">取消</button>
        <button class="primary danger" :disabled="busy || removedCount === 0">{{ busy ? '回退中…' : `确认回退（${removedCount} 轮）` }}</button>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.rewind-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 12px;
}
.rewind-radio {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--subtle);
  cursor: pointer;
  transition: border-color .15s ease, background-color .15s ease, box-shadow .15s ease;
}
.rewind-radio:hover {
  border-color: var(--border-strong);
  background: var(--hover);
}
.rewind-radio:has(input:checked) {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: inset 0 0 0 0.5px color-mix(in srgb, var(--accent) 30%, transparent);
}
.rewind-radio input {
  margin-top: 3px;
}
.rewind-radio span {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: var(--font-caption);
  overflow-wrap: anywhere;
}
.rewind-radio small {
  color: var(--muted);
  font-size: var(--font-caption);
}
.rewind-checkbox {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  margin-bottom: 12px;
  font-size: var(--font-caption);
  color: var(--text);
  overflow-wrap: anywhere;
  cursor: pointer;
}
.rewind-checkbox input {
  margin-top: 2px;
}
</style>
