<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import HtmlPreviewFrame from '../HtmlPreviewFrame.vue'
import { isHtmlFilePath } from '../htmlPreview'
import MarkdownContent from '../MarkdownContent.vue'
import UiIcon from '../UiIcon.vue'
import BotLookAvatar from '../bots/BotLookAvatar.vue'
import {
  botTaskStatusLabel,
  formatRoutineSchedule,
  miniAppIconName,
  type BotFile,
  type BotFileContent,
  type BotSkillView,
  type BotThreadSnapshot,
} from '../bots/api'
import { normalizeLanAvatarUrl } from './lanApi'

export type PhoneSheetTab = 'activity' | 'apps' | 'files' | 'playbooks'

export interface PhonePreviewFile {
  file: BotFile
  isImage: boolean
  content?: BotFileContent
  rawUrl?: string
  loading: boolean
  error?: string
}

const props = defineProps<{
  thread: BotThreadSnapshot
  tab: PhoneSheetTab
  previewFile: PhonePreviewFile | null
  highlightedPlaybookId: string | null
}>()

const emit = defineEmits<{
  close: []
  'update:tab': [tab: PhoneSheetTab]
  clearPreview: []
  runRoutine: [routineId: string]
  toggleRoutine: [routineId: string, enabled: boolean]
  cancelTask: [taskId: string]
  openMiniApp: [appId: string]
  openLibraryFile: [file: BotFile]
  openSkillFiles: [botId: string, skillName: string]
  openLightbox: [src: string, alt: string]
}>()

const fileFilter = ref<'all' | 'image' | 'doc'>('all')
const htmlRawMode = ref(false)
watch(() => props.previewFile?.file.relativePath, () => { htmlRawMode.value = false })
const dragY = ref(0)
const sheetDragging = ref(false)
let dragStartY = 0

function onHandleDown(event: PointerEvent) {
  sheetDragging.value = true
  dragStartY = event.clientY
  dragY.value = 0
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
}
function onHandleMove(event: PointerEvent) {
  if (!sheetDragging.value) return
  dragY.value = Math.max(0, event.clientY - dragStartY)
}
function onHandleUp(event: PointerEvent) {
  if (!sheetDragging.value) return
  sheetDragging.value = false
  try { (event.currentTarget as HTMLElement).releasePointerCapture(event.pointerId) } catch { /* ignore */ }
  if (dragY.value > 80) {
    dragY.value = 0
    emit('close')
  } else {
    dragY.value = 0
  }
}

function isFileImage(path: string): boolean {
  return /\.(png|jpe?g|gif|webp|bmp)$/i.test(path)
}

function isFileMarkdown(path: string): boolean {
  return /\.(md|markdown)$/i.test(path)
}

function formatTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

const filteredFiles = computed(() => {
  const files = props.thread.files ?? []
  if (fileFilter.value === 'all') return files
  return files.filter(f => {
    const img = isFileImage(f.relativePath)
    return fileFilter.value === 'image' ? img : !img
  })
})
</script>

