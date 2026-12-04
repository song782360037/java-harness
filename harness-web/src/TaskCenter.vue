<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import UiIcon from './UiIcon.vue'
import { taskActivity, taskActivityError, taskCenterRequest } from './taskActivity'
import { taskSourceLabel, taskStatusLabel, taskTone, type TaskActivity } from './taskActivityModel'
const props = defineProps<{ disabled: boolean }>()
const emit = defineEmits<{ openTask: [task: TaskActivity] }>()
const panel = ref<HTMLDialogElement>()
let lastTrigger: HTMLElement | null = null
const tab = ref<'active' | 'recent'>('active')
const items = computed(() => taskActivity.value[tab.value])
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
/** 原生对话框提供焦点圈定与 Escape 关闭，关闭后恢复原触发按钮焦点。 */
async function show(trigger: HTMLElement | null = null) {
  lastTrigger = trigger
  if (!panel.value?.open) panel.value?.showModal()
  await nextTick()
  panel.value?.querySelector<HTMLButtonElement>('[aria-pressed="true"]')?.focus()
}
function close() {
  panel.value?.close()
  if (lastTrigger?.isConnected) lastTrigger.focus()
  lastTrigger = null
}
function navigate(task: TaskActivity) { if (props.disabled) return; close(); emit('openTask', task) }
function onListKeydown(event: KeyboardEvent) {
  if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return
  const buttons = [...(panel.value?.querySelectorAll<HTMLButtonElement>('.task-center-item:not(:disabled)') || [])]
  if (!buttons.length) return
  event.preventDefault()
  const index = buttons.indexOf(document.activeElement as HTMLButtonElement)
  const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
    : event.key === 'ArrowDown' ? (index + 1) % buttons.length : (index <= 0 ? buttons.length : index) - 1
  buttons[next]?.focus()
}
watch(() => taskCenterRequest.value.seq, seq => { if (seq > 0) void show(taskCenterRequest.value.trigger) })
</script>
<template>
  <dialog id="task-center-dialog" ref="panel" class="task-center-dialog" aria-labelledby="task-center-title" @click="$event.target === panel && close()" @keydown.esc.stop @keydown="onListKeydown" @cancel.prevent="close">
    <header class="task-center-heading"><h2 id="task-center-title">任务中心</h2><button type="button" class="icon-button" aria-label="关闭任务中心" @click="close"><UiIcon name="close" :size="18" /></button></header>
    <div class="task-center-tabs"><div class="segmented task-center-segmented" role="group" aria-label="任务列表">
      <button type="button" :aria-pressed="tab === 'active'" @click="tab = 'active'">进行中 <span>{{ taskActivity.active.length }}</span></button>
      <button type="button" :aria-pressed="tab === 'recent'" @click="tab = 'recent'">最近结束</button>
    </div></div>
    <p v-if="taskActivityError" class="task-center-error" role="status">{{ taskActivityError }}，正在重试</p>
    <p v-if="disabled" class="task-center-error" role="status">当前操作完成后可跳转任务</p>
    <div class="task-center-list">
      <p v-if="!items.length" class="task-center-empty">{{ taskActivityError ? '暂时无法读取任务' : tab === 'active' ? '当前没有进行中的任务' : '暂无最近结束的任务' }}</p>
      <button v-for="task in items" :key="task.id" type="button" class="task-center-item" :disabled="disabled" @click="navigate(task)">
        <span class="task-state-icon" :class="taskTone(task.status)"><UiIcon :name="task.status === 'COMPLETED' ? 'check' : task.status.startsWith('WAITING_') ? 'shield' : taskTone(task.status) === 'error' ? 'warning' : 'clock'" :size="17" /></span>
        <span class="task-item-copy"><strong>{{ task.title }}</strong><span class="task-item-meta"><span>{{ taskSourceLabel(task.source) }}</span><time :datetime="task.updatedAt">{{ time(task.updatedAt) }}</time></span></span>
        <span class="task-state-label" :class="taskTone(task.status)">{{ taskStatusLabel(task.status) }}</span><UiIcon name="chevron" :size="14" />
      </button>
    </div>
    <footer class="task-center-footer">{{ tab === 'active' ? '等待审批、回答和人工处理的任务优先显示' : '显示最近 50 个结束的任务' }}</footer>
  </dialog>
</template>
