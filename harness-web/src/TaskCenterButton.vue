<script setup lang="ts">
import { computed, ref } from 'vue'
import UiIcon from './UiIcon.vue'
import { openTaskCenter, taskActivity, taskActivityError } from './taskActivity'

const trigger = ref<HTMLButtonElement>()
const waiting = computed(() => taskActivity.value.active.filter(task => task.status.startsWith('WAITING_')).length)
const idle = computed(() => !taskActivity.value.active.length && !taskActivityError.value)
const label = computed(() => taskActivityError.value ? '任务状态异常' : `活动中 ${taskActivity.value.active.length}`)
</script>

<template>
  <button
    ref="trigger"
    type="button"
    class="task-center-trigger"
    :class="{ 'needs-attention': waiting, 'is-idle': idle, 'is-error': !!taskActivityError }"
    :title="idle ? '任务中心' : label"
    aria-haspopup="dialog"
    aria-controls="task-center-dialog"
    @click="openTaskCenter(trigger || null)"
  >
    <UiIcon :name="taskActivityError ? 'warning' : 'clock'" :size="15" />
    <span :class="{ 'sr-only': idle }">{{ label }}</span>
    <span v-if="waiting" class="task-waiting-count" :aria-label="`${waiting} 个任务待处理`">{{ waiting }}</span>
  </button>
</template>
