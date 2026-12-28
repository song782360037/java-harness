<script setup lang="ts">
import { ref, watch } from 'vue'
import type { FollowUp, FollowUpAction } from './api'
import UiIcon from './UiIcon.vue'

const props = defineProps<{ items: FollowUp[]; active: boolean; busy: boolean }>()
const emit = defineEmits<{ change: [item: FollowUp, action: FollowUpAction, prompt?: string] }>()
const editing = ref<FollowUp>()
const text = ref('')
const deleting = ref('')
// 排队中和暂停中的消息分别排序，正在投递的补充不能变更。
function canMove(item: FollowUp, direction: number) {
  const group = props.items.filter(value => value.mode === 'QUEUE' && value.status === item.status)
  return item.mode === 'QUEUE' && !!group[group.indexOf(item) + direction]
}

// 提交编辑时保留开始编辑时的版本，避免覆盖其他窗口的新内容。
function edit(item: FollowUp) {
  editing.value = item
  deleting.value = ''
  text.value = item.prompt
}
watch(() => props.items, items => {
  if (editing.value && !items.some(item => item.requestId === editing.value?.requestId && item.revision === editing.value?.revision)) editing.value = undefined
  if (!items.some(item => item.requestId === deleting.value)) deleting.value = ''
})
</script>

<template>
  <ol class="follow-ups" aria-label="待发送消息" aria-live="polite">
    <li v-for="item in items" :key="item.requestId">
      <template v-if="editing?.requestId === item.requestId">
        <textarea v-model="text" maxlength="4000" rows="2" aria-label="编辑待发送消息" :disabled="busy" @keydown.esc="editing = undefined"></textarea>
        <button type="button" :disabled="busy" @click="editing = undefined">取消</button>
        <button type="button" :disabled="busy || !text.trim() || text === editing.prompt" @click="emit('change', editing, 'EDIT', text)">保存</button>
      </template>
      <template v-else>
        <span>{{ item.status === 'PAUSED' ? '已暂停' : item.mode === 'STEER' ? '待补充' : '排队中' }}</span>
        <p :class="{ expanded: deleting === item.requestId }" :title="item.prompt">{{ item.prompt }}</p>
        <template v-if="deleting === item.requestId">
          <button type="button" :disabled="busy" @click="deleting = ''">取消</button>
          <button type="button" class="remove" :disabled="busy" @click="emit('change', item, 'DELETE')">确认删除</button>
        </template>
        <template v-else-if="item.mode === 'QUEUE' || item.status === 'PAUSED'">
          <button v-if="item.status === 'PAUSED'" type="button" :disabled="busy || active" title="作为新任务发送" @click="emit('change', item, 'SEND')">发送</button>
          <template v-if="canMove(item, -1) || canMove(item, 1)">
            <button class="icon-button" type="button" aria-label="上移" title="上移" :disabled="busy || !canMove(item, -1)" @click="emit('change', item, 'UP')"><UiIcon name="down" class="up" :size="14" /></button>
            <button class="icon-button" type="button" aria-label="下移" title="下移" :disabled="busy || !canMove(item, 1)" @click="emit('change', item, 'DOWN')"><UiIcon name="down" :size="14" /></button>
          </template>
          <button class="icon-button" type="button" aria-label="编辑" title="编辑" :disabled="busy" @click="edit(item)"><UiIcon name="edit" :size="14" /></button>
          <button class="icon-button remove" type="button" aria-label="删除" title="删除" :disabled="busy" @click="deleting = item.requestId"><UiIcon name="trash" :size="14" /></button>
        </template>
      </template>
    </li>
  </ol>
</template>

<style scoped>
.follow-ups { margin: 0 4px 8px; padding: 0; list-style: none; font-size: var(--font-caption); max-height: min(20vh, 180px); overflow: auto; }
li { display: flex; align-items: center; gap: 4px; padding: 4px; color: var(--muted); }
li + li { border-top: 1px solid var(--border); }
span { flex-shrink: 0; }
p, textarea { flex: 1; min-width: 0; color: var(--text); margin: 0 4px; }
p { text-overflow: ellipsis; white-space: nowrap; overflow: hidden; }
p.expanded { white-space: pre-wrap; overflow-wrap: anywhere; }
textarea { border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--surface); resize: vertical; padding: 8px; }
button { flex-shrink: 0; min-height: 28px; padding: 4px 8px; border: 0; background: transparent; color: var(--accent); }
.icon-button { width: 28px; height: 28px; color: var(--muted); padding: 4px; }
button:hover:not(:disabled) { background: var(--hover); }
.remove:hover:not(:disabled), .remove:not(.icon-button) { color: var(--danger); }
.up { transform: rotate(180deg); }
@container chat-panel (max-width: 520px) {
  .icon-button { width: 32px; height: 32px; }
}
</style>
