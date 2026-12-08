<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { activeDesktopControl, refreshDesktopControlStatus, triggerDesktopEmergencyStop } from '../desktopControl'
import UiIcon from '../UiIcon.vue'
import BotDebugCard from './BotDebugCard.vue'
import BotLookAvatar from './BotLookAvatar.vue'
import LevelUpCard from './LevelUpCard.vue'
import {
  botApi,
  botTierLabel,
  type BotCard,
  type BotChange,
  type BotDebugContext,
  type BotDebugTrace,
  type BotTask,
  type IslandNotice,
} from './api'

const DEBUG_STORAGE_KEY = 'harness.bots.debugMode'

const props = defineProps<{
  card: BotCard | null
  allBots?: BotCard[]
  notice: IslandNotice | null
  recentNotices: IslandNotice[]
  version?: string
}>()

const emit = defineEmits<{
  openTask: [task: BotTask]
  cancelTask: [taskId: string]
  selectBot: [botId: string]
  dismissNotice: []
  hoverChange: [hovered: boolean]
}>()

const wrapRef = ref<HTMLElement>()
const expanded = ref(false)
const showLevelGuide = ref(false)
const debugMode = ref(typeof window !== 'undefined' && window.localStorage.getItem(DEBUG_STORAGE_KEY) === '1')
const debugContext = ref<BotDebugContext | null>(null)
const debugTraces = ref<BotDebugTrace[]>([])
const debugChanges = ref<BotChange[]>([])
const debugLoading = ref(false)
const desktopStopping = ref(false)

async function stopDesktopControl() {
  if (desktopStopping.value) return
  desktopStopping.value = true
  try {
    await triggerDesktopEmergencyStop()
    await refreshDesktopControlStatus().catch(() => {})
  } catch {
    // 忽略瞬时错误，用户仍可通过快捷键或横幅急停
  } finally {
    desktopStopping.value = false
  }
}

const activeTask = computed(() => props.card?.activeTasks[0] || null)
const crossBotReply = computed(() => {
  const n = props.notice
  if (!n || !props.card) return null
  if (n.kind !== 'BOT_REPLIED' || !n.botId || n.botId === props.card.bot.id) return null
  const sender = props.allBots?.find(b => b.bot.id === n.botId) || null
  return { notice: n, sender }
})

const contextGaugePct = computed(() => {
  const ctx = debugContext.value
  if (!ctx || ctx.windowTokens <= 0) return 0
  const used = ctx.measured?.inputTokens || ctx.totalEstimatedTokens
  return Math.min(100, Math.round((used / ctx.windowTokens) * 100))
})

const contextGaugeLabel = computed(() => {
  const ctx = debugContext.value
  if (!ctx || ctx.windowTokens <= 0) return ''
  const used = ctx.measured?.inputTokens || ctx.totalEstimatedTokens
  const fmt = (n: number) => (n >= 1000 ? `${(n / 1000).toFixed(n >= 10_000 ? 0 : 1)}k` : String(n))
  return `${fmt(used)}/${fmt(ctx.windowTokens)}`
})

async function loadDebugData() {
  const botId = props.card?.bot.id
  if (!botId || !debugMode.value) return
  debugLoading.value = true
  try {
    const [ctx, traces, changes] = await Promise.all([
      botApi.debugContext(botId),
      botApi.debugTraces(botId),
      botApi.debugChanges(botId),
    ])
    if (props.card?.bot.id === botId) {
      debugContext.value = ctx
      debugTraces.value = traces
      debugChanges.value = changes
    }
  } catch { /* ignore transient error */ }
  finally {
    debugLoading.value = false
  }
}

function setDebugMode(enabled: boolean) {
  debugMode.value = enabled
  try { window.localStorage.setItem(DEBUG_STORAGE_KEY, enabled ? '1' : '0') } catch { /* ignore */ }
  if (enabled) {
    void loadDebugData()
  }
}

function onGlobalKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && expanded.value) {
    event.stopPropagation()
    expanded.value = false
  }
}

function onGlobalPointerDown(event: PointerEvent) {
  if (!expanded.value) return
  if (wrapRef.value && !wrapRef.value.contains(event.target as Node)) {
    expanded.value = false
  }
}

