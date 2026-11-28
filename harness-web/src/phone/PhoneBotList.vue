<script setup lang="ts">
import { computed, ref } from 'vue'
import UiIcon from '../UiIcon.vue'
import BotLookAvatar from '../bots/BotLookAvatar.vue'
import {
  botStatusLabel,
  type BotCard,
  type BotLanDevice,
  type BotSection,
  type PendingBotApproval,
} from '../bots/api'
import { normalizeLanAvatarUrl } from './lanApi'

const props = defineProps<{
  bots: BotCard[]
  sections: BotSection[]
  botMap: Map<string, BotCard>
  device: BotLanDevice | null
  allowRemoteApproval: boolean
  approvals: PendingBotApproval[]
  themeIconName: 'monitor' | 'moon' | 'sun'
  themeTitle: string
}>()

const emit = defineEmits<{
  toggleTheme: []
  openBot: [botId: string]
  approval: [commandId: string, approve: boolean]
}>()

const searchQuery = ref('')
const showHiddenBots = ref(false)

const filteredBots = computed<BotCard[]>(() => {
  const q = searchQuery.value.trim().toLowerCase()
  if (!q) return props.bots.filter(c => !c.bot.hidden)
  return props.bots.filter(c =>
    c.bot.name.toLowerCase().includes(q)
    || c.bot.roleSummary.toLowerCase().includes(q)
    || c.preview.toLowerCase().includes(q),
  )
})

const pinnedBots = computed(() =>
  filteredBots.value.filter(c => c.bot.pinned).sort((a, b) => a.bot.ordinal - b.bot.ordinal),
)

const sectionedGroups = computed(() => {
  const sortedSections = [...props.sections].sort((a, b) => a.ordinal - b.ordinal)
  const nonPinned = filteredBots.value.filter(c => !c.bot.pinned)
  const groups: { id: string; name: string; bots: BotCard[] }[] = []
  const knownIds = new Set(sortedSections.map(s => s.id))
  for (const sec of sortedSections) {
    const list = nonPinned.filter(c => c.bot.sectionId === sec.id).sort((a, b) => a.bot.ordinal - b.bot.ordinal)
    if (list.length) groups.push({ id: sec.id, name: sec.name, bots: list })
  }
  const ungrouped = nonPinned
    .filter(c => !c.bot.sectionId || !knownIds.has(c.bot.sectionId))
    .sort((a, b) => a.bot.ordinal - b.bot.ordinal)
  if (ungrouped.length) {
    groups.push({ id: '__ungrouped__', name: groups.length ? '其他成员' : '全部成员', bots: ungrouped })
  }
  return groups
})

const hiddenBots = computed(() =>
  searchQuery.value.trim() ? [] : props.bots.filter(c => c.bot.hidden),
)
</script>

