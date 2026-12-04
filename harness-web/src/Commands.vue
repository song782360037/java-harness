<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, decidedByLabel, type CommandExecution } from './api'
import { formatCommandOutput, stripAnsi } from './commandOutput'
import UiIcon from './UiIcon.vue'

const props = defineProps<{ runId: string; revision: string; active: boolean }>()
const emit = defineEmits<{ activity: [value: string] }>()
const commands = ref<CommandExecution[]>([])
const error = ref('')
const busy = ref(false)
const queries = ref<Record<string, string>>({})
const streams = ref<Record<string, 'all' | 'stdout' | 'stderr'>>({})
const expanded = ref<Record<string, boolean>>({})
const wrapLines = ref<Record<string, boolean>>({})
const copiedKey = ref('')
const outputRefs = new Map<string, HTMLElement>()
let copyTimer: ReturnType<typeof setTimeout> | undefined

function setOutputRef(id: string, el: unknown) {
  if (el instanceof HTMLElement) outputRefs.set(id, el)
  else outputRefs.delete(id)
}

function escapeHtml(text: string): string {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

function highlightedOutputHtml(command: CommandExecution): string {
  const text = renderedOutput(command).text
  if (!text) return '（无匹配行）'
  const q = (queries.value[command.id] || '').trim()
  if (!q) return escapeHtml(text)
  const escapedQuery = q.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const re = new RegExp(escapedQuery, 'gi')
  let out = ''
  let last = 0
  for (const match of text.matchAll(re)) {
    const idx = match.index ?? 0
    out += escapeHtml(text.slice(last, idx))
    out += `<mark class="command-highlight">${escapeHtml(match[0])}</mark>`
    last = idx + match[0].length
  }
  out += escapeHtml(text.slice(last))
  return out
}

const labels: Record<string, string> = { REVIEWING: '智能审批中', PENDING: '等待审批', APPROVED: '已批准', RUNNING: '执行中', STOPPING: '正在停止',
  COMPLETED: '已完成', FAILED: '执行失败', REJECTED: '已拒绝', CANCELLED: '已停止', TIMED_OUT: '已超时', OUTPUT_LIMIT: '输出已截断', INTERRUPTED: '已中断' }
let loading = false, dirty = false, disposed = false, version = 0

async function load() {
  if (loading) { dirty = true; return }
  loading = true
  const current = version
  try {
    const values = await api<CommandExecution[]>(`/runs/${props.runId}/commands`)
    if (!disposed && current === version) {
      commands.value = values
      if (error.value === '命令记录读取失败，请刷新重试。') error.value = ''
    }
  } catch { if (!disposed) error.value = '命令记录读取失败，请刷新重试。' }
  finally { loading = false; if (dirty && !disposed) { dirty = false; void load() } }
}

async function decide(command: CommandExecution, action: 'approve' | 'reject' | 'stop') {
  if (busy.value) return
  busy.value = true; error.value = ''; version++
  try {
    const value = await api<CommandExecution>(`/commands/${command.id}/${action}`, {})
    if (!disposed) commands.value = commands.value.map(item => item.id === value.id ? value : item)
  } catch (cause) { if (!disposed) error.value = cause instanceof Error ? cause.message : '操作结果暂时无法确认，请刷新记录。' }
  finally { busy.value = false; if (!disposed) void load() }
}

function streamMode(id: string): 'all' | 'stdout' | 'stderr' {
  return streams.value[id] || 'all'
}

function combinedRaw(command: CommandExecution): string {
  const mode = streamMode(command.id)
  if (mode === 'stdout') return command.stdout || ''
  if (mode === 'stderr') return command.stderr || ''
  if (command.stdout && command.stderr) return `${command.stdout}\n${command.stderr}`
  return command.stdout || command.stderr || ''
}

function renderedOutput(command: CommandExecution) {
  return formatCommandOutput(combinedRaw(command), {
    query: queries.value[command.id] || '',
    expanded: !!expanded.value[command.id],
  })
}

async function copyText(key: string, text: string) {
  try {
    await navigator.clipboard.writeText(stripAnsi(text))
    copiedKey.value = key
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedKey.value = '' }, 1600)
  } catch { /* ignore clipboard failure */ }
}

