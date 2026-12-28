<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, isActive, type Run, type RunStep, type SubagentRun, type ToolExecution } from './api'
import { toolImageUrl } from './desktopControl'
import { browserToolImageUrl, parseAllToolImageMarkers, type ParsedToolImageRef } from './browserControl'
import { buildTimeline, condenseTimeline, elapsedSeconds, exploreSummary, formatDuration, isBusy, latestTodos, toolLabel } from './executionTimeline'
import MarkdownContent from './MarkdownContent.vue'
import UiIcon from './UiIcon.vue'

const props = defineProps<{ run: Run; revision: string; subagents?: SubagentRun[] }>()
const emit = defineEmits<{ answer: [value: string]; loaded: [] }>()
const steps = ref<RunStep[]>([])
const tools = ref<ToolExecution[]>([])
// 首次加载前无法区分"旧记录"和"尚未读取"，避免先把整段输出当回答显示。
const loaded = ref(false)
const error = ref('')
// 用户手动展开或收起后不再自动切换。
const userOpen = ref<boolean | null>(null)
const now = ref(Date.now())
let loading = false, dirty = false, disposed = false
let ticker: ReturnType<typeof setInterval> | undefined
let throttle: ReturnType<typeof setTimeout> | undefined

const active = computed(() => isActive(props.run))
const timeline = computed(() => loaded.value || error.value ? buildTimeline(props.run.output, steps.value, tools.value, active.value) : { items: [], answer: '' })
const condensed = computed(() => condenseTimeline(timeline.value.items))
const showBrief = ref(false)
// 最新正文始终可见，展开执行过程也只展示一次。
const liveText = computed(() => {
  const last = timeline.value.items.at(-1)
  return active.value && last?.kind === 'text' ? last.text : ''
})
const visibleItems = computed(() => {
  const items = showBrief.value ? timeline.value.items : condensed.value.items
  return liveText.value ? items.slice(0, -1) : items
})
const todos = computed(() => latestTodos(tools.value))
const todosDone = computed(() => todos.value.filter(todo => todo.status === 'completed').length)
const currentTodo = computed(() => todos.value.find(todo => todo.status === 'in_progress'))
const open = computed(() => userOpen.value ?? (active.value
  ? props.subagents?.some(child => isActive(child.run)) || false
  : !timeline.value.answer.trim()))
const elapsed = computed(() => elapsedSeconds(steps.value, now.value))
const summary = computed(() => {
  const latest = tools.value.filter(tool => isBusy(tool) && tool.name !== 'update_todos').at(-1)
  const action = latest ? toolLabel(latest) : null
  const progress = action ? [action.verb, action.target].filter(Boolean).join(' ') : '正在处理'
  const parts = [active.value ? progress : elapsed.value ? `已处理 ${formatDuration(elapsed.value)}` : '执行过程']
  if (active.value && elapsed.value) parts[0] += ` ${formatDuration(elapsed.value)}`
  const calls = tools.value.filter(tool => tool.name !== 'update_todos').length
  if (calls) parts.push(`${calls} 次工具调用`)
  return parts.join(' · ')
})
const statusLabels: Record<string, string> = { PENDING: '等待执行', FAILED: '失败', SKIPPED: '未执行', CANCELLED: '已取消', INTERRUPTED: '已中断' }
/** delegate_task 调用对应的子智能体运行；子运行创建前为空。 */
const childOf = (tool: ToolExecution) => props.subagents?.find(value => value.parentCallId === tool.callId)
const childRevision = (child: SubagentRun) => `${props.revision}:${child.run.status}:${child.run.output.length}`
const stopping = ref<Record<string, boolean>>({})
const stopErrors = ref<Record<string, string>>({})
const brokenImages = ref<Record<string, boolean>>({})
const imageRetries = ref<Record<string, number>>({})
const lightbox = ref<{ imageId: string; url: string; title: string; zoomed: boolean; broken: boolean } | null>(null)
const lightboxDialog = ref<HTMLDialogElement>()
let lightboxTrigger: HTMLElement | null = null

