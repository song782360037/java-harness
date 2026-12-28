<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { api, type FileChange } from './api'
import { blockRows, fileDiff, type DiffRow, type ReviewBlock, type ReviewComment } from './fileDiff'
import UiIcon from './UiIcon.vue'
const props = defineProps<{
  change: FileChange; canApply: boolean; canRevert: boolean; busy: boolean; offerVerify: boolean
  comments: Record<string, ReviewComment>
}>()
const emit = defineEmits<{
  apply: [selected?: number[], verify?: boolean]; reject: []; revert: [selected?: number[]]
  comment: [key: string, item?: ReviewComment]
}>()
const expanded = ref(false)
const wrap = ref(false)
const copiedPath = ref(false)
let copyTimer: ReturnType<typeof setTimeout> | undefined
const blocks = ref<ReviewBlock[]>([])
const blockLoading = ref(false)
const blockError = ref(false)
const selected = ref<number[]>([])
const pending = computed(() => props.change.status === 'PENDING')
const proposed = computed(() => props.change.proposedContent ?? props.change.afterContent)
const diffResult = computed(() => blocks.value.length
  ? blockRows(props.change.beforeContent!, proposed.value, blocks.value)
  : fileDiff(props.change.beforeContent, proposed.value))
const rows = computed(() => expanded.value ? diffResult.value : [])
const selectable = computed(() => !!blocks.value.length && !!diffResult.value?.length)
const partial = computed(() => selectable.value && selected.value.length < blocks.value.length)
const blockStatus = computed(() => props.change.blockStates ?? '')
// 初次展开再加载原提案的块边界，单块、过大及新建删除文件使用整份审核。
async function loadBlocks() {
  if (props.change.operation !== 'replace' || blockLoading.value) return
  blockLoading.value = true
  blockError.value = false
  try {
    blocks.value = await api<ReviewBlock[]>(`/file-changes/${props.change.id}/blocks`)
  } catch { blockError.value = true }
  finally { blockLoading.value = false }
}
watch(expanded, open => { if (open && !blocks.value.length) void loadBlocks() })
watch([blocks, blockStatus, pending], () => {
  selected.value = pending.value ? blocks.value.map((_, index) => index) : []
})
// 以原始提案的行号定位批注，折叠、刷新状态后依然对应同一行。
function location(row: DiffRow) {
  return row.after === undefined ? `原文件第 ${row.before} 行` : `提案第 ${row.after} 行`
}
// 同轮不同文件可以同时批注相同的行号。
function commentKey(row: DiffRow) {
  return props.change.id + '-' + location(row)
}
// 编辑同一行时保留现有内容。
function editComment(row: DiffRow, message: string) {
  emit('comment', commentKey(row), {
    path: props.change.path, changeId: props.change.id, location: location(row), snippet: row.text, message,
  })
}
// 使用行号旁的批注按钮直接定位到批注框。
async function focusComment(row: DiffRow) {
  if (!props.comments[commentKey(row)]) editComment(row, '')
  await nextTick()
  document.getElementById(commentKey(row))?.focus()
}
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
      <p v-if="blockError" class="dialog-error" role="alert">分块读取失败。<button type="button" @click="loadBlocks">重试</button></p>
      <p v-if="blockLoading" class="diff-format">正在读取修改块…</p>
      <div v-else-if="rows?.length" class="diff-scroll" :class="{ 'is-wrap': wrap }" tabindex="0" :aria-label="change.path + ' 的文件差异'">
        <table class="diff-table"><caption class="sr-only">文件差异，减号表示删除，加号表示新增</caption><tbody>
          <template v-for="(row, index) in rows" :key="index">
            <tr :class="row.kind">
              <td v-if="row.kind === 'note'" colspan="5">
                <template v-if="row.block === undefined">{{ row.text }}</template>
                <label v-else-if="pending || (change.status === 'APPLIED' && (!blockStatus || blockStatus[row.block] === 'A'))" class="diff-block">
                  <input v-model="selected" type="checkbox" :value="row.block" :disabled="busy || !(pending ? canApply : canRevert)" />
                  {{ pending ? '应用' : '撤销' }}{{ row.text }}
                </label>
                <span v-else>{{ row.text }} · {{ blockStatus[row.block] === 'R' ? '已拒绝' : blockStatus[row.block] === 'U' ? '已撤销' : labels[change.status] }}</span>
              </td>
              <template v-else>
                <td class="line-number">{{ row.before }}</td><td class="line-number">{{ row.after }}</td>
                <td class="diff-sign">{{ row.kind === 'add' ? '+' : row.kind === 'remove' ? '−' : '' }}</td>
                <td class="diff-comment-action"><button type="button" :aria-label="`批注${location(row)}`" title="添加行内批注" @click="focusComment(row)"><UiIcon name="chat" :size="14" /></button></td>
                <td class="diff-code">{{ row.text }}</td>
              </template>
            </tr>
            <tr v-if="row.kind !== 'note' && comments[commentKey(row)]" class="diff-comment">
              <td colspan="5"><div>
                <textarea :id="commentKey(row)" :value="comments[commentKey(row)]?.message" rows="2"
                  :aria-label="`${location(row)}的批注`" placeholder="希望这里怎么改？" @input="editComment(row, ($event.target as HTMLTextAreaElement).value)" />
                <button type="button" class="file-change-mini-btn" aria-label="移除批注" @click="emit('comment', commentKey(row))"><UiIcon name="close" :size="14" /></button>
              </div></td>
            </tr>
          </template>
        </tbody></table>
      </div>
      <p v-else class="diff-format">{{ rows === null ? '差异较大，请展开下方完整内容进行审核。' : change.operation === 'delete' ? '删除空文件。' : '创建空文件。' }}</p>
      <details class="full-file-content"><summary>查看完整修改前后内容</summary>
        <h4>修改前{{ change.beforeContent === null ? '（文件不存在）' : '' }}</h4><pre>{{ change.beforeContent ?? '' }}</pre>
        <template v-if="change.proposedContent != null"><h4>完整原提案</h4><pre>{{ change.proposedContent }}</pre></template>
        <h4>修改后{{ change.operation === 'delete' ? '（文件将被删除）' : '' }}</h4><pre>{{ change.afterContent }}</pre>
      </details>
    </div>
    <p v-if="change.detail" class="change-detail" role="status">{{ change.detail }}</p>
    <div v-if="change.status === 'PENDING'" class="file-change-actions">
      <span>{{ !canApply ? '任务正常完成且位于原工作区时可应用。' : !expanded ? '展开文件审核差异。' : partial ? '未勾选的修改将被拒绝。' : '确认后写入本机文件。' }}</span>
      <button type="button" :disabled="busy" @click="emit('reject')">{{ selectable ? '全部拒绝' : '拒绝' }}</button>
      <button type="button" :class="{ primary: !offerVerify || partial }"
        :disabled="busy || !canApply || !expanded || blockLoading || (partial && !selected.length)"
        @click="emit('apply', partial ? selected : undefined)">{{ busy ? '处理中…' : partial ? `应用选中 ${selected.length} 处` : '应用修改' }}</button>
      <button v-if="offerVerify && expanded && !partial" type="button" class="primary" :disabled="busy || !canApply || blockLoading"
        @click="emit('apply', undefined, true)">应用并继续验证</button>
    </div>
    <div v-else-if="change.status === 'APPLIED'" class="file-change-actions">
      <span>{{ !canRevert ? '会话空闲且位于原工作区时可撤销。' : selected.length ? '仅撤销勾选的修改，保留其余已应用内容。' : '撤销将恢复修改前的内容，文件有新改动时不会覆盖。' }}</span>
      <button type="button" :disabled="busy || !canRevert || blockLoading" @click="emit('revert', selected.length ? selected : undefined)">
        {{ busy ? '处理中…' : selected.length ? `撤销选中 ${selected.length} 处` : selectable ? '撤销全部修改' : '撤销修改' }}
      </button>
    </div>
  </article>
</template>
