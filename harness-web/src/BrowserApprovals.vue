<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  BrowserControlApiError,
  browserApprovalStatusLabel,
  browserToolDisplayName,
  browserTriggerLabel,
  decideBrowserApproval,
  fetchRunBrowserApprovals,
  type BrowserApproval,
  type BrowserApprovalScope,
} from './browserControl'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  runId: string
  subagentRunIds?: string[]
  revision: string
  active: boolean
}>()

const emit = defineEmits<{ activity: [value: string] }>()

const approvals = ref<BrowserApproval[]>([])
const error = ref('')
const busyId = ref('')

let disposed = false
let loading = false
let dirty = false
let generation = 0

const targetRunIds = computed(() => {
  const seen = new Set<string>()
  const ids: string[] = []
  for (const id of [props.runId, ...(props.subagentRunIds ?? [])]) {
    if (!id || seen.has(id)) continue
    seen.add(id)
    ids.push(id)
  }
  return ids
})

const subagentKey = computed(() => targetRunIds.value.join(','))
const pendingApprovals = computed(() => approvals.value.filter(item => item.status === 'PENDING'))
const settledApprovals = computed(() => approvals.value.filter(item => item.status !== 'PENDING'))
const hasRunningSettled = computed(() =>
  settledApprovals.value.some(item => item.status === 'APPROVED' || item.status === 'RUNNING'),
)

async function fetchOne(id: string): Promise<BrowserApproval[]> {
  try {
    return await fetchRunBrowserApprovals(id)
  } catch (cause) {
    if (cause instanceof BrowserControlApiError && cause.status === 404) return []
    throw cause
  }
}

async function load() {
  if (loading) { dirty = true; return }
  loading = true
  const version = generation
  try {
    const batches = await Promise.all(targetRunIds.value.map(id => fetchOne(id)))
    if (disposed || version !== generation) return
    const merged: BrowserApproval[] = []
    const seen = new Set<string>()
    for (const batch of batches) {
      for (const item of batch) {
        if (!item?.id || seen.has(item.id)) continue
        seen.add(item.id)
        merged.push(item)
      }
    }
    merged.sort((a, b) => (a.createdAt || '').localeCompare(b.createdAt || ''))
    approvals.value = merged
    if (error.value === '浏览器操作审批记录读取失败，请刷新重试。') error.value = ''
  } catch {
    if (!disposed) error.value = '浏览器操作审批记录读取失败，请刷新重试。'
  } finally {
    loading = false
    if (dirty && !disposed) {
      dirty = false
      void load()
    }
  }
}

async function decide(item: BrowserApproval, approved: boolean, scope?: BrowserApprovalScope) {
  if (busyId.value) return
  if (approved && !props.active) return
  busyId.value = item.id
  error.value = ''
  generation++
  try {
    const updated = await decideBrowserApproval(item.id, approved, approved ? scope ?? 'ONCE' : undefined)
    if (!disposed) {
      approvals.value = approvals.value.map(v => (v.id === updated.id ? updated : v))
    }
  } catch (cause) {
    if (!disposed) {
      error.value = cause instanceof Error ? cause.message : '提交浏览器审批失败，请刷新重试。'
    }
  } finally {
    busyId.value = ''
    if (!disposed) void load()
  }
}

watch([() => props.revision, subagentKey], () => { void load() })
watch(
  approvals,
  values => {
    const hasPending = values.some(item => item.status === 'PENDING')
    const hasRunning = values.some(item => item.status === 'APPROVED' || item.status === 'RUNNING')
    emit('activity', hasPending ? '等待浏览器操作审批' : hasRunning ? '正在执行浏览器操作' : '')
  },
  { immediate: true },
)

onMounted(load)
onUnmounted(() => { disposed = true })
</script>

<template>
  <section v-if="approvals.length || error" class="desktop-approvals" aria-label="内置浏览器操作审批">
    <p v-if="error" class="dialog-error desktop-approvals-error" role="alert">
      <span>{{ error }}</span>
      <button type="button" @click="error = ''; void load()">刷新</button>
    </p>

    <article
      v-for="item in pendingApprovals"
      :key="item.id"
      class="desktop-pending-card is-high-risk"
      :aria-label="`${browserTriggerLabel(item.triggerKind)} · ${item.actionSummary || browserToolDisplayName(item.toolName)}`"
    >
      <div class="desktop-pending-main">
        <div class="desktop-pending-info">
          <UiIcon name="globe" :size="15" />
          <strong>{{ browserTriggerLabel(item.triggerKind) }}</strong>
          <span v-if="item.targetDomain" class="desktop-pending-app">{{ item.targetDomain }}</span>
          <span class="desktop-pending-tool">{{ browserToolDisplayName(item.toolName) }}</span>
        </div>
        <p class="desktop-pending-summary">{{ item.actionSummary || item.detail }}</p>
        <p v-if="item.targetUrl" class="desktop-pending-detail">{{ item.targetUrl }}</p>
      </div>
      <div class="desktop-pending-actions">
        <button
          type="button"
          class="primary"
          :disabled="!!busyId || !active"
          @click="decide(item, true, 'ONCE')"
        >
          批准本次
        </button>
        <button
          v-if="item.triggerKind === 'SENSITIVE_DOMAIN' && item.targetDomain"
          type="button"
          :disabled="!!busyId || !active"
          @click="decide(item, true, 'SESSION_DOMAIN')"
        >
          本会话信任该域名
        </button>
        <button
          type="button"
          class="danger"
          :disabled="!!busyId"
          @click="decide(item, false)"
        >
          拒绝
        </button>
      </div>
    </article>

    <details v-if="settledApprovals.length" class="desktop-settled-list" :open="hasRunningSettled || undefined">
      <summary>已处理 {{ settledApprovals.length }} 条浏览器审批</summary>
      <ul>
        <li v-for="item in settledApprovals" :key="item.id">
          <strong>{{ browserTriggerLabel(item.triggerKind) }}</strong>
          <span>{{ item.actionSummary || browserToolDisplayName(item.toolName) }}</span>
          <em>{{ browserApprovalStatusLabel(item.status) }}</em>
        </li>
      </ul>
    </details>
  </section>
</template>
