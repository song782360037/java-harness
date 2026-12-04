<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import type { FileChange } from './api'
import { fileDiff } from './fileDiff'
import UiIcon from './UiIcon.vue'
const props = defineProps<{ change: FileChange; canApply: boolean; canRevert: boolean; busy: boolean }>()
const emit = defineEmits<{ apply: []; reject: []; revert: [] }>()
const expanded = ref(false)
const wrap = ref(false)
const copiedPath = ref(false)
let copyTimer: ReturnType<typeof setTimeout> | undefined
const diffResult = computed(() => fileDiff(props.change.beforeContent, props.change.afterContent))
const rows = computed(() => expanded.value ? diffResult.value : [])
const stats = computed(() => {
  const list = diffResult.value
  if (!list) return null
  let add = 0, remove = 0
  for (const row of list) {
    if (row.kind === 'add') add++
    else if (row.kind === 'remove') remove++
  }
  return { add, remove }
})
const hasBody = computed(() => expanded.value || !!props.change.detail || props.change.status === 'PENDING' || props.change.status === 'APPLIED')
const labels: Record<string, string> = { PENDING: '待审核', APPLYING: '正在应用', APPLIED: '已应用', REJECTED: '已拒绝', CONFLICT: '文件冲突', UNCERTAIN: '需检查文件', REVERTING: '正在撤销', REVERTED: '已撤销' }
// 智能审批或完全访问下由任务直接写入的修改。
const autoWritten = computed(() => props.change.decidedBy === 'RULE' || props.change.decidedBy === 'FULL_ACCESS')
const format = (text: string | null, deleted = false) => deleted ? '文件已删除' : text === null ? '新文件' : `UTF-8${text.startsWith('\uFEFF') ? ' BOM' : ''} · ${text.includes('\r\n') ? 'CRLF' : 'LF'}`
async function copyPath() {
  try {
    await navigator.clipboard.writeText(props.change.path)
    copiedPath.value = true
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedPath.value = false }, 1600)
  } catch { /* ignore */ }
}
onUnmounted(() => clearTimeout(copyTimer))
</script>
<template>
  <article class="file-change-card" :class="{ 'has-body': hasBody }">
    <div class="file-change-heading">
      <button class="file-change-toggle" type="button" :aria-expanded="expanded" @click="expanded = !expanded">
        <UiIcon class="file-change-chevron" :class="{ open: expanded }" name="chevron" :size="14" /><UiIcon name="code" :size="15" />
        <span>{{ change.path }}</span><small>{{ change.operation === 'create' ? '新建' : change.operation === 'delete' ? '删除' : '修改' }}</small>
      </button>
      <span v-if="stats && (stats.add || stats.remove)" class="file-diff-stats" :aria-label="`新增 ${stats.add} 行，删除 ${stats.remove} 行`">
        <span v-if="stats.add" class="stat-add">+{{ stats.add }}</span>
        <span v-if="stats.remove" class="stat-del">−{{ stats.remove }}</span>
      </span>
      <button type="button" class="file-change-mini-btn" :title="copiedPath ? '已复制路径' : '复制文件路径'" @click="copyPath">
        <UiIcon :name="copiedPath ? 'check' : 'copy'" :size="12" />
      </button>
      <span v-if="autoWritten" class="command-decided">{{ change.decidedBy === 'FULL_ACCESS' ? '完全访问写入' : '智能审批写入' }}</span>
      <span class="change-status" :class="change.status.toLowerCase()">{{ labels[change.status] || change.status }}</span>
    </div>
    <div v-if="expanded" class="file-change-diff">
      <div class="diff-toolbar">
        <p class="diff-format">{{ format(change.beforeContent) }} → {{ format(change.afterContent, change.operation === 'delete') }}</p>
        <button v-if="rows?.length" type="button" class="file-change-mini-btn" :class="{ active: wrap }" @click="wrap = !wrap">自动换行</button>
      </div>
      <div v-if="rows?.length" class="diff-scroll" :class="{ 'is-wrap': wrap }" tabindex="0" :aria-label="change.path + ' 的文件差异'">
        <table class="diff-table"><caption class="sr-only">文件差异，减号表示删除，加号表示新增</caption><tbody>
          <tr v-for="(row, index) in rows" :key="index" :class="row.kind">
            <td v-if="row.kind === 'note'" colspan="4">{{ row.text }}</td>
            <template v-else>
              <td class="line-number">{{ row.before }}</td><td class="line-number">{{ row.after }}</td>
              <td class="diff-sign">{{ row.kind === 'add' ? '+' : row.kind === 'remove' ? '−' : '' }}</td><td class="diff-code">{{ row.text }}</td>
            </template>
          </tr>
        </tbody></table>
      </div>
      <p v-else class="diff-format">{{ rows === null ? '差异较大，请展开下方完整内容进行审核。' : change.operation === 'delete' ? '删除空文件。' : '创建空文件。' }}</p>
      <details class="full-file-content"><summary>查看完整修改前后内容</summary>
        <h4>修改前{{ change.beforeContent === null ? '（文件不存在）' : '' }}</h4><pre>{{ change.beforeContent ?? '' }}</pre>
        <h4>修改后{{ change.operation === 'delete' ? '（文件将被删除）' : '' }}</h4><pre>{{ change.afterContent }}</pre>
      </details>
    </div>
    <p v-if="change.detail" class="change-detail" role="status">{{ change.detail }}</p>
    <div v-if="change.status === 'PENDING'" class="file-change-actions">
      <span>{{ !canApply ? '任务正常完成且位于原工作区时可应用。' : expanded ? '审核差异后，确认应用到本机文件。' : '请先点击上方文件路径展开审核差异，再应用修改。' }}</span>
      <button type="button" :disabled="busy" @click="emit('reject')">拒绝</button>
      <button type="button" class="primary" :disabled="busy || !canApply || !expanded" :title="expanded ? '应用此文件的修改' : '先展开并审核文件差异'" @click="emit('apply')">{{ busy ? '处理中…' : '应用修改' }}</button>
    </div>
    <div v-else-if="change.status === 'APPLIED'" class="file-change-actions">
      <span>{{ canRevert ? '撤销会把文件恢复为修改前的内容；文件之后又被修改时不会覆盖。' : '会话没有进行中的任务、且位于原工作区时可撤销。' }}</span>
      <button type="button" :disabled="busy || !canRevert" @click="emit('revert')">{{ busy ? '处理中…' : '撤销修改' }}</button>
    </div>
  </article>
</template>
