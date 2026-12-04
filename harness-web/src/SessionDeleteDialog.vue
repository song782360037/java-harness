<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { api, type Session, type SessionWorktree } from './api'
const props = defineProps<{ session: Session; worktree?: SessionWorktree | null }>()
const emit = defineEmits<{ deleted: [session: Session]; close: [] }>()
const dialog = ref<HTMLDialogElement>()
const deleting = ref(false)
const forceWorktree = ref(false)
const deleteBranch = ref(false)
const error = ref('')
let closeTimer: ReturnType<typeof setTimeout> | undefined
function onDialogClose() {
  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  if (reduced) { emit('close'); return }
  clearTimeout(closeTimer)
  closeTimer = setTimeout(() => emit('close'), 160)
}
// 删除成功后通知列表；失败时保留弹窗以便重试。
async function confirm() {
  if (deleting.value) return
  deleting.value = true; error.value = ''
  try {
    await api<void>(`/sessions/${props.session.id}/delete`, {
      forceWorktree: forceWorktree.value,
      deleteBranch: deleteBranch.value,
    })
    emit('deleted', props.session)
    dialog.value?.close()
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '删除失败' }
  finally { deleting.value = false }
}
onMounted(() => dialog.value?.showModal())
onUnmounted(() => clearTimeout(closeTimer))
</script>
<template>
  <dialog ref="dialog" class="rename-dialog" aria-labelledby="delete-heading" @close="onDialogClose" @click="$event.target === dialog && !deleting && dialog?.close()" @keydown.esc.stop @cancel="deleting && $event.preventDefault()">
    <form @submit.prevent="confirm">
      <h2 id="delete-heading">删除会话</h2>
      <p class="dialog-note">确定删除会话「{{ session.title }}」吗？会话中的对话记录将一并删除，且无法恢复。</p>
      <div v-if="worktree" class="dialog-worktree-options">
        <p class="dialog-note">该会话正在使用 Git Worktree（分支 <code>{{ worktree.branchName }}</code>），删除会话时将同步清理该独立工作目录。</p>
        <label class="dialog-checkbox"><input v-model="deleteBranch" type="checkbox" :disabled="deleting" /><span>同时删除本地分支 <code>{{ worktree.branchName }}</code></span></label>
        <label class="dialog-checkbox"><input v-model="forceWorktree" type="checkbox" :disabled="deleting" /><span>强制清理（忽略未提交改动或未合并提交）</span></label>
      </div>
      <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
      <div class="dialog-actions"><button type="button" :disabled="deleting" @click="dialog?.close()">取消</button><button class="primary danger" :disabled="deleting">{{ deleting ? '删除中…' : '删除' }}</button></div>
    </form>
  </dialog>
</template>
<style scoped>
.dialog-worktree-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 12px;
  padding: 10px 12px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--subtle);
}
.dialog-worktree-options .dialog-note {
  margin: 0;
}
.dialog-checkbox {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: var(--font-caption);
  color: var(--text);
  overflow-wrap: anywhere;
  cursor: pointer;
}
.dialog-checkbox input {
  margin-top: 2px;
}
.dialog-worktree-options code {
  font-family: var(--mono);
  font-size: var(--font-caption);
}
</style>
