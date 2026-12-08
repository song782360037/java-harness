<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  DesktopControlApiError,
  canGrantSessionAll,
  canGrantSessionApp,
  decideDesktopApproval,
  desktopApprovalDecidedByLabel,
  desktopApprovalStatusLabel,
  desktopToolDisplayName,
  fetchRunDesktopApprovals,
  formatDesktopControlError,
  type DesktopApproval,
  type DesktopApprovalScope,
} from './desktopControl'
import UiIcon from './UiIcon.vue'

const props = defineProps<{
  runId: string
  subagentRunIds?: string[]
  revision: string
  active: boolean
}>()

const emit = defineEmits<{ activity: [value: string] }>()

const approvals = ref<DesktopApproval[]>([])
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

async function fetchOne(id: string): Promise<DesktopApproval[]> {
  try {
    return await fetchRunDesktopApprovals(id)
  } catch (cause) {
    if (cause instanceof DesktopControlApiError && cause.status === 404) return []
    throw cause
  }
}

async function load() {
  if (loading) {
    dirty = true
    return
  }
  loading = true
  const version = generation
  try {
    const batches = await Promise.all(targetRunIds.value.map(id => fetchOne(id)))
    if (disposed || version !== generation) return
    const merged: DesktopApproval[] = []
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
    if (error.value === '桌面操作审批记录读取失败，请刷新重试。') error.value = ''
  } catch {
    if (!disposed) error.value = '桌面操作审批记录读取失败，请刷新重试。'
  } finally {
    loading = false
    if (dirty && !disposed) {
      dirty = false
      void load()
    }
  }
}

async function decide(item: DesktopApproval, approved: boolean, scope?: DesktopApprovalScope) {
  if (busyId.value) return
  if (approved && !props.active) return
  if (approved && scope === 'SESSION_APP' && !canGrantSessionApp(item)) return
  if (approved && scope === 'SESSION_ALL' && !canGrantSessionAll(item)) return
  busyId.value = item.id
  error.value = ''
  generation++
  try {
    const updated = await decideDesktopApproval(item.id, approved, approved ? scope ?? 'ONCE' : undefined)
    if (!disposed) {
      approvals.value = approvals.value.map(value => (value.id === updated.id ? updated : value))
    }
  } catch (cause) {
    if (!disposed) {
      error.value = formatDesktopControlError(cause, '提交桌面审批决定失败，请刷新重试。').message
    }
  } finally {
    busyId.value = ''
    if (!disposed) void load()
  }
}

function retry() {
  error.value = ''
  void load()
}

watch([() => props.revision, subagentKey], () => {
  void load()
})

watch(
  approvals,
  values => {
    const hasPending = values.some(item => item.status === 'PENDING')
    const hasRunning = values.some(item => item.status === 'APPROVED' || item.status === 'RUNNING')
    emit('activity', hasPending ? '等待桌面操作审批' : hasRunning ? '正在执行桌面操作' : '')
  },
  { immediate: true },
)

onMounted(load)
onUnmounted(() => {
  disposed = true
})
</script>

<template>
  <section v-if="approvals.length || error" class="desktop-approvals" aria-label="本机桌面操作审批">
    <p v-if="error" class="dialog-error desktop-approvals-error" role="alert">
      <span>{{ error }}</span>
      <button type="button" @click="retry">刷新</button>
    </p>

    <article
      v-for="item in pendingApprovals"
      :key="item.id"
      class="desktop-pending-card"
      :class="{ 'is-high-risk': item.highRisk }"
      :aria-label="`${item.targetApp || '本机桌面'} · ${item.actionSummary || desktopToolDisplayName(item.toolName)}`"
    >
      <div class="desktop-pending-main">
        <div class="desktop-pending-info">
          <UiIcon :name="item.highRisk ? 'warning' : 'monitor'" :size="15" />
          <span v-if="item.targetApp" class="desktop-app-badge" :title="item.targetApp">{{ item.targetApp }}</span>
          <span v-if="item.highRisk" class="desktop-risk-badge">高风险</span>
          <span class="desktop-pending-summary" :title="item.windowTitle || undefined">
            {{ item.actionSummary || desktopToolDisplayName(item.toolName) }}
          </span>
        </div>
        <p v-if="item.highRisk && item.detail" class="desktop-pending-reason">{{ item.detail }}</p>
      </div>
      <div class="desktop-pending-actions">
        <button type="button" :disabled="!!busyId" @click="decide(item, false)">拒绝</button>
        <button
          v-if="canGrantSessionApp(item)"
          type="button"
          :disabled="!!busyId || !active"
          @click="decide(item, true, 'SESSION_APP')"
        >
          本会话允许该应用
        </button>
        <button
          v-if="canGrantSessionAll(item)"
          type="button"
          :disabled="!!busyId || !active"
          @click="decide(item, true, 'SESSION_ALL')"
        >
          本会话自主执行
        </button>
        <button
          type="button"
          class="primary"
          :disabled="!!busyId || !active"
          @click="decide(item, true, 'ONCE')"
        >
          {{ busyId === item.id ? '处理中…' : '允许本次' }}
        </button>
      </div>
    </article>

    <details v-if="settledApprovals.length" class="desktop-settled-fold">
      <summary>
        <span v-if="hasRunningSettled" class="loading-indicator" aria-hidden="true"></span>
        <UiIcon v-else name="monitor" :size="13" />
        <span>桌面确认记录 · {{ settledApprovals.length }} 条</span>
        <span v-if="hasRunningSettled" class="desktop-settled-running">执行中</span>
        <UiIcon class="desktop-settled-chevron" name="chevron" :size="12" />
      </summary>
      <ul class="desktop-settled-list">
        <li v-for="item in settledApprovals" :key="item.id" class="desktop-settled-row">
          <span v-if="item.status === 'APPROVED' || item.status === 'RUNNING'" class="loading-indicator" aria-hidden="true"></span>
          <span v-if="item.targetApp" class="desktop-app-badge" :title="item.targetApp">{{ item.targetApp }}</span>
          <span v-if="item.highRisk" class="desktop-risk-badge">高风险</span>
          <span class="desktop-settled-summary" :title="item.detail || item.actionSummary">
            {{ item.actionSummary || desktopToolDisplayName(item.toolName) }}
          </span>
          <span
            v-if="desktopApprovalDecidedByLabel(item.decidedBy, item.status, item.grantScope)"
            class="command-decided"
          >
            {{ desktopApprovalDecidedByLabel(item.decidedBy, item.status, item.grantScope) }}
          </span>
          <span class="command-status" :data-status="item.status">{{ desktopApprovalStatusLabel(item.status) }}</span>
        </li>
      </ul>
    </details>
  </section>
</template>
