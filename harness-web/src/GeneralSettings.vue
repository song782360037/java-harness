<script setup lang="ts">
import { computed } from 'vue'
import PreferenceSelect from './PreferenceSelect.vue'
import { modifierKeyLabel, preferences, preferencesPersistent, updatePreferences } from './preferences'
import { taskActivity, taskActivityError, taskNotificationsBusy, setTaskNotifications } from './taskActivity'
const desktopTasks = !!window.harnessDesktop?.setTaskNotifications
const shortcuts = [{ value: 'modifier-enter', label: `${modifierKeyLabel} + Enter` }, { value: 'enter', label: 'Enter' }] as const
const fontSizes = [{ value: 'small', label: '小 · 13 px' }, { value: 'standard', label: '标准 · 14 px' }, { value: 'large', label: '大 · 16 px' }] as const
const sendShortcut = computed(() => preferences.value.sendShortcut)
const fontSize = computed(() => preferences.value.chatFontSize)
const autoScroll = computed({ get: () => preferences.value.autoScroll, set: value => updatePreferences({ autoScroll: value }) })
</script>
<template>
  <section class="general-settings" aria-label="常规偏好">
    <div class="preference-row">
      <div class="preference-copy"><label id="send-shortcut-label" for="send-shortcut">发送快捷键</label></div>
      <PreferenceSelect id="send-shortcut" :model-value="sendShortcut" :options="shortcuts" @update:model-value="updatePreferences({ sendShortcut: $event === 'enter' ? 'enter' : 'modifier-enter' })" />
    </div>
    <div class="preference-row">
      <div class="preference-copy"><label id="font-size-label" for="font-size">全局字号</label></div>
      <PreferenceSelect id="font-size" :model-value="fontSize" :options="fontSizes" @update:model-value="updatePreferences({ chatFontSize: $event === 'small' || $event === 'large' ? $event : 'standard' })" />
    </div>
    <div class="preference-row">
      <div class="preference-copy"><label for="auto-scroll">自动跟随最新消息</label></div>
      <input id="auto-scroll" v-model="autoScroll" type="checkbox" />
    </div>
    <div v-if="desktopTasks" class="preference-row">
      <div class="preference-copy"><label for="task-notifications">桌面任务通知</label></div>
      <input id="task-notifications" type="checkbox" :checked="taskActivity.notificationsEnabled !== false" :disabled="taskNotificationsBusy" @change="setTaskNotifications(($event.target as HTMLInputElement).checked)" />
    </div>
    <p v-if="!preferencesPersistent" class="preferences-status" role="status">浏览器无法保存偏好，更改仅在当前页面生效。</p>
    <p v-if="desktopTasks && taskActivityError" class="preferences-status" role="alert">{{ taskActivityError }}</p>
  </section>
</template>