function parsedToolOutput(tool: ToolExecution) {
  return parseAllToolImageMarkers(tool.output)
}

function shotKey(callId: string, ref: ParsedToolImageRef) {
  return `${callId}:${ref.kind}:${ref.imageId}`
}

function shotSrc(callId: string, ref: ParsedToolImageRef) {
  const base = ref.kind === 'browser' ? browserToolImageUrl(props.run.id, ref.imageId) : toolImageUrl(props.run.id, ref.imageId)
  const retry = imageRetries.value[shotKey(callId, ref)] ?? 0
  return retry > 0 ? `${base}?retry=${retry}` : base
}

function markImageBroken(callId: string, ref: ParsedToolImageRef, broken: boolean) {
  const key = shotKey(callId, ref)
  if (!!brokenImages.value[key] === broken) return
  brokenImages.value = { ...brokenImages.value, [key]: broken }
}

function retryImage(callId: string, ref: ParsedToolImageRef) {
  const key = shotKey(callId, ref)
  brokenImages.value = { ...brokenImages.value, [key]: false }
  imageRetries.value = { ...imageRetries.value, [key]: (imageRetries.value[key] ?? 0) + 1 }
}

async function openLightbox(tool: ToolExecution, ref: ParsedToolImageRef, index: number) {
  const label = toolLabel(tool)
  const title = `${label.verb}${label.target ? ` · ${label.target}` : ''} · 截图 #${index + 1}`
  lightboxTrigger = document.activeElement instanceof HTMLElement ? document.activeElement : null
  lightbox.value = {
    imageId: ref.imageId,
    url: shotSrc(tool.callId, ref),
    title,
    zoomed: false,
    broken: false,
  }
  await nextTick()
  if (!lightboxDialog.value?.open) lightboxDialog.value?.showModal()
}

function closeLightbox() {
  lightboxDialog.value?.close()
  lightbox.value = null
  void nextTick(() => {
    if (lightboxTrigger?.isConnected) lightboxTrigger.focus({ preventScroll: true })
  })
}

function onLightboxBackdropClick(event: MouseEvent) {
  if (event.target === lightboxDialog.value) closeLightbox()
}

async function stopChild(child: SubagentRun) {
  stopping.value[child.run.id] = true; stopErrors.value[child.run.id] = ''
  try { await api<Run>(`/runs/${child.run.id}/cancel`, {}) } catch (cause) {
    stopping.value[child.run.id] = false
    stopErrors.value[child.run.id] = cause instanceof Error ? `停止失败：${cause.message}` : '停止失败，请重试。'
  }
}
const duration = (tool: ToolExecution) => tool.startedAt && tool.finishedAt ? Math.round((Date.parse(tool.finishedAt) - Date.parse(tool.startedAt)) / 1000) : 0
function formatRawArguments(tool: ToolExecution): string {
  try {
    const parsed = JSON.parse(tool.arguments)
    if (tool.name === 'external_agent_tool' && parsed && typeof parsed === 'object') {
      const input = (parsed as Record<string, unknown>).input
      if (input === undefined || input === null || input === '') return '无参数'
      return typeof input === 'string' ? input : JSON.stringify(input, null, 2)
    }
    return JSON.stringify(parsed, null, 2)
  } catch { return tool.arguments || '无参数' }
}