<template>
  <div class="phone-sheet-scrim" @click.self="emit('close')">
    <section
      class="phone-sheet"
      :class="{ 'is-dragging': sheetDragging }"
      :style="dragY > 0 ? { transform: `translateY(${dragY}px)` } : undefined"
      role="dialog"
      :aria-label="`${thread.card.bot.name} 面板`"
    >
      <div
        class="phone-sheet-handle-zone"
        @pointerdown="onHandleDown"
        @pointermove="onHandleMove"
        @pointerup="onHandleUp"
        @pointercancel="onHandleUp"
      >
        <div class="phone-sheet-handle"></div>
      </div>
      <header class="phone-sheet-head">
        <div class="phone-header-title">
          <BotLookAvatar
            :shape="thread.card.bot.shape"
            :color="thread.card.bot.color"
            :avatar-url="normalizeLanAvatarUrl(thread.card.avatarUrl)"
            :outfit-json="thread.card.bot.outfitJson"
            :size="34"
            :progress="thread.card.experience.progress"
            show-ring
          />
          <div class="phone-header-copy">
            <strong>{{ thread.card.bot.name }}</strong>
            <small>Lv.{{ thread.card.experience.level }} · {{ thread.card.bot.roleSummary || '成员详情' }}</small>
          </div>
        </div>
        <button type="button" class="phone-icon-btn" aria-label="关闭面板" @click="emit('close')">
          <UiIcon name="close" :size="16" />
        </button>
      </header>

      <nav class="phone-sheet-tabs">
        <button type="button" :class="{ 'is-active': tab === 'activity' }" @click="emit('update:tab', 'activity')">
          动态与例行（{{ thread.tasks.length + thread.routines.length }}）
        </button>
        <button type="button" :class="{ 'is-active': tab === 'apps' }" @click="emit('update:tab', 'apps')">
          小程序（{{ thread.apps.length }}）
        </button>
        <button
          type="button"
          :class="{ 'is-active': tab === 'files' }"
          @click="emit('update:tab', 'files'); emit('clearPreview')"
        >
          资料库（{{ thread.files.length }}）
        </button>
        <button type="button" :class="{ 'is-active': tab === 'playbooks' }" @click="emit('update:tab', 'playbooks')">
          能力与记忆（{{ thread.playbooks.length + (thread.skills?.length || 0) }}）
        </button>
      </nav>

      <div class="phone-sheet-body">
        <!-- Tab 1: Activity & Routines -->
        <template v-if="tab === 'activity'">
          <div class="phone-section-label"><span>例行任务</span><span>{{ thread.routines.length }}</span></div>
          <div v-if="!thread.routines.length" class="phone-card" style="color: var(--muted)">暂无例行任务</div>
          <div v-for="rt in thread.routines" :key="rt.id" class="phone-card">
            <div class="phone-card-row">
              <strong>{{ rt.name }}</strong>
              <div style="display: flex; gap: 6px;">
                <button
                  type="button"
                  class="phone-action-btn"
                  @click="emit('runRoutine', rt.id)"
                >
                  运行
                </button>
                <button
                  type="button"
                  class="phone-action-btn"
                  @click="emit('toggleRoutine', rt.id, !rt.enabled)"
                >
                  {{ rt.enabled ? '暂停' : '启用' }}
                </button>
              </div>
            </div>
            <small style="color: var(--muted)">{{ formatRoutineSchedule(rt) }} · {{ rt.enabled ? '已开启' : '已暂停' }}</small>
          </div>

          <div class="phone-section-label" style="margin-top: 6px;"><span>最近后台任务</span><span>{{ thread.tasks.length }}</span></div>
          <div v-if="!thread.tasks.length" class="phone-card" style="color: var(--muted)">暂无后台任务记录</div>
          <div v-for="tk in thread.tasks.slice(0, 10)" :key="tk.id" class="phone-card">
            <div class="phone-card-row">
              <strong>{{ tk.title }}</strong>
              <button
                v-if="tk.status === 'RUNNING' || tk.status === 'QUEUED'"
                type="button"
                class="phone-action-btn is-danger"
                @click="emit('cancelTask', tk.id)"
              >
                停止
              </button>
              <span v-else class="phone-status-pill" :class="{ 'is-failed': tk.status === 'FAILED' }">{{ botTaskStatusLabel(tk.status) }}</span>
            </div>
            <small v-if="tk.statusText || tk.summary || tk.errorDetail" style="color: var(--muted)">
              {{ tk.statusText || tk.summary || tk.errorDetail }}
            </small>
          </div>
        </template>

        <!-- Tab 2: Mini Apps -->
        <template v-else-if="tab === 'apps'">
          <div v-if="!thread.apps.length" class="phone-card" style="color: var(--muted)">
            该 Bot 还没有生成小程序，可以在聊天里让它制作互动小工具或看板。
          </div>
          <button
            v-for="app in thread.apps"
            :key="app.id"
            type="button"
            class="phone-miniapp-card"
            style="width: 100%;"
            @click="emit('openMiniApp', app.id)"
          >
            <span class="phone-miniapp-badge" :style="{ background: app.color || '#2d5d9c' }">
              <UiIcon :name="miniAppIconName(app.icon)" :size="18" />
            </span>
            <div class="phone-miniapp-meta">
              <strong>{{ app.name }}</strong>
              <small>v{{ app.version }} · {{ app.description || '交互式小程序' }}</small>
            </div>
            <span class="phone-ref-chip">打开</span>
          </button>
        </template>

        <!-- Tab 3: Library Files -->
        <template v-else-if="tab === 'files'">
          <template v-if="previewFile">
            <div class="phone-card-row">
              <button
                type="button"
                style="min-height: 30px; padding: 3px 10px; font-size: 12px;"
                @click="emit('clearPreview')"
              >
                ← 返回文件列表
              </button>
              <button
                v-if="isHtmlFilePath(previewFile.file.relativePath) && previewFile.content"
                type="button"
                class="phone-ref-chip"
                @click="htmlRawMode = !htmlRawMode"
              >
                {{ htmlRawMode ? '页面预览' : '查看源码' }}
              </button>
              <small style="color: var(--muted); overflow: hidden; text-overflow: ellipsis;">{{ previewFile.file.relativePath }}</small>
            </div>
            <div v-if="previewFile.loading" class="phone-card">加载文件内容中…</div>
            <div v-else-if="previewFile.error" class="dialog-error">{{ previewFile.error }}</div>
            <div v-else-if="previewFile.isImage && previewFile.rawUrl" class="phone-file-preview" style="text-align: center;">
              <img
                :src="previewFile.rawUrl"
                :alt="previewFile.file.relativePath"
                style="max-width: 100%; border-radius: 10px; cursor: pointer;"
                @click="emit('openLightbox', previewFile.rawUrl!, previewFile.file.relativePath)"
              />
            </div>
            <div
              v-else-if="previewFile.content && isHtmlFilePath(previewFile.file.relativePath) && !htmlRawMode"
              class="phone-file-preview"
              style="padding: 0; height: 56vh; overflow: hidden; border-radius: 10px;"
            >
              <HtmlPreviewFrame
                :html="previewFile.content.content"
                :title="previewFile.file.relativePath"
              />
            </div>
            <div v-else-if="previewFile.content" class="phone-file-preview">
              <MarkdownContent
                v-if="isFileMarkdown(previewFile.file.relativePath)"
                :content="previewFile.content.content"
              />
              <pre v-else>{{ previewFile.content.content }}</pre>
            </div>
          </template>
          <template v-else>
            <div class="phone-filter-row">
              <button type="button" class="phone-ref-chip" :class="{ 'is-active': fileFilter === 'all' }" @click="fileFilter = 'all'">全部</button>
              <button type="button" class="phone-ref-chip" :class="{ 'is-active': fileFilter === 'image' }" @click="fileFilter = 'image'">图片</button>
              <button type="button" class="phone-ref-chip" :class="{ 'is-active': fileFilter === 'doc' }" @click="fileFilter = 'doc'">文档</button>
            </div>
            <div v-if="!filteredFiles.length" class="phone-card" style="color: var(--muted)">暂无资料库文件</div>
            <button
              v-for="file in filteredFiles"
              :key="file.id"
              type="button"
              class="phone-card"
              style="text-align: left;"
              @click="emit('openLibraryFile', file)"
            >
              <div class="phone-card-row">
                <span style="display: inline-flex; align-items: center; gap: 7px; min-width: 0;">
                  <UiIcon :name="isFileImage(file.relativePath) ? 'image' : 'file'" :size="15" />
                  <strong style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">{{ file.relativePath }}</strong>
                </span>
                <small style="color: var(--muted); flex-shrink: 0;">{{ formatSize(file.sizeBytes) }}</small>
              </div>
            </button>
          </template>
        </template>

        <!-- Tab 4: Skills, Playbooks & Facts -->
        <template v-else>
          <div class="phone-section-label"><span>已装技能包（只读）</span><span>{{ thread.skills?.length || 0 }}</span></div>
          <div v-if="!thread.skills?.length" class="phone-card" style="color: var(--muted)">
            暂无已装技能包（可在电脑端安装 SKILL.md 技能包）
          </div>
          <button
            v-for="sk in (thread.skills || [] as BotSkillView[])"
            :key="sk.id"
            type="button"
            class="phone-card"
            style="text-align: left;"
            @click="emit('openSkillFiles', sk.botId, sk.name)"
          >
            <div class="phone-card-row">
              <span style="display: inline-flex; align-items: center; gap: 6px; min-width: 0;">
                <UiIcon name="skill" :size="14" />
                <strong>{{ sk.name }}</strong>
                <span v-if="sk.version" class="phone-lvl-chip">v{{ sk.version }}</span>
              </span>
              <small style="color: var(--muted)">{{ sk.fileCount }} 文件</small>
            </div>
            <small style="color: var(--muted)">{{ sk.description }}</small>
          </button>

          <div class="phone-section-label" style="margin-top: 8px;"><span>做法清单（Playbooks）</span><span>{{ thread.playbooks.length }}</span></div>
          <div v-if="!thread.playbooks.length" class="phone-card" style="color: var(--muted)">暂无做法清单</div>
          <div
            v-for="pb in thread.playbooks"
            :key="pb.id"
            class="phone-card"
            :style="highlightedPlaybookId === pb.id ? { borderColor: 'var(--accent)' } : undefined"
          >
            <strong>{{ pb.name }}</strong>
            <small v-if="pb.whenToUse" style="color: var(--muted)">适用：{{ pb.whenToUse }}</small>
            <div v-if="pb.steps" style="white-space: pre-wrap; font-size: 12.5px;">{{ pb.steps }}</div>
          </div>

          <div class="phone-section-label" style="margin-top: 8px;"><span>已记住的偏好与事实</span><span>{{ thread.userFacts.length + thread.botFacts.length }}</span></div>
          <div v-if="!thread.userFacts.length && !thread.botFacts.length" class="phone-card" style="color: var(--muted)">暂无记忆条目</div>
          <div v-for="fact in [...thread.userFacts, ...thread.botFacts]" :key="fact.id" class="phone-card">
            <div class="phone-card-row">
              <span class="phone-lvl-chip">{{ fact.scope === 'USER' ? '关于你' : '团队/职责' }}</span>
              <small style="color: var(--faint)">{{ formatTime(fact.updatedAt) }}</small>
            </div>
            <span>{{ fact.content }}</span>
          </div>
        </template>
      </div>
    </section>
  </div>
</template>