<template>
  <header class="phone-header">
    <div class="phone-header-title">
      <div class="phone-header-copy">
        <h1>Bot 团队</h1>
        <small>{{ bots.length }} 位成员 · 仅查看对话与任务</small>
      </div>
    </div>
    <span v-if="device" class="phone-device-pill" :title="device.name">{{ device.name }}</span>
    <button type="button" class="phone-icon-btn" :title="themeTitle" @click="emit('toggleTheme')">
      <UiIcon :name="themeIconName" :size="16" />
    </button>
  </header>

  <main class="phone-list-scroll">
    <!-- Pending Remote Approvals -->
    <section v-if="allowRemoteApproval && approvals.length" class="phone-approvals-box">
      <div class="phone-approvals-head">
        <UiIcon name="shield" :size="15" />
        <span>待确认命令（{{ approvals.length }}）</span>
      </div>
      <div v-for="item in approvals" :key="item.commandId" class="phone-approval-item">
        <div class="phone-card-row">
          <strong>{{ item.taskTitle || '后台任务命令' }}</strong>
          <small style="color: var(--muted)">{{ botMap.get(item.botId)?.bot.name || 'Bot' }}</small>
        </div>
        <pre class="phone-approval-cmd">{{ item.commandText }}</pre>
        <small v-if="item.purpose" style="color: var(--muted)">{{ item.purpose }}</small>
        <div class="phone-approval-actions">
          <button type="button" class="primary" @click="emit('approval', item.commandId, true)">批准执行</button>
          <button type="button" @click="emit('approval', item.commandId, false)">拒绝</button>
        </div>
      </div>
    </section>

    <!-- Search -->
    <div class="phone-search-box">
      <UiIcon name="search" :size="15" />
      <input v-model="searchQuery" type="search" placeholder="搜索 Bot 名称或职责…" />
      <button v-if="searchQuery" type="button" class="icon-button" @click="searchQuery = ''">
        <UiIcon name="close" :size="13" />
      </button>
    </div>

    <!-- Pinned Bots -->
    <section v-if="pinnedBots.length">
      <div class="phone-section-label"><span>置顶</span><span>{{ pinnedBots.length }}</span></div>
      <div class="phone-bot-group">
        <button
          v-for="card in pinnedBots"
          :key="card.bot.id"
          type="button"
          class="phone-bot-row"
          @click="emit('openBot', card.bot.id)"
        >
          <BotLookAvatar
            :shape="card.bot.shape"
            :color="card.bot.color"
            :avatar-url="normalizeLanAvatarUrl(card.avatarUrl)"
            :outfit-json="card.bot.outfitJson"
            :size="44"
            :status="card.status"
            :progress="card.experience.progress"
            show-ring
          />
          <div class="phone-bot-info">
            <div class="phone-bot-top">
              <strong>{{ card.bot.name }}</strong>
              <span class="phone-lvl-chip">Lv.{{ card.experience.level }}</span>
            </div>
            <span
              class="phone-bot-preview"
              :class="{ 'is-live': card.status === 'WORKING' || card.status === 'REPLYING' }"
            >
              {{ card.activeTasks?.[0]?.statusText || card.preview || card.bot.roleSummary || '随时待命' }}
            </span>
          </div>
          <div class="phone-bot-right">
            <span v-if="card.unreadCount > 0" class="phone-unread-badge">
              {{ card.unreadCount > 99 ? '99+' : card.unreadCount }}
            </span>
            <span
              v-else-if="card.status !== 'IDLE'"
              class="phone-status-pill"
              :class="{ 'is-working': card.status === 'WORKING' || card.status === 'REPLYING', 'is-failed': card.status === 'FAILED' }"
            >
              {{ botStatusLabel(card.status) }}
            </span>
            <UiIcon name="chevron" :size="15" style="color: var(--faint)" />
          </div>
        </button>
      </div>
    </section>

    <!-- Sectioned & Ungrouped Bots -->
    <section v-for="group in sectionedGroups" :key="group.id">
      <div class="phone-section-label"><span>{{ group.name }}</span><span>{{ group.bots.length }}</span></div>
      <div class="phone-bot-group">
        <button
          v-for="card in group.bots"
          :key="card.bot.id"
          type="button"
          class="phone-bot-row"
          @click="emit('openBot', card.bot.id)"
        >
          <BotLookAvatar
            :shape="card.bot.shape"
            :color="card.bot.color"
            :avatar-url="normalizeLanAvatarUrl(card.avatarUrl)"
            :outfit-json="card.bot.outfitJson"
            :size="44"
            :status="card.status"
            :progress="card.experience.progress"
            show-ring
          />
          <div class="phone-bot-info">
            <div class="phone-bot-top">
              <strong>{{ card.bot.name }}</strong>
              <span class="phone-lvl-chip">Lv.{{ card.experience.level }}</span>
            </div>
            <span
              class="phone-bot-preview"
              :class="{ 'is-live': card.status === 'WORKING' || card.status === 'REPLYING' }"
            >
              {{ card.activeTasks?.[0]?.statusText || card.preview || card.bot.roleSummary || '随时待命' }}
            </span>
          </div>
          <div class="phone-bot-right">
            <span v-if="card.unreadCount > 0" class="phone-unread-badge">
              {{ card.unreadCount > 99 ? '99+' : card.unreadCount }}
            </span>
            <span
              v-else-if="card.status !== 'IDLE'"
              class="phone-status-pill"
              :class="{ 'is-working': card.status === 'WORKING' || card.status === 'REPLYING', 'is-failed': card.status === 'FAILED' }"
            >
              {{ botStatusLabel(card.status) }}
            </span>
            <UiIcon name="chevron" :size="15" style="color: var(--faint)" />
          </div>
        </button>
      </div>
    </section>

    <!-- Hidden Bots Collapsible -->
    <section v-if="hiddenBots.length">
      <button
        type="button"
        class="phone-section-label"
        style="width: 100%; border: 0; background: transparent; padding: 6px 4px;"
        @click="showHiddenBots = !showHiddenBots"
      >
        <span>已隐藏（{{ hiddenBots.length }}）</span>
        <UiIcon :name="showHiddenBots ? 'down' : 'chevron'" :size="14" />
      </button>
      <div v-if="showHiddenBots" class="phone-bot-group">
        <button
          v-for="card in hiddenBots"
          :key="card.bot.id"
          type="button"
          class="phone-bot-row"
          style="opacity: 0.85;"
          @click="emit('openBot', card.bot.id)"
        >
          <BotLookAvatar
            :shape="card.bot.shape"
            :color="card.bot.color"
            :avatar-url="normalizeLanAvatarUrl(card.avatarUrl)"
            :outfit-json="card.bot.outfitJson"
            :size="40"
            :status="card.status"
          />
          <div class="phone-bot-info">
            <div class="phone-bot-top">
              <strong>{{ card.bot.name }}</strong>
              <span class="phone-lvl-chip">Lv.{{ card.experience.level }}</span>
            </div>
            <span class="phone-bot-preview">{{ card.preview || card.bot.roleSummary || '已隐藏' }}</span>
          </div>
          <UiIcon name="chevron" :size="15" style="color: var(--faint)" />
        </button>
      </div>
    </section>
  </main>
</template>