function retry() { error.value = ''; void load() }
onMounted(load)
watch(() => props.revision, load)
watch(commands, values => {
  emit('activity', values.some(value => value.status === 'REVIEWING') ? '智能审批命令中'
    : values.some(value => value.status === 'PENDING') ? '等待命令审批'
    : values.some(value => ['APPROVED', 'RUNNING', 'STOPPING'].includes(value.status)) ? '正在执行命令' : '')
  void nextTick(() => {
    for (const cmd of values) {
      if (cmd.status === 'RUNNING' && !queries.value[cmd.id]?.trim()) {
        const el = outputRefs.get(cmd.id)
        if (el) el.scrollTop = el.scrollHeight
      }
    }
  })
}, { immediate: true })
onUnmounted(() => { disposed = true; clearTimeout(copyTimer) })
</script>
<template>
  <section v-if="commands.length || error" class="command-reviews" aria-label="命令执行与审批">
    <h3>终端 <span>{{ commands.length }}</span></h3>
    <p v-if="error" class="dialog-error" role="alert">{{ error }} <button type="button" @click="retry">刷新记录</button></p>
    <article v-for="command in commands" :key="command.id" class="command-card" :aria-label="`${command.purpose}，${labels[command.status] || command.status}`">
      <details class="command-details" :open="['REVIEWING', 'PENDING', 'APPROVED', 'RUNNING', 'STOPPING', 'FAILED', 'TIMED_OUT'].includes(command.status)">
      <summary><span v-if="['REVIEWING', 'APPROVED', 'RUNNING', 'STOPPING'].includes(command.status)" class="loading-indicator" aria-hidden="true"></span><span class="command-summary-title">{{ command.purpose }}</span><span v-if="decidedByLabel(command.decidedBy, command.status)" class="command-decided">{{ decidedByLabel(command.decidedBy, command.status) }}</span><span class="command-status" :data-status="command.status">{{ labels[command.status] || command.status }}</span></summary>
      <header class="command-head">
        <strong>{{ command.shell }}</strong>
        <button type="button" class="command-inline-btn" :title="copiedKey === `cmd:${command.id}` ? '已复制命令' : '复制命令'" @click="copyText(`cmd:${command.id}`, command.command)">
          <UiIcon :name="copiedKey === `cmd:${command.id}` ? 'check' : 'copy'" :size="13" /><span>{{ copiedKey === `cmd:${command.id}` ? '已复制' : '复制命令' }}</span>
        </button>
      </header>
      <pre class="command-source command-source-spaced" aria-label="待执行命令"><code>{{ command.command }}</code></pre>
      <div class="command-meta"><span>{{ command.directory }}</span><span>超时 {{ command.timeoutSeconds }} 秒<span v-if="command.exitCode !== null"> · 退出码 {{ command.exitCode }}</span></span></div>
      <p v-if="['REVIEWING', 'PENDING'].includes(command.status)" class="command-notice">批准后以本机权限运行，可修改文件或访问网络；等待计入任务超时。</p>
      <details v-if="command.stdout || command.stderr" :open="['RUNNING', 'STOPPING', 'FAILED', 'TIMED_OUT', 'OUTPUT_LIMIT'].includes(command.status)" class="command-output">
        <summary>终端输出 <small v-if="renderedOutput(command).totalLines">（{{ renderedOutput(command).totalLines }} 行）</small></summary>
        <div class="command-output-toolbar">
          <div v-if="command.stdout && command.stderr" class="command-stream-tabs" role="tablist" aria-label="输出流筛选">
            <button type="button" :class="{ active: streamMode(command.id) === 'all' }" @click="streams[command.id] = 'all'">全部</button>
            <button type="button" :class="{ active: streamMode(command.id) === 'stdout' }" @click="streams[command.id] = 'stdout'">stdout</button>
            <button type="button" :class="{ active: streamMode(command.id) === 'stderr' }" @click="streams[command.id] = 'stderr'">stderr</button>
          </div>
          <div class="command-filter-wrap">
            <input
              v-model="queries[command.id]"
              type="text"
              class="command-output-filter"
              placeholder="过滤输出行…"
              aria-label="过滤命令输出"
            />
            <button v-if="queries[command.id]" type="button" class="command-filter-clear" aria-label="清空过滤" @click="queries[command.id] = ''"><UiIcon name="close" :size="11" /></button>
          </div>
          <button type="button" class="command-inline-btn" :class="{ active: wrapLines[command.id] }" @click="wrapLines[command.id] = !wrapLines[command.id]">换行</button>
          <button type="button" class="command-inline-btn" @click="copyText(`out:${command.id}`, combinedRaw(command))">
            <UiIcon :name="copiedKey === `out:${command.id}` ? 'check' : 'copy'" :size="12" /><span>{{ copiedKey === `out:${command.id}` ? '已复制' : '复制输出' }}</span>
          </button>
        </div>
        <div v-if="queries[command.id]?.trim()" class="command-output-stats">
          匹配 {{ renderedOutput(command).matchedLines }} / {{ renderedOutput(command).totalLines }} 行
        </div>
        <div v-else-if="renderedOutput(command).hiddenLines > 0" class="command-output-stats">
          已省略前 {{ renderedOutput(command).hiddenLines }} 行，仅显示最新部分
          <button type="button" class="command-expand-btn" @click="expanded[command.id] = true">展开全部 {{ renderedOutput(command).totalLines }} 行</button>
        </div>
        <div v-else-if="expanded[command.id] && renderedOutput(command).totalLines > 120" class="command-output-stats">
          已展开全部 {{ renderedOutput(command).totalLines }} 行
          <button type="button" class="command-expand-btn" @click="expanded[command.id] = false">收起至尾部</button>
        </div>
        <pre :ref="el => setOutputRef(command.id, el)" tabindex="0" class="command-output-pre" :class="{ wrap: wrapLines[command.id], 'is-stderr': streamMode(command.id) === 'stderr' }" aria-label="终端输出内容" v-html="highlightedOutputHtml(command)"></pre>
      </details>
      <footer>
        <span role="status">{{ command.detail || (command.status === 'PENDING' ? '确认命令后允许本次执行。' : '') }}</span>
        <div v-if="['REVIEWING', 'PENDING'].includes(command.status)">
          <button type="button" :disabled="busy" @click="decide(command, 'reject')">拒绝</button>
          <button type="button" class="primary" :disabled="busy || !active" @click="decide(command, 'approve')">批准并执行</button>
        </div>
        <button v-else-if="['APPROVED', 'RUNNING', 'STOPPING'].includes(command.status)" type="button" :disabled="busy || command.status === 'STOPPING'" @click="decide(command, 'stop')">停止命令</button>
      </footer>
      </details>
      <p v-if="['FAILED', 'TIMED_OUT', 'OUTPUT_LIMIT', 'INTERRUPTED'].includes(command.status)" class="command-failure">{{ command.detail || labels[command.status] }}</p>
    </article>
  </section>