onMounted(() => {
  window.addEventListener('keydown', onGlobalKeydown)
  window.addEventListener('pointerdown', onGlobalPointerDown)
  if (debugMode.value && props.card?.bot.id) {
    void loadDebugData()
  }
})

onUnmounted(() => {
  window.removeEventListener('keydown', onGlobalKeydown)
  window.removeEventListener('pointerdown', onGlobalPointerDown)
})

const TIERS = [
  { name: '新手', range: 'Lv.1–9', cls: 'tier-novice' },
  { name: '熟练', range: 'Lv.10–29', cls: 'tier-adept' },
  { name: '资深', range: 'Lv.30–59', cls: 'tier-senior' },
  { name: '专家（柔光扫光）', range: 'Lv.60–98', cls: 'tier-expert' },
  { name: '满级大师（彩虹流光）', range: 'Lv.99', cls: 'tier-master' },
]

watch(() => props.card?.bot.id, () => {
  expanded.value = false
  showLevelGuide.value = false
  debugContext.value = null
  debugTraces.value = []
  debugChanges.value = []
  if (debugMode.value && props.card?.bot.id) {
    void loadDebugData()
  }
})

watch([expanded, () => props.version], ([isOpen]) => {
  if (debugMode.value && props.card?.bot.id && (isOpen || !debugContext.value)) {
    void loadDebugData()
  }
})

const levelUpInfo = computed(() => {
  const n = props.notice
  if (!n || n.kind !== 'LEVEL_UP') return null
  const target = props.allBots?.find(b => b.bot.id === n.botId) || props.card
  if (!target) return null
  const match = /Lv\.?\s*(\d+)/i.exec(`${n.title} ${n.detail}`)
  const lv = match ? Number(match[1]) : target.experience.level
  return { card: target, level: Math.max(2, lv) }
})

