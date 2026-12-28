<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type FileChange } from './api'
import FileChangeCard from './FileChangeCard.vue'
import { reviewPrompt, verificationAction, type ReviewComment } from './fileDiff'
const props = defineProps<{
  runId: string; revision: string; canApply: boolean; canRevert: boolean; commentDisabled?: boolean; verifyDisabled?: boolean
}>()
const emit = defineEmits<{ comment: [text: string]; verify: [runId: string] }>()
const changes = ref<FileChange[]>([])
const comments = ref<Record<string, ReviewComment>>({})
const count = computed(() => Object.values(comments.value).filter(item => item.message.trim()).length)
const verification = computed(() => props.canApply && !props.verifyDisabled ? verificationAction(changes.value) : null)
const error = ref('')
const busy = ref(false)
let loading = false, dirty = false, disposed = false, version = 0
async function load() {
  if (loading) { dirty = true; return }
  loading = true
  const current = version
  try {
    const values = await api<FileChange[]>(`/runs/${props.runId}/file-changes`)
    if (!disposed && current === version) {
      changes.value = values
      if (error.value === '文件修改记录读取失败，请重试。') error.value = ''
    }
  } catch { if (!disposed) error.value = '文件修改记录读取失败，请重试。' }
  finally { loading = false; if (dirty && !disposed) { dirty = false; void load() } }
}
// 批注只送进当前输入框，允许先检查和修改再发送。
function addToDraft() {
  const text = reviewPrompt(Object.values(comments.value))
  if (!text || props.commentDisabled) return
  emit('comment', text)
  comments.value = {}
}
// 跟随最后一份明确审核的结果，只有整组完整应用才会发起一次续验。
async function review(change: FileChange, action: 'apply' | 'reject' | 'revert', selected?: number[], verify = false) {
  if (busy.value) return
  busy.value = true; error.value = ''; version++
  try {
    const saved = selected
      ? await api<FileChange>(`/file-changes/${change.id}/blocks`, { action, selected, blockStates: change.blockStates })
      : await api<FileChange>(`/file-changes/${change.id}/${action}`, {})
    if (disposed || saved.runId !== props.runId) return
    changes.value = changes.value.map(value => value.id === saved.id ? saved : value)
    if (verify && action === 'apply' && verification.value === 'verify') emit('verify', props.runId)
  } catch (cause) { if (!disposed) error.value = cause instanceof Error ? cause.message : '操作结果暂时无法确认，请刷新记录。' }
  finally { busy.value = false; if (!disposed) void load() }
}
function retry() { error.value = ''; void load() }
onMounted(load)
watch(() => props.revision, load)
onUnmounted(() => { disposed = true })
</script>
<template>
  <section v-if="changes.length || error" class="file-changes" aria-label="文件修改审核">
    <h3>文件修改 <span>{{ changes.length }}</span></h3>
    <p v-if="error" class="dialog-error" role="alert">{{ error }} <button type="button" @click="retry">刷新记录</button></p>
    <FileChangeCard v-for="change in changes" :key="change.id" :change="change" :busy="busy"
      :can-apply="canApply" :can-revert="canRevert" :offer-verify="verification === 'apply'" :comments="comments"
      @comment="(key, item) => { if (item) comments[key] = item; else delete comments[key] }"
      @apply="(selected, verify) => review(change, 'apply', selected, verify)" @reject="review(change, 'reject')"
      @revert="review(change, 'revert', $event)" />
    <div v-if="count || verification === 'verify'" class="file-review-actions">
      <button v-if="count" type="button" :disabled="commentDisabled" @click="addToDraft">将 {{ count }} 条批注加入输入框</button>
      <button v-if="verification === 'verify'" type="button" :disabled="busy" @click="emit('verify', runId)">继续验证</button>
    </div>
  </section>
</template>
