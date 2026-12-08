<script setup lang="ts">
import { computed, ref } from 'vue'
import UiIcon from '../UiIcon.vue'
import BotLookAvatar from './BotLookAvatar.vue'
import {
  BOT_AVATARS,
  BOT_AVATAR_CATEGORIES,
  BOT_COLORS,
  FEATURED_BOT_AVATARS,
  getBotAvatar,
  getBotAvatarArt,
  type BotAvatarCategory,
  type BotShape,
} from './api'

const props = defineProps<{
  shape: BotShape
  color: string
  compact?: boolean
}>()

const emit = defineEmits<{
  'update:shape': [shape: BotShape]
  'update:color': [color: string]
}>()

const category = ref<'featured' | 'all' | BotAvatarCategory>('featured')

const filteredAvatars = computed(() => {
  if (category.value === 'featured') return FEATURED_BOT_AVATARS
  if (category.value === 'all') return BOT_AVATARS
  return BOT_AVATARS.filter(item => item.category === category.value)
})

const currentSpec = computed(() => getBotAvatar(props.shape))
const currentArt = computed(() => getBotAvatarArt(props.shape))

function randomize() {
  const pool = FEATURED_BOT_AVATARS.length ? FEATURED_BOT_AVATARS : BOT_AVATARS
  const nextAvatar = pool[Math.floor(Math.random() * pool.length)]
  const nextColor = BOT_COLORS[Math.floor(Math.random() * BOT_COLORS.length)]
  emit('update:shape', nextAvatar.id)
  emit('update:color', nextColor)
}
</script>

<template>
  <div class="bot-avatar-picker" :class="{ 'is-compact': compact }">
    <div class="bot-avatar-preview-bar">
      <BotLookAvatar :shape="shape" :color="color" :size="52" :progress="0.72" show-ring interactive bling />
      <div class="bot-avatar-preview-copy">
        <strong>{{ currentSpec.name }}</strong>
        <small>{{ currentArt.tagline }} · 点击头像戳一戳试试</small>
      </div>
      <button type="button" class="bot-mini-btn" title="随机搭配盲盒形象和光环色" @click="randomize">
        <UiIcon name="wand" :size="13" />
        <span>手气</span>
      </button>
    </div>

    <div class="bot-avatar-cats" role="tablist" aria-label="角色分类">
      <button
        type="button"
        role="tab"
        :aria-selected="category === 'featured'"
        :class="{ active: category === 'featured' }"
        @click="category = 'featured'"
      >3D 盲盒 ({{ FEATURED_BOT_AVATARS.length }})</button>
      <button
        type="button"
        role="tab"
        :aria-selected="category !== 'featured'"
        :class="{ active: category !== 'featured' }"
        @click="category = category === 'featured' ? 'all' : 'all'"
      >全部角色 ({{ BOT_AVATARS.length }})</button>
      <template v-if="!compact || category !== 'featured'">
        <button
          v-for="cat in BOT_AVATAR_CATEGORIES"
          :key="cat.id"
          type="button"
          role="tab"
          :aria-selected="category === cat.id"
          :class="{ active: category === cat.id }"
          @click="category = cat.id"
        >{{ cat.label }}</button>
      </template>
    </div>

    <div class="bot-shape-grid is-gallery">
      <button
        v-for="spec in filteredAvatars"
        :key="spec.id"
        type="button"
        class="bot-shape-opt"
        :class="{ active: shape === spec.id }"
        :title="`${spec.name} (${spec.en})`"
        @click="emit('update:shape', spec.id)"
      >
        <BotLookAvatar :shape="spec.id" :color="color" :size="compact ? 38 : 44" static-preview />
        <span>{{ spec.name }}</span>
      </button>
    </div>

    <div class="bot-color-row">
      <span class="bot-color-label">光环主题色</span>
      <div class="bot-color-grid">
        <button
          v-for="c in BOT_COLORS"
          :key="c"
          type="button"
          class="bot-color-opt"
          :class="{ active: color === c }"
          :style="{ background: c }"
          :aria-label="`选择光环颜色 ${c}`"
          @click="emit('update:color', c)"
        ></button>
      </div>
    </div>
  </div>
</template>
