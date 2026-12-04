<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { api, decidedByLabel } from './api'
import UiIcon from './UiIcon.vue'
interface Approval { id: string; pluginName: string; pluginVersion: string; serverName: string; toolName: string; arguments: string; status: string; detail: string; decidedBy: string | null }
const props = defineProps<{ runId: string; revision: string; active: boolean }>()
const emit = defineEmits<{ activity: [value: string] }>()
const approvals = ref<Approval[]>([]), error = ref(''), busy = ref(false)
const loadIssues = ref<{ installationId: string; name: string; server: string; message: string }[]>([])
const copiedId = ref('')
let copyTimer: ReturnType<typeof setTimeout> | undefined
const labels: Record<string, string> = { REVIEWING: '智能审批中', PENDING: '等待审批', APPROVED: '已批准', RUNNING: '调用中', COMPLETED: '已完成', FAILED: '调用失败', UNKNOWN: '结果未知', CANCELLED: '已取消', INTERRUPTED: '已中断', REJECTED: '已拒绝' }
let disposed = false, loading = false, dirty = false, generation = 0
function formatArguments(raw: string): string {
  if (!raw || !raw.trim()) return '无参数'
  try { return JSON.stringify(JSON.parse(raw), null, 2) } catch { return raw }
}
async function copyArgs(value: Approval) {
  try {
    await navigator.clipboard.writeText(formatArguments(value.arguments))
    copiedId.value = value.id
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => { copiedId.value = '' }, 1600)
  } catch { /* ignore clipboard failure */ }
}
async function load() {
  if (loading) { dirty = true; return }
  loading = true; const version = generation
  try {
    const [decisions, snapshot] = await Promise.all([api<Approval[]>(`/runs/${props.runId}/external-approvals`), api<{ loadIssues?: typeof loadIssues.value }>(`/runs/${props.runId}/plugins`)])
    if (!disposed && version === generation) { approvals.value = decisions; loadIssues.value = snapshot.loadIssues || []; if (error.value === '插件记录读取失败，请刷新重试。') error.value = '' }
  } catch { if (!disposed) error.value = '插件记录读取失败，请刷新重试。' }
  finally { loading = false; if (dirty && !disposed) { dirty = false; void load() } }
}
async function decide(value: Approval, approved: boolean) {
  busy.value = true; generation++
  try { await api(`/external-approvals/${value.id}/decision`, { approved }) }
  catch (cause) { if (!disposed) error.value = cause instanceof Error ? cause.message : '审批失败' }
  finally { busy.value = false; if (!disposed) void load() }
}
watch(() => props.revision, load)
watch(approvals, values => emit('activity', values.some(value => value.status === 'REVIEWING') ? '智能审批插件工具中'
  : values.some(value => value.status === 'PENDING') ? '等待插件工具审批' : values.some(value => ['APPROVED', 'RUNNING'].includes(value.status)) ? '正在调用插件工具' : ''), { immediate: true })
onMounted(load)
onUnmounted(() => { disposed = true; clearTimeout(copyTimer) })
</script>
<template>
  <section v-if="approvals.length || loadIssues.length || error" class="command-reviews" aria-label="插件与外部工具审批">
    <h3>扩展工具 <span v-if="approvals.length">{{ approvals.length }}</span></h3>
    <article v-if="loadIssues.length" class="command-card plugin-issues-card">
      <details class="command-details">
        <summary><span class="command-summary-title">部分扩展本次不可用</span><span class="command-status" data-status="PENDING">{{ loadIssues.length }} 项</span></summary>
        <ul class="plugin-issues-list">
          <li v-for="(issue, index) in loadIssues" :key="index"><strong>{{ issue.name }}{{ issue.server ? ' / ' + issue.server : '' }}</strong>：{{ issue.message }}</li>
        </ul>
      </details>
    </article>
    <p v-if="error" role="alert" class="dialog-error">{{ error }} <button type="button" @click="load">刷新</button></p>
    <article v-for="value in approvals" :key="value.id" class="command-card">
      <details :open="['REVIEWING', 'PENDING', 'APPROVED', 'RUNNING', 'UNKNOWN'].includes(value.status)" class="command-details">
        <summary>
          <span v-if="['REVIEWING', 'APPROVED', 'RUNNING'].includes(value.status)" class="loading-indicator" aria-hidden="true"></span>
          <span class="command-summary-title">{{ value.pluginName }} · {{ value.toolName }}</span>
          <span v-if="decidedByLabel(value.decidedBy, value.status)" class="command-decided">{{ decidedByLabel(value.decidedBy, value.status) }}</span>
          <span class="command-status" :data-status="value.status">{{ labels[value.status] || value.status }}</span>
        </summary>
        <header class="plugin-tool-head">
          <span class="plugin-tool-meta">{{ value.pluginName }} {{ value.pluginVersion }} / {{ value.serverName }} / {{ value.toolName }}</span>
          <button type="button" class="plugin-copy-btn" :title="copiedId === value.id ? '已复制参数' : '复制参数'" @click="copyArgs(value)">
            <UiIcon :name="copiedId === value.id ? 'check' : 'copy'" :size="12" /><span>{{ copiedId === value.id ? '已复制' : '复制参数' }}</span>
          </button>
        </header>
        <pre class="command-source"><code>{{ formatArguments(value.arguments) }}</code></pre>
        <p v-if="['REVIEWING', 'PENDING'].includes(value.status)" class="command-notice">仅批准当前工具与参数，外部工具可能产生副作用；等待计入任务超时。</p>
        <footer v-if="value.detail || ['REVIEWING', 'PENDING'].includes(value.status)"><span role="status">{{ value.detail }}</span><div v-if="['REVIEWING', 'PENDING'].includes(value.status)"><button type="button" :disabled="busy" @click="decide(value, false)">拒绝</button><button type="button" class="primary" :disabled="busy || !active" @click="decide(value, true)">批准本次调用</button></div></footer>
      </details>
    </article>
  </section>
</template>
<style scoped>
.plugin-issues-list {
  margin: 0;
  padding: 10px 14px 12px 28px;
  font-size: var(--font-caption);
  line-height: 1.65;
  color: var(--muted);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.plugin-issues-list strong {
  color: var(--text);
  font-weight: 560;
}
.plugin-tool-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px 0;
}
.plugin-tool-meta {
  min-width: 0;
  font-size: var(--font-caption);
  color: var(--muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.plugin-copy-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 24px;
  height: 24px;
  padding: 0 8px;
  border: 0.5px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--surface);
  color: var(--muted);
  font-size: var(--font-caption);
  flex-shrink: 0;
}
.plugin-copy-btn:hover {
  color: var(--accent);
  border-color: color-mix(in srgb, var(--accent) 40%, var(--border));
}
</style>