async function load() {
  if (loading) { dirty = true; return }
  loading = true
  try {
    const [nextSteps, nextTools] = await Promise.all([api<RunStep[]>(`/runs/${props.run.id}/steps`), api<ToolExecution[]>(`/runs/${props.run.id}/tools`)])
    if (!disposed) {
      steps.value = nextSteps; tools.value = nextTools; error.value = ''
      loaded.value = true
      await nextTick()
      if (!disposed) emit('loaded')
    }
  } catch { if (!disposed) error.value = '执行过程读取失败，暂按完整输出显示。' }
  finally { loading = false; if (dirty && !disposed) { dirty = false; void load() } }
}
// 流式思考会频繁推送事件，合并 300ms 内的变化再读取。
function scheduleLoad() {
  if (throttle) return
  throttle = setTimeout(() => { throttle = undefined; void load() }, 300)
}
// 运行中每秒刷新耗时，结束后停止计时。
watch(active, value => {
  clearInterval(ticker); ticker = undefined
  if (value) ticker = setInterval(() => { now.value = Date.now() }, 1000)
}, { immediate: true })
watch(() => props.revision, scheduleLoad)
// 读取完成前不上报，避免父组件误判为"没有回答"。
watch(() => [loaded.value || !!error.value, timeline.value.answer] as const, ([ready, value]) => { if (ready) emit('answer', value) }, { immediate: true })
onMounted(load)
onUnmounted(() => { disposed = true; clearInterval(ticker); clearTimeout(throttle) })
</script>