</template>
<style scoped>
.command-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.command-source-spaced {
  margin-top: 12px;
}
.command-output-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin: 0 0 8px;
  padding: 0 14px;
}
.command-stream-tabs {
  display: inline-flex;
  border: 0.5px solid var(--border);
  border-radius: 6px;
  overflow: hidden;
}
.command-stream-tabs button {
  min-height: 24px;
  height: 24px;
  border: none;
  background: transparent;
  color: var(--muted);
  font-size: var(--font-caption);
  padding: 0 8px;
  cursor: pointer;
}
.command-stream-tabs button.active {
  background: var(--accent-soft);
  color: var(--accent);
}
.command-filter-wrap {
  position: relative;
  flex: 1;
  min-width: 120px;
  display: flex;
  align-items: center;
}
.command-output-filter {
  width: 100%;
  height: 24px;
  padding: 0 24px 0 8px;
  border: 0.5px solid var(--border);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: var(--font-caption);
}
.command-filter-clear {
  position: absolute;
  right: 3px;
  width: 18px;
  height: 18px;
  min-height: 18px;
  padding: 0;
  border: 0;
  border-radius: 4px;
  display: grid;
  place-items: center;
  background: transparent;
  color: var(--muted);
}
.command-filter-clear:hover {
  color: var(--text);
  background: var(--hover);
}
.command-inline-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 24px;
  height: 24px;
  padding: 0 8px;
  border: 0.5px solid var(--border);
  border-radius: 6px;
  background: var(--surface);
  color: var(--muted);
  font-size: var(--font-caption);
  cursor: pointer;
}
.command-inline-btn:hover,
.command-inline-btn.active {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, var(--border));
}
.command-output-stats {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 0 14px 6px;
  font-size: var(--font-caption);
  color: var(--muted);
}
.command-expand-btn {
  min-height: 22px;
  padding: 0 4px;
  border: none;
  background: transparent;
  color: var(--accent);
  font-size: var(--font-caption);
  cursor: pointer;
}
.command-output-pre.is-stderr {
  color: var(--danger);
}
.command-output-pre.wrap {
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