function formatNoticeTime(iso: string): string {
  const ts = new Date(iso).getTime()
  if (Number.isNaN(ts)) return ''
  const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000))
  if (diffSec < 60) return '刚刚'
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`
  const d = new Date(ts)
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

const mode = computed<'desktop' | 'levelup' | 'reply' | 'notice' | 'task' | 'replying' | 'idle'>(() => {
  if (activeDesktopControl.value?.active) return 'desktop'
  if (levelUpInfo.value) return 'levelup'
  if (crossBotReply.value) return 'reply'
  if (props.notice) return 'notice'
  if (activeTask.value) return 'task'
  if (props.card?.status === 'REPLYING') return 'replying'
  return 'idle'
})

const canExpand = computed(() => !!props.card && mode.value !== 'desktop' && mode.value !== 'levelup')
const isTrayOpen = computed(() => (expanded.value && !!props.card) || (mode.value === 'levelup' && !!levelUpInfo.value))

function onPillClick() {
  if (!canExpand.value) return
  expanded.value = !expanded.value
}
</script>

<template>
  <div
    ref="wrapRef"
    class="island-wrap"
    @mouseenter="emit('hoverChange', true)"
    @mouseleave="emit('hoverChange', false)"
  >
    <!-- Single-Container Liquid-Morphing Dynamic Island -->
    <div
      v-if="card || notice || activeDesktopControl?.active"
      class="dynamic-island-shell"
      :class="[
        `is-${mode}`,
        {
          'is-expanded': isTrayOpen,
          'is-debug-open': expanded && debugMode && !!card,
          'is-levelup-open': mode === 'levelup' && !!levelUpInfo && !expanded,
          'is-failed': notice?.kind === 'TASK_FAILED',
          'is-debug': debugMode,
        },
      ]"
      role="region"
      aria-label="灵动岛"
    >
      <!-- Top Capsule Bar (always smoothly morphing in place) -->
      <div
        v-if="!(mode === 'levelup' && levelUpInfo && !expanded)"
        class="island-pill-bar"
        :class="{ 'is-clickable': canExpand && mode !== 'reply' && mode !== 'desktop' }"
        :role="canExpand && mode !== 'reply' && mode !== 'desktop' ? 'button' : undefined"
        :tabindex="canExpand && mode !== 'reply' && mode !== 'desktop' ? 0 : undefined"
        :aria-expanded="canExpand ? expanded : undefined"
        @click="mode !== 'reply' && mode !== 'desktop' && onPillClick()"
        @keydown.enter.prevent="mode !== 'reply' && mode !== 'desktop' && onPillClick()"
        @keydown.space.prevent="mode !== 'reply' && mode !== 'desktop' && onPillClick()"
      >
        <!-- Desktop Control Urgent Pill -->
        <template v-if="mode === 'desktop' && activeDesktopControl?.active">
          <span class="island-pulse is-danger" aria-hidden="true"></span>
          <UiIcon name="monitor" :size="14" />
          <span class="island-title">AI 操控 {{ activeDesktopControl.targetApp || '本机桌面' }}</span>
          <span v-if="activeDesktopControl.action" class="island-sub">{{ activeDesktopControl.action }}</span>
          <button type="button" class="island-desktop-stop" :disabled="desktopStopping" @click.stop="stopDesktopControl">
            {{ desktopStopping ? '急停中…' : '急停' }}
          </button>
        </template>

        <!-- Cross-Bot Reply Quick Jump -->
        <template v-else-if="mode === 'reply' && crossBotReply && !expanded">
          <BotLookAvatar
            v-if="crossBotReply.sender"
            :shape="crossBotReply.sender.bot.shape"
            :color="crossBotReply.sender.bot.color"
            :avatar-url="crossBotReply.sender.avatarUrl"
            :outfit-json="crossBotReply.sender.bot.outfitJson"
            :size="22"
            :bling="false"
          />
          <span class="island-title">{{ crossBotReply.notice.botName }}</span>
          <span class="island-sub">{{ crossBotReply.notice.detail }}</span>
          <button
            type="button"
            class="island-reply-open"
            @click.stop="emit('selectBot', crossBotReply.notice.botId); emit('dismissNotice')"
          >
            查看
          </button>
          <button type="button" class="island-reply-dismiss" aria-label="稍后查看" @click.stop="emit('dismissNotice')">
            <UiIcon name="close" :size="11" />
          </button>
        </template>

        <!-- System / Task Notice -->
        <template v-else-if="mode === 'notice' && notice">
          <span class="island-pulse" :class="notice.kind === 'TASK_FAILED' ? 'is-danger' : 'is-success'"></span>
          <span class="island-title">{{ notice.title }}</span>
          <span v-if="notice.detail" class="island-sub">{{ notice.detail }}</span>
        </template>

        <!-- Active Background Task -->
        <template v-else-if="mode === 'task' && activeTask && card">
          <span class="island-pulse is-info" aria-hidden="true"></span>
          <span class="island-title">{{ activeTask.statusText || activeTask.title }}</span>
          <span class="island-progress-mini" aria-hidden="true"><span></span></span>
        </template>

        <!-- Streaming Reply Live Equalizer -->
        <template v-else-if="mode === 'replying' && card">
          <span class="island-eq" aria-hidden="true"><i></i><i></i><i></i><i></i></span>
          <span class="island-title">{{ card.bot.name }} 回复中…</span>
          <span class="island-level" :class="`tier-${card.experience.tier.toLowerCase()}`">Lv.{{ card.experience.level }}</span>
        </template>

        <!-- Quiet Idle / Queued -->
        <template v-else-if="card">
          <span class="island-pulse is-idle" aria-hidden="true"></span>
          <span class="island-idle-text">{{ card.status === 'QUEUED' ? `${card.queuedCount} 条排队` : '待命中' }}</span>
          <span class="island-level" :class="`tier-${card.experience.tier.toLowerCase()}`">Lv.{{ card.experience.level }}</span>
        </template>

        <!-- Optional Debug Token Gauge -->
        <template v-if="debugMode && debugContext && mode !== 'desktop' && mode !== 'reply'">
          <span class="island-sep" aria-hidden="true"></span>
          <span class="island-gauge" :title="`上下文占用 ${contextGaugePct}% (${contextGaugeLabel})`">
            <span class="island-gauge-track">
              <span class="island-gauge-fill" :class="{ 'is-warn': contextGaugePct >= 75 }" :style="{ width: `${contextGaugePct}%` }"></span>
            </span>
            <span class="island-gauge-text">{{ contextGaugeLabel }}</span>
          </span>
        </template>
      </div>

      <!-- Fluid Morphing Tray (expands smoothly inside the SAME island shell!) -->
      <div class="island-morph-tray" :class="{ 'is-open': isTrayOpen }">
        <div class="island-morph-tray-inner">
          <!-- Level-Up Celebration Card -->
          <LevelUpCard
            v-if="mode === 'levelup' && levelUpInfo && !expanded"
            :card="levelUpInfo.card"
            :new-level="levelUpInfo.level"
            @dismiss="emit('dismissNotice')"
          />

          <!-- Debug Mode Expanded Panel -->
          <BotDebugCard
            v-else-if="expanded && card && debugMode"
            :card="card"
            :context="debugContext"
            :traces="debugTraces"
            :changes="debugChanges"
            :loading="debugLoading"
            @close="expanded = false"
            @toggle-debug="setDebugMode"
            @refresh="loadDebugData"
          />

          <!-- Normal Mode Expanded Panel -->
          <div v-else-if="expanded && card" class="island-expanded-content">
            <div class="island-popover-head">
              <div class="island-popover-bot">
                <BotLookAvatar
                  :shape="card.bot.shape"
                  :color="card.bot.color"
                  :avatar-url="card.avatarUrl"
                  :outfit-json="card.bot.outfitJson"
                  :size="36"
                  :tier="card.experience.tier"
                  :progress="card.experience.progress"
                  show-ring
                  bling
                />
                <div class="island-popover-ident">
                  <strong>{{ card.bot.name }}</strong>
                  <button type="button" class="island-level-toggle" @click="showLevelGuide = !showLevelGuide">
                    Lv.{{ card.experience.level }} · {{ botTierLabel(card.experience.tier) }} · {{ card.experience.xp }} XP {{ showLevelGuide ? '▴' : '▾' }}
                  </button>
                </div>
              </div>
              <div class="island-debug-head-actions">
                <button type="button" class="island-debug-pill" title="开启调试模式（查看上下文/追踪/变更）" @click="setDebugMode(true)">
                  Debug
                </button>
                <button type="button" class="icon-button" aria-label="收起灵动岛" @click="expanded = false">
                  <UiIcon name="close" :size="14" />
                </button>
              </div>
            </div>

            <div class="island-xp-bar"><span :style="{ width: `${Math.round(card.experience.progress * 100)}%` }"></span></div>

            <section v-if="showLevelGuide" class="island-section island-level-guide">
              <header>成长与段位规则</header>
              <p class="island-xp-rules">对话 +10 XP · 普通任务 +15 XP · 按做法完成任务 +30 XP · 沉淀新做法 +50 XP</p>
              <div v-for="t in TIERS" :key="t.name" class="island-tier-row">
                <span class="island-tier-dot" :class="t.cls"></span>
                <span>{{ t.name }}</span>
                <small>{{ t.range }}</small>
              </div>
            </section>

            <section v-if="card.activeTasks.length" class="island-section">
              <header>运行中的后台任务（{{ card.activeTasks.length }}）</header>
              <div v-for="task in card.activeTasks" :key="task.id" class="island-task-row">
                <button type="button" class="island-task-open" @click="expanded = false; emit('openTask', task)">
                  <span class="island-eq is-sm" aria-hidden="true"><i></i><i></i><i></i></span>
                  <span>{{ task.statusText ? `${task.title} · ${task.statusText}` : task.title }}</span>
                </button>
                <button type="button" class="island-task-stop" title="取消任务" @click="emit('cancelTask', task.id)">停止</button>
              </div>
            </section>

            <section v-if="recentNotices.length" class="island-section">
              <header>最近动态</header>
              <button
                v-for="item in recentNotices.slice(-6).reverse()"
                :key="item.id"
                type="button"
                class="island-notice-row"
                @click="if (item.botId) { expanded = false; emit('selectBot', item.botId) }"
              >
                <div class="island-notice-top">
                  <strong>{{ item.title }}</strong>
                  <span v-if="item.createdAt" class="island-notice-time">{{ formatNoticeTime(item.createdAt) }}</span>
                </div>
                <small>{{ item.detail }}</small>
              </button>
            </section>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