<template>
  <details v-if="todos.length" class="run-todos" aria-label="任务进度">
    <summary class="run-todos-title"><UiIcon class="detail-chevron" name="chevron" :size="12" /><strong>{{ active && currentTodo ? currentTodo.content : '任务进度' }}</strong><span>{{ todosDone }}/{{ todos.length }}</span></summary>
    <progress :value="todosDone" :max="todos.length" aria-label="已完成步骤"></progress>
    <ol>
      <li v-for="(todo, index) in todos" :key="index" :data-status="todo.status">
        <span v-if="todo.status === 'in_progress' && active" class="loading-indicator"></span>
        <span v-else class="todo-mark" aria-hidden="true">{{ todo.status === 'completed' ? '✓' : '' }}</span>
        <span class="todo-content">{{ todo.content }}</span>
        <span class="sr-only">{{ todo.status === 'completed' ? '已完成' : todo.status === 'in_progress' ? '进行中' : '待处理' }}</span>
      </li>
    </ol>
  </details>
  <section v-if="visibleItems.length || condensed.hidden || error" class="run-process" aria-label="执行过程">
    <button type="button" class="process-toggle" :aria-expanded="open" :aria-controls="`process-${run.id}`" @click="userOpen = !open">
      <span v-if="active" class="loading-indicator"></span>
      <UiIcon class="process-chevron" :class="{ open }" name="chevron" :size="13" />
      <span class="process-summary" :title="summary">{{ summary }}</span>
    </button>
    <p v-if="error" class="process-error" role="alert">{{ error }} <button type="button" @click="load">重试</button></p>
    <div v-if="open" :id="`process-${run.id}`" class="process-body">
      <template v-for="item in visibleItems" :key="item.key">
        <details v-if="item.kind === 'reasoning'" class="process-reasoning">
          <summary><UiIcon name="reasoning" :size="13" /><span>{{ item.live ? '正在思考…' : `思考了 ${formatDuration(item.seconds)}` }}</span><UiIcon class="detail-chevron" name="chevron" :size="12" /></summary>
          <p>{{ item.text }}</p>
        </details>
        <MarkdownContent v-else-if="item.kind === 'text'" class="process-text" :content="item.text" />
        <details v-else-if="item.kind === 'explore'" class="process-group">
          <summary><span v-if="item.tools.some(isBusy)" class="loading-indicator"></span><UiIcon v-else name="search" :size="13" /><span>{{ exploreSummary(item.tools) }}</span><UiIcon class="detail-chevron" name="chevron" :size="12" /></summary>
          <div class="process-group-items">
            <details v-for="tool in item.tools" :key="tool.callId" class="process-tool">
              <summary><UiIcon :name="toolLabel(tool).icon" :size="13" /><span>{{ toolLabel(tool).verb }}</span><code v-if="toolLabel(tool).target" :title="toolLabel(tool).target">{{ toolLabel(tool).target }}</code><span v-if="parsedToolOutput(tool).images.length" class="tool-image-badge" title="包含截图"><UiIcon name="image" :size="11" />{{ parsedToolOutput(tool).images.length }}</span><span v-if="statusLabels[tool.status]" class="tool-status" :class="tool.status.toLowerCase()">{{ statusLabels[tool.status] }}</span><UiIcon class="detail-chevron" name="chevron" :size="12" /></summary>
              <details v-if="parsedToolOutput(tool).images.length" class="desktop-shot-fold" open>
                <summary><UiIcon name="image" :size="12" /><span>截图预览（{{ parsedToolOutput(tool).images.length }} 张）</span><UiIcon class="detail-chevron" name="chevron" :size="11" /></summary>
                <div class="desktop-shot-grid">
                  <template v-for="(imgRef, imgIdx) in parsedToolOutput(tool).images" :key="shotKey(tool.callId, imgRef)">
                    <div v-if="brokenImages[shotKey(tool.callId, imgRef)]" class="desktop-shot-expired" role="status">
                      <UiIcon name="image" :size="18" />
                      <span>截图已过期或不可用</span>
                      <button type="button" @click="retryImage(tool.callId, imgRef)">重试加载</button>
                    </div>
                    <button v-else type="button" class="desktop-shot-thumb" :aria-label="`放大查看截图 ${imgIdx + 1}`" @click="openLightbox(tool, imgRef, imgIdx)">
                      <img :src="shotSrc(tool.callId, imgRef)" :alt="`工具截图 ${imgIdx + 1}`" loading="lazy" @load="markImageBroken(tool.callId, imgRef, false)" @error="markImageBroken(tool.callId, imgRef, true)" />
                      <span class="desktop-shot-thumb-caption"><span>截图 #{{ imgIdx + 1 }}</span><UiIcon name="zoom-in" :size="12" /></span>
                    </button>
                  </template>
                </div>
              </details>
              <pre v-if="parsedToolOutput(tool).cleanedText || !parsedToolOutput(tool).images.length">{{ parsedToolOutput(tool).cleanedText || '等待工具结果…' }}</pre>
            </details>
          </div>
        </details>
        <details v-else-if="item.tool.name === 'delegate_task' && childOf(item.tool)" class="process-tool process-subagent">
          <summary>
            <span v-if="isActive(childOf(item.tool)!.run)" class="loading-indicator"></span><UiIcon v-else :name="toolLabel(item.tool).icon" :size="13" />
            <span>{{ toolLabel(item.tool).verb }}</span><code v-if="toolLabel(item.tool).target" :title="toolLabel(item.tool).target">{{ toolLabel(item.tool).target }}</code>
            <span v-if="statusLabels[item.tool.status]" class="tool-status" :class="item.tool.status.toLowerCase()">{{ statusLabels[item.tool.status] }}</span>
            <button v-if="isActive(childOf(item.tool)!.run)" type="button" class="subagent-stop" :disabled="stopping[childOf(item.tool)!.run.id] || childOf(item.tool)!.run.status === 'CANCELLING'" @click.stop.prevent="stopChild(childOf(item.tool)!)">停止</button>
            <small v-else-if="duration(item.tool) > 1">{{ formatDuration(duration(item.tool)) }}</small>
            <UiIcon class="detail-chevron" name="chevron" :size="12" />
          </summary>
          <div class="subagent-body">
            <RunTimeline :run="childOf(item.tool)!.run" :revision="childRevision(childOf(item.tool)!)" />
            <p v-if="childOf(item.tool)!.run.detail" :class="['FAILED', 'TIMED_OUT', 'INTERRUPTED'].includes(childOf(item.tool)!.run.status) ? 'process-error' : 'subagent-notice'">{{ childOf(item.tool)!.run.detail }}</p>
            <p v-if="stopErrors[childOf(item.tool)!.run.id]" class="process-error" role="alert">{{ stopErrors[childOf(item.tool)!.run.id] }}</p>
          </div>
        </details>
        <details v-else class="process-tool">
          <summary>
            <span v-if="isBusy(item.tool)" class="loading-indicator"></span><UiIcon v-else :name="toolLabel(item.tool).icon" :size="13" />
            <span>{{ toolLabel(item.tool).verb }}</span><code v-if="toolLabel(item.tool).target" :title="toolLabel(item.tool).target">{{ toolLabel(item.tool).target }}</code>
            <span v-if="parsedToolOutput(item.tool).images.length" class="tool-image-badge" title="包含截图"><UiIcon name="image" :size="11" />{{ parsedToolOutput(item.tool).images.length }}</span>
            <span v-if="statusLabels[item.tool.status]" class="tool-status" :class="item.tool.status.toLowerCase()">{{ statusLabels[item.tool.status] }}</span>
            <small v-if="duration(item.tool) > 1">{{ formatDuration(duration(item.tool)) }}</small>
            <UiIcon class="detail-chevron" name="chevron" :size="12" />
          </summary>
          <template v-if="toolLabel(item.tool).raw"><strong>参数</strong><pre>{{ formatRawArguments(item.tool) }}</pre><strong>结果</strong></template>
          <details v-if="parsedToolOutput(item.tool).images.length" class="desktop-shot-fold" open>
            <summary><UiIcon name="image" :size="12" /><span>截图预览（{{ parsedToolOutput(item.tool).images.length }} 张）</span><UiIcon class="detail-chevron" name="chevron" :size="11" /></summary>
            <div class="desktop-shot-grid">
              <template v-for="(imgRef, imgIdx) in parsedToolOutput(item.tool).images" :key="shotKey(item.tool.callId, imgRef)">
                <div v-if="brokenImages[shotKey(item.tool.callId, imgRef)]" class="desktop-shot-expired" role="status">
                  <UiIcon name="image" :size="18" />
                  <span>截图已过期或不可用</span>
                  <button type="button" @click="retryImage(item.tool.callId, imgRef)">重试加载</button>
                </div>
                <button v-else type="button" class="desktop-shot-thumb" :aria-label="`放大查看截图 ${imgIdx + 1}`" @click="openLightbox(item.tool, imgRef, imgIdx)">
                  <img :src="shotSrc(item.tool.callId, imgRef)" :alt="`工具截图 ${imgIdx + 1}`" loading="lazy" @load="markImageBroken(item.tool.callId, imgRef, false)" @error="markImageBroken(item.tool.callId, imgRef, true)" />
                  <span class="desktop-shot-thumb-caption"><span>截图 #{{ imgIdx + 1 }}</span><UiIcon name="zoom-in" :size="12" /></span>
                </button>
              </template>
            </div>
          </details>
          <pre v-if="parsedToolOutput(item.tool).cleanedText || !parsedToolOutput(item.tool).images.length">{{ parsedToolOutput(item.tool).cleanedText || (isBusy(item.tool) ? '等待工具结果…' : '无输出') }}</pre>
        </details>
      </template>
      <button v-if="condensed.hidden" type="button" class="process-more" @click="showBrief = !showBrief">{{ showBrief ? '收起简短思考' : `显示 ${condensed.hidden} 段简短思考` }}</button>
    </div>
  </section>
  <MarkdownContent v-if="liveText || timeline.answer" :content="liveText || timeline.answer" :streaming="active" />
  <Teleport to="body">
    <dialog
      v-if="lightbox"
      ref="lightboxDialog"
      class="desktop-lightbox-dialog"
      :aria-label="lightbox.title"
      @cancel.prevent="closeLightbox"
      @keydown.esc.stop
      @click="onLightboxBackdropClick"
    >
      <header class="desktop-lightbox-head">
        <div class="desktop-lightbox-title">
          <UiIcon name="image" :size="15" />
          <strong>{{ lightbox.title }}</strong>
          <code>{{ lightbox.imageId }}</code>
        </div>
        <div class="desktop-lightbox-controls">
          <button
            v-if="!lightbox.broken"
            type="button"
            @click="lightbox.zoomed = !lightbox.zoomed"
          >
            <UiIcon name="zoom-in" :size="13" />
            <span>{{ lightbox.zoomed ? '适应窗口' : '原始尺寸' }}</span>
          </button>
          <a :href="lightbox.url" target="_blank" rel="noopener noreferrer">
            <UiIcon name="external" :size="13" />
            <span>新标签打开</span>
          </a>
          <button type="button" class="icon-button" aria-label="关闭截图预览" @click="closeLightbox">
            <UiIcon name="close" :size="18" />
          </button>
        </div>
      </header>
      <div class="desktop-lightbox-stage" :class="{ 'is-zoomed': lightbox.zoomed }">
        <div v-if="lightbox.broken" class="desktop-lightbox-error" role="status">
          <UiIcon name="warning" :size="24" />
          <span>截图已过期或无法加载（{{ lightbox.imageId }}）</span>
        </div>
        <img
          v-else
          :src="lightbox.url"
          :alt="lightbox.title"
          @error="lightbox.broken = true"
        />
      </div>
    </dialog>
  </Teleport>
