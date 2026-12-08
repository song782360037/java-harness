<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import {
  floatingOutfitCharms,
  getBotAvatar,
  getBotAvatarArt,
  parseOutfitJson,
  renderBotAvatarInner,
  renderFloatingHeadOutfit,
  renderOutfitOverlays,
  type BotShape,
  type BotStatus,
  type OutfitId,
} from './api'

const props = withDefaults(defineProps<{
  shape: BotShape | string
  color: string
  avatarUrl?: string
  outfit?: OutfitId[]
  outfitJson?: string
  size?: number
  status?: BotStatus
  progress?: number
  showRing?: boolean
  tier?: string
  interactive?: boolean
  bling?: boolean
  forceHappy?: boolean
  staticPreview?: boolean
}>(), {
  size: 36,
  status: 'IDLE',
  progress: 0,
  showRing: false,
  tier: '',
  interactive: false,
  bling: undefined,
  forceHappy: false,
  staticPreview: false,
})

const emit = defineEmits<{
  poke: []
}>()

const radius = 22
const circumference = 2 * Math.PI * radius
const dashOffset = computed(() => circumference * (1 - Math.max(0, Math.min(1, props.progress))))

const activeOutfit = computed<OutfitId[]>(() =>
  props.outfit ? props.outfit : parseOutfitJson(props.outfitJson),
)
const art = computed(() => getBotAvatarArt(props.shape))
const avatarLabel = computed(() => getBotAvatar(props.shape).name)

const openImgFailed = ref(false)
const blinkImgFailed = ref(false)
watch(() => props.shape, () => {
  openImgFailed.value = false
  blinkImgFailed.value = false
})

const useFigurinePhoto = computed(() => !props.avatarUrl && !openImgFailed.value)
const innerSvg = computed(() =>
  renderBotAvatarInner(props.shape, props.color) + renderOutfitOverlays(props.shape, activeOutfit.value),
)
const floatingHeadSvg = computed(() => renderFloatingHeadOutfit(activeOutfit.value))
const outfitCharms = computed(() => (props.size >= 40 ? floatingOutfitCharms(activeOutfit.value) : []))

const showBling = computed(() => {
  if (props.bling !== undefined) return props.bling
  return (
    props.size >= 40
    || props.status === 'WORKING'
    || props.status === 'REPLYING'
    || props.tier === 'MASTER'
    || props.tier === 'EXPERT'
  )
})
const showAura = computed(() => props.size >= 30 || props.status === 'WORKING' || props.status === 'REPLYING')
const photoInset = computed(() => (props.showRing ? Math.max(2, Math.round(props.size * 0.085)) : 1))
const headOutfitWidth = computed(() => Math.max(16, Math.round(props.size * 0.56)))
const headOutfitOffset = computed(() => -Math.max(7, Math.round(props.size * 0.17)))

// Natural asynchronous blinking & interactive poke physics
const isBlinking = ref(false)
const isPoked = ref(false)
const burstKey = ref(0)
let blinkScheduleTimer: number | undefined
let blinkCloseTimer: number | undefined
let pokeTimer: number | undefined

const isEyesClosed = computed(() =>
  useFigurinePhoto.value && !blinkImgFailed.value && (props.forceHappy || isPoked.value || isBlinking.value),
)

const isWorking = computed(() => props.status === 'WORKING' || props.status === 'REPLYING')

const POKE_SPARKS = [
  { bx: '-34px', by: '-24px', color: '#fde047', glyph: '✦' },
  { bx: '36px', by: '-22px', color: '#6ee7b7', glyph: '✧' },
  { bx: '-40px', by: '8px', color: '#93c5fd', glyph: '✨' },
  { bx: '40px', by: '10px', color: '#fda4af', glyph: '✦' },
  { bx: '-16px', by: '-40px', color: '#c084fc', glyph: '★' },
  { bx: '20px', by: '-38px', color: '#fbbf24', glyph: '✧' },
]

function scheduleNextBlink() {
  clearTimeout(blinkScheduleTimer)
  if (props.staticPreview || props.size < 24 || props.avatarUrl) return
  const delay = 2600 + Math.random() * 3200
  blinkScheduleTimer = window.setTimeout(() => {
    if (!isPoked.value && !props.forceHappy && !document.hidden) {
      isBlinking.value = true
      clearTimeout(blinkCloseTimer)
      blinkCloseTimer = window.setTimeout(() => {
        isBlinking.value = false
      }, 170)
    }
    scheduleNextBlink()
  }, delay)
}

function handlePoke() {
  if (!props.interactive) return
  isPoked.value = false
  burstKey.value += 1
  window.requestAnimationFrame(() => {
    isPoked.value = true
  })
  clearTimeout(pokeTimer)
  pokeTimer = window.setTimeout(() => {
    isPoked.value = false
  }, 1150)
  emit('poke')
}

onMounted(() => {
  scheduleNextBlink()
})

onUnmounted(() => {
  clearTimeout(blinkScheduleTimer)
  clearTimeout(blinkCloseTimer)
  clearTimeout(pokeTimer)
})
</script>

