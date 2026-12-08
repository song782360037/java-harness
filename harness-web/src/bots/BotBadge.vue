<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import BotAvatarEditor from './BotAvatarEditor.vue'
import BotDesk from './BotDesk.vue'
import { botTierLabel, type BotCard, type BotShape, type OutfitId } from './api'

const props = defineProps<{
  card: BotCard
  turnCount: number
  playbookCount: number
  skillCount?: number
  routineCount: number
  fileCount: number
  appCount: number
}>()

const emit = defineEmits<{
  jumpTab: [tab: 'activity' | 'playbooks' | 'apps' | 'files']
  rename: [name: string]
  updateLook: [shape: BotShape, color: string]
  updateOutfit: [outfit: OutfitId[]]
  uploadAvatar: [blob: Blob, filename: string]
  deleteAvatar: []
}>()

const flipped = ref(false)
const scanning = ref(false)
const editorOpen = ref(false)
const editingName = ref(false)
const nameDraft = ref('')
const nameInputRef = ref<HTMLInputElement>()
let scanTimer: number | undefined

watch(() => props.card.bot.id, () => {
  flipped.value = false
  scanning.value = false
  editingName.value = false
  clearTimeout(scanTimer)
})

const daysOnboard = computed(() => {
  const diff = Date.now() - new Date(props.card.bot.createdAt).getTime()
  return Math.max(1, Math.floor(diff / 86_400_000) + 1)
})

const badgeCode = computed(() => props.card.bot.main ? 'MAIN-01' : props.card.bot.id.slice(-4).toUpperCase())
const xpPercent = computed(() => Math.round(Math.max(0, Math.min(1, props.card.experience.progress)) * 100))

function swipeToDesk() {
  if (scanning.value || flipped.value) return
  scanning.value = true
  clearTimeout(scanTimer)
  scanTimer = window.setTimeout(() => {
    scanning.value = false
    flipped.value = true
  }, 300)
}

function startRename() {
  nameDraft.value = props.card.bot.name
  editingName.value = true
  void nextTick(() => {
    nameInputRef.value?.focus()
    nameInputRef.value?.select()
  })
}

function commitRename() {
  if (!editingName.value) return
  editingName.value = false
  const next = nameDraft.value.trim()
  if (next && next !== props.card.bot.name && !/[\s@]/.test(next)) {
    emit('rename', next)
  }
}
</script>

<template>
  <div class="bot-badge-stage is-modern" :style="{ '--badge-accent': card.bot.color }">
    <div class="bot-badge-swing" :class="{ 'is-editor-open': editorOpen }">
      <div class="bot-badge-flipper" :class="{ flipped }">
        <!-- Front: Sleek Modern Floating Identity Card -->
        <div class="bot-badge-face is-front is-modern-card" :class="`tier-${card.experience.tier.toLowerCase()}`">
          <div class="bot-card-top-meta">
            <span class="bot-card-tier-pill" :class="`tier-${card.experience.tier.toLowerCase()}`">
              Lv.{{ card.experience.level }} · {{ botTierLabel(card.experience.tier) }}
            </span>
            <span class="bot-card-code">#{{ badgeCode }}</span>
          </div>

          <div class="bot-badge-body is-modern-body">
            <BotAvatarEditor
              :card="card"
              @update-look="(s, c) => emit('updateLook', s, c)"
              @update-outfit="emit('updateOutfit', $event)"
              @upload-avatar="(b, f) => emit('uploadAvatar', b, f)"
              @delete-avatar="emit('deleteAvatar')"
              @open-change="editorOpen = $event"
            />
            <div class="bot-badge-ident">
              <input
                v-if="editingName"
                ref="nameInputRef"
                v-model="nameDraft"
                class="bot-badge-name-input"
                maxlength="30"
                @keydown.enter.prevent="commitRename"
                @keydown.esc.prevent="editingName = false"
                @blur="commitRename"
              />
              <button v-else type="button" class="bot-badge-name-btn" title="点击修改 Bot 名称" @click="startRename">
                <strong>{{ card.bot.name }}</strong>
              </button>
              <small>{{ card.bot.roleSummary || '常驻数字伙伴' }}</small>
            </div>
          </div>

          <div class="bot-card-xp-row">
            <div class="bot-card-xp-bar"><span :style="{ width: `${xpPercent}%` }"></span></div>
            <small>{{ card.experience.xp }} XP</small>
          </div>

          <div class="bot-badge-metrics is-modern-metrics">
            <div><strong>{{ daysOnboard }}天</strong><small>相伴</small></div>
            <div><strong>{{ turnCount }}</strong><small>对话</small></div>
            <div><strong>{{ playbookCount + (skillCount ?? 0) }}</strong><small>能力</small></div>
            <div><strong>{{ appCount }}</strong><small>小程序</small></div>
          </div>

          <button type="button" class="bot-card-flip-bar" :class="{ 'is-scanning': scanning }" title="翻转查看 Bot 工位互动" @click="swipeToDesk">
            <span>{{ scanning ? '正在进入工位…' : '翻看工位互动' }}</span>
            <span class="bot-card-flip-arrow" aria-hidden="true">↻</span>
          </button>
        </div>

        <!-- Back: Animated Workstation Desk -->
        <div class="bot-badge-face is-back">
          <BotDesk
            :card="card"
            :playbook-count="playbookCount"
            :skill-count="skillCount ?? 0"
            :routine-count="routineCount"
            :file-count="fileCount"
            :app-count="appCount"
            :days-onboard="daysOnboard"
            @jump-tab="emit('jumpTab', $event)"
            @flip-back="flipped = false"
          />
        </div>
      </div>
    </div>
  </div>
</template>