</template>

<style scoped>
.run-todos { margin-bottom: 8px; font-size: var(--font-caption); }
.run-todos progress { display: block; appearance: none; width: 100%; height: 4px; border: 0; border-radius: 4px; background: var(--border); overflow: hidden; margin-bottom: 12px; }
.run-todos progress::-webkit-progress-bar { background: var(--border); }
.run-todos progress::-webkit-progress-value { background: var(--accent); transition: width .2s ease; }
.run-todos progress::-moz-progress-bar { background: var(--accent); }
.run-todos-title { margin: 0; color: var(--text); }
.run-todos[open] .run-todos-title { margin-bottom: 8px; }
.run-todos-title .detail-chevron { margin-left: 0; }
.run-todos-title strong { font-weight: 550; overflow-wrap: anywhere; }
.run-todos-title span { padding: 1px 8px; border-radius: 999px; background: var(--subtle); color: var(--muted); font-weight: 500; font-variant-numeric: tabular-nums; }
.run-todos ol { margin: 0; padding: 0; list-style: none; display: flex; flex-direction: column; gap: 5px; }
.run-todos li { display: flex; align-items: center; gap: 8px; line-height: 1.6; color: var(--muted); }
.run-todos li[data-status="in_progress"] { color: var(--text); font-weight: 560; }
.run-todos li[data-status="completed"] .todo-content { text-decoration: line-through; color: var(--faint); }
.todo-mark { display: inline-flex; align-items: center; justify-content: center; width: 15px; height: 15px; flex-shrink: 0; border: 1px solid var(--border-strong); border-radius: 50%; font-size: 10px; color: var(--success); }
.run-todos li[data-status="completed"] .todo-mark { border-color: color-mix(in srgb, var(--success) 45%, var(--border)); background: var(--success-bg); }
.run-todos li[data-status="in_progress"] .todo-mark { border-color: var(--accent); }
.todo-content { min-width: 0; overflow-wrap: anywhere; }
.run-process { margin-bottom: 16px; font-size: var(--font-caption); color: var(--muted); }
.process-toggle[aria-expanded=true] { background: var(--accent-soft); color: var(--accent); }
.process-toggle { display: inline-flex; align-items: center; max-width: 100%; gap: 8px; min-height: 30px; padding: 4px 8px; border: 0.5px solid transparent; background: transparent; color: var(--muted); font-size: var(--font-caption); font-weight: 500; border-radius: var(--radius-md); }
.process-summary { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.process-toggle:hover { color: var(--text); background: var(--subtle); border-color: var(--border); }
.process-chevron { transition: transform .18s cubic-bezier(.22, 1, .36, 1); }
.process-chevron.open { transform: rotate(90deg); }
.detail-chevron { margin-left: auto; color: var(--faint); opacity: .55; transition: transform .16s cubic-bezier(.22, 1, .36, 1), opacity .14s ease; }
summary:hover .detail-chevron { opacity: 1; }
details[open] > summary .detail-chevron { transform: rotate(90deg); opacity: .85; }
summary small + .detail-chevron, summary .subagent-stop + .detail-chevron { margin-left: 4px; }
.process-body { margin: 8px 0 0 11px; padding-left: 14px; border-left: 1.5px solid var(--border); display: flex; flex-direction: column; gap: 4px; animation: arrive .16s ease-out; }
summary { display: flex; align-items: center; gap: 7px; min-height: 28px; padding: 0 6px; margin-left: -6px; cursor: pointer; list-style: none; line-height: 1.6; border-radius: var(--radius-sm); transition: background-color .14s ease, color .14s ease; }
summary::-webkit-details-marker { display: none; }
summary:hover { color: var(--text); background: color-mix(in srgb, var(--hover) 72%, transparent); }
summary > span, summary > code { min-width: 0; }
summary .ui-icon, summary .loading-indicator { flex-shrink: 0; }
code { font: var(--font-caption)/1.6 ui-monospace, 'Cascadia Code', Consolas, monospace; color: var(--text); overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
small { margin-left: auto; color: var(--faint); font-variant-numeric: tabular-nums; flex-shrink: 0; }
.process-reasoning p { margin: 4px 0 8px 20px; padding: 8px 12px; border-radius: var(--radius-md); background: color-mix(in srgb, var(--subtle) 55%, transparent); color: var(--muted); font-style: italic; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.75; max-height: 320px; overflow-y: auto; }
.process-text { margin: 6px 0; color: var(--text); }
.process-group-items { margin: 2px 0 6px 6px; padding-left: 12px; border-left: 1px solid var(--border); }
.tool-status { padding: 1px 7px; border-radius: 999px; background: var(--subtle); color: var(--faint); flex-shrink: 0; }
.tool-status.failed { background: var(--danger-bg); color: var(--danger); }
.tool-status.pending { background: var(--warning-bg); color: var(--warning); }
.process-tool strong { display: block; margin: 6px 0 4px 20px; color: var(--muted); font-weight: 550; }
pre { margin: 4px 0 8px 20px; padding: 10px 12px; border: 0.5px solid var(--border); border-radius: var(--radius-md); background: var(--code-bg); color: var(--muted); white-space: pre-wrap; overflow-wrap: anywhere; max-height: 260px; overflow-y: auto; font: var(--font-caption)/1.7 ui-monospace, 'Cascadia Code', Consolas, monospace; }
.process-more { align-self: flex-start; padding: 2px 8px; margin-left: -6px; min-height: 24px; border: 0; background: transparent; color: var(--faint); font-size: var(--font-caption); border-radius: var(--radius-sm); }
.process-more:hover { color: var(--text); background: var(--hover); }
.process-error { margin: 4px 0; color: var(--danger); }
.subagent-notice { margin: 4px 0; color: var(--muted); }
.subagent-body { margin: 4px 0 8px 6px; padding-left: 12px; border-left: 1px solid var(--border); }
.subagent-stop { margin-left: auto; padding: 0 8px; min-height: 22px; border: 0.5px solid var(--border-strong); border-radius: var(--radius-sm); background: transparent; color: var(--muted); font-size: var(--font-caption); flex-shrink: 0; }
.subagent-stop:hover:not(:disabled) { color: var(--danger); border-color: var(--danger); }
</style>