<template>
  <span
    class="bot-avatar"
    :class="[
      tier ? `is-tier-${tier.toLowerCase()}` : '',
      {
        'is-living': !staticPreview && size >= 28,
        'is-working': isWorking,
        'is-interactive': interactive,
        'is-poked': isPoked,
        'has-bling': showBling,
        'has-ring': showRing,
      },
    ]"
    :style="{
      width: `${size}px`,
      height: `${size}px`,
      '--bot-color': color,
      '--bot-aura': art.aura,
      '--bot-backdrop': art.backdrop,
    }"
    :data-avatar="avatarLabel"
    @click="handlePoke"
  >
    <!-- Soft ambient theme glow -->
    <span v-if="showAura" class="bot-avatar-aura" aria-hidden="true"></span>

    <!-- Floating head outfit (works on 3D blind-box figurines AND custom uploads!) -->
    <span
      v-if="floatingHeadSvg && size >= 26"
      class="bot-floating-head-outfit"
      :style="{ width: `${headOutfitWidth}px`, top: `${headOutfitOffset}px` }"
      aria-hidden="true"
      v-html="floatingHeadSvg"
    ></span>

    <!-- Bling-bling twinkling 4-point star sparkles -->
    <template v-if="showBling && !staticPreview">
      <svg class="bot-bling-star is-s1" viewBox="0 0 24 24" aria-hidden="true">
        <path d="M12 1 L14.8 9.2 L23 12 L14.8 14.8 L12 23 L9.2 14.8 L1 12 L9.2 9.2 Z" fill="#fde047" />
      </svg>
      <svg class="bot-bling-star is-s2" viewBox="0 0 24 24" aria-hidden="true">
        <path d="M12 1 L14.8 9.2 L23 12 L14.8 14.8 L12 23 L9.2 14.8 L1 12 L9.2 9.2 Z" fill="#93c5fd" />
      </svg>
      <svg v-if="size >= 52" class="bot-bling-star is-s3" viewBox="0 0 24 24" aria-hidden="true">
        <path d="M12 1 L14.8 9.2 L23 12 L14.8 14.8 L12 23 L9.2 14.8 L1 12 L9.2 9.2 Z" fill="#fda4af" />
      </svg>
    </template>

    <!-- Poke sparkle burst -->
    <template v-if="isPoked && burstKey">
      <span
        v-for="(sp, idx) in POKE_SPARKS"
        :key="`${burstKey}-${idx}`"
        class="bot-poke-spark"
        :style="{ '--bx': sp.bx, '--by': sp.by, color: sp.color }"
        aria-hidden="true"
      >{{ sp.glyph }}</span>
    </template>

    <!-- Outer XP progress / tier ring -->
    <svg class="bot-avatar-svg" viewBox="0 0 48 48" :width="size" :height="size" aria-hidden="true">
      <circle v-if="!useFigurinePhoto && !avatarUrl" cx="24" cy="24" :r="showRing ? 20 : 22" :fill="color" fill-opacity="0.11" />
      <circle v-if="showRing" cx="24" cy="24" :r="radius" class="bot-ring-track" />
      <circle
        v-if="showRing"
        cx="24"
        cy="24"
        :r="radius"
        class="bot-ring-progress"
        :stroke-dasharray="circumference"
        :stroke-dashoffset="dashOffset"
      />
      <g
        v-if="!avatarUrl && openImgFailed"
        class="bot-shape-glyph"
        :transform="showRing ? 'translate(2.4, 2.4) scale(0.9)' : undefined"
        v-html="innerSvg"
      />
    </svg>

    <!-- Circular Portrait Stage: Custom Uploaded Photo OR 3D Creamy-Clay Blind-Box Figurine -->
    <span
      v-if="avatarUrl || useFigurinePhoto"
      class="bot-avatar-disc"
      :style="{ inset: `${photoInset}px` }"
    >
      <img
        v-if="avatarUrl"
        :src="avatarUrl"
        :alt="avatarLabel"
        class="bot-avatar-photo"
        draggable="false"
      />
      <template v-else>
        <img
          :src="art.openUrl"
          :alt="avatarLabel"
          class="bot-avatar-photo is-figurine"
          draggable="false"
          @error="openImgFailed = true"
        />
        <img
          v-if="!blinkImgFailed && (!staticPreview || forceHappy)"
          :src="art.blinkUrl"
          alt=""
          aria-hidden="true"
          class="bot-avatar-photo is-figurine is-blink-frame"
          :class="{ 'is-visible': isEyesClosed }"
          draggable="false"
          @error="blinkImgFailed = true"
        />
      </template>
      <span v-if="showBling && !staticPreview" class="bot-avatar-sheen" aria-hidden="true"></span>
    </span>

    <!-- Subtle bottom-left outfit charm badge for face/neck slots on larger avatars -->
    <span
      v-if="outfitCharms.length && size >= 44"
      class="bot-outfit-charm"
      :title="outfitCharms.map(c => c.label).join(' · ')"
      aria-hidden="true"
    >{{ outfitCharms[0].glyph }}</span>

    <!-- Live Status Indicator -->
    <span v-if="status === 'WORKING' || status === 'REPLYING'" class="bot-status-dot is-working" title="干活中"></span>
    <span v-else-if="status === 'QUEUED'" class="bot-status-dot is-queued" title="排队中"></span>
    <span v-else-if="status === 'FAILED'" class="bot-status-dot is-failed" title="任务失败">!</span>
  </span>
</template>
