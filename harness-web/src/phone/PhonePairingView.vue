<script setup lang="ts">
import { computed } from 'vue'
import UiIcon from '../UiIcon.vue'
import type { LanPairRequest } from './lanApi'

const props = defineProps<{
  stage: 'loading' | 'pairing' | 'removed'
  pairInfo: LanPairRequest | null
  pairCountdownSec: number
  pairError: string
}>()

const emit = defineEmits<{
  startPairing: []
}>()

const pairDigits = computed(() => {
  const code = props.pairInfo?.code || '----'
  return code.padEnd(4, '-').slice(0, 4).split('')
})

const formattedCountdown = computed(() => {
  const sec = Math.max(0, props.pairCountdownSec)
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return `${m}:${String(s).padStart(2, '0')}`
})
</script>

<template>
  <main v-if="stage === 'loading'" class="phone-center-screen">
    <div class="phone-pair-card">
      <div class="phone-pair-logo">
        <span class="loading-indicator"></span>
      </div>
      <h1>正在连接电脑端…</h1>
      <p class="phone-pair-desc">正在校验设备配对状态与 Bot 团队列表</p>
    </div>
  </main>

  <main v-else-if="stage === 'pairing'" class="phone-center-screen">
    <div class="phone-pair-card">
      <div class="phone-pair-logo">
        <UiIcon name="shield" :size="24" />
      </div>
      <h1>配对电脑上的 Bot 团队</h1>
      <p class="phone-pair-desc">
        请在电脑端打开 <strong>设置 → 移动伴侣设备</strong>，输入下方 4 位配对码完成安全绑定：
      </p>
      <div class="phone-pair-digits" aria-label="4 位配对码">
        <span v-for="(digit, idx) in pairDigits" :key="idx" class="phone-pair-digit">{{ digit }}</span>
      </div>
      <div v-if="pairInfo && pairCountdownSec > 0" class="phone-pair-meta">
        <UiIcon name="clock" :size="13" />
        <span>有效期剩余 {{ formattedCountdown }} · 等待电脑端确认…</span>
      </div>
      <p v-if="pairError" class="dialog-error" style="width: 100%; margin: 0;">{{ pairError }}</p>
      <button type="button" class="primary phone-pair-btn" @click="emit('startPairing')">
        {{ pairInfo && pairCountdownSec > 0 ? '刷新配对码' : '重新获取配对码' }}
      </button>
    </div>
  </main>

  <main v-else class="phone-center-screen">
    <div class="phone-pair-card">
      <div class="phone-pair-logo" style="background: var(--danger-bg); color: var(--danger);">
        <UiIcon name="warning" :size="24" />
      </div>
      <h1>设备连接已断开</h1>
      <p class="phone-pair-desc">
        当前设备令牌已失效或已在电脑端被移除。如需继续在手机上使用 Bot 团队，请重新配对。
      </p>
      <button type="button" class="primary phone-pair-btn" @click="emit('startPairing')">重新配对</button>
    </div>
  </main>
</template>
