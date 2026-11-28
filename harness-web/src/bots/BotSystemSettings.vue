<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import UiIcon from '../UiIcon.vue'
import { botApi, type BotLimits, type BotWebSearchSettings } from './api'

const emit = defineEmits<{ busy: [value: boolean] }>()

const searchState = ref<BotWebSearchSettings | null>(null)
const limitsState = ref<BotLimits | null>(null)
const loading = ref(true)
const savingSearch = ref(false)
const savingLimits = ref(false)
const error = ref('')
const notice = ref('')
const showKey = ref(false)

const searchForm = reactive({
  provider: 'DUCKDUCKGO',
  endpointUrl: '',
  apiKey: '',
  clearApiKey: false,
  fallbackFreeEnabled: true,
  maxResults: 6,
  timeoutSeconds: 15,
})

const limitsForm = reactive({
  maxConcurrentTasks: 3,
  taskTimeoutMinutes: 15,
  commandTimeoutSeconds: 300,
  maxFactsPerScope: 50,
  modelSilenceSeconds: 300,
})

const needsApiKey = computed(() => ['TAVILY', 'BRAVE', 'DEEPSEEK', 'CUSTOM'].includes(searchForm.provider))

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [search, limits] = await Promise.all([botApi.webSearchSettings(), botApi.limits()])
    searchState.value = search
    searchForm.provider = search.provider
    searchForm.endpointUrl = search.endpointUrl
    searchForm.apiKey = ''
    searchForm.clearApiKey = false
    searchForm.fallbackFreeEnabled = search.fallbackFreeEnabled
    searchForm.maxResults = search.maxResults
    searchForm.timeoutSeconds = search.timeoutSeconds

    limitsState.value = limits
    limitsForm.maxConcurrentTasks = limits.maxConcurrentTasks
    limitsForm.taskTimeoutMinutes = limits.taskTimeoutMinutes
    limitsForm.commandTimeoutSeconds = limits.commandTimeoutSeconds
    limitsForm.maxFactsPerScope = limits.maxFactsPerScope
    limitsForm.modelSilenceSeconds = limits.modelSilenceSeconds ?? 300
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '加载 Bot 配置失败'
  } finally {
    loading.value = false
  }
}

async function saveSearch() {
  if (!searchState.value || savingSearch.value) return
  savingSearch.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const saved = await botApi.saveWebSearchSettings({
      provider: searchForm.provider,
      endpointUrl: searchForm.endpointUrl.trim(),
      apiKey: searchForm.apiKey.trim(),
      clearApiKey: searchForm.clearApiKey,
      fallbackFreeEnabled: searchForm.fallbackFreeEnabled,
      maxResults: Number(searchForm.maxResults) || 6,
      timeoutSeconds: Number(searchForm.timeoutSeconds) || 15,
      revision: searchState.value.revision,
    })
    searchState.value = saved
    searchForm.apiKey = ''
    searchForm.clearApiKey = false
    notice.value = 'Bot 联网搜索设置已保存并加密落盘。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存联网搜索设置失败'
  } finally {
    savingSearch.value = false
    emit('busy', false)
  }
}

async function saveLimits() {
  if (!limitsState.value || savingLimits.value) return
  savingLimits.value = true
  emit('busy', true)
  error.value = ''
  notice.value = ''
  try {
    const saved = await botApi.saveLimits({
      maxConcurrentTasks: Number(limitsForm.maxConcurrentTasks) || 3,
      taskTimeoutMinutes: Number(limitsForm.taskTimeoutMinutes) || 15,
      commandTimeoutSeconds: Number(limitsForm.commandTimeoutSeconds) || 300,
      maxFactsPerScope: Number(limitsForm.maxFactsPerScope) || 50,
      modelSilenceSeconds: Number(limitsForm.modelSilenceSeconds) || 300,
      revision: limitsState.value.revision,
    })
    limitsState.value = saved
    notice.value = 'Bot 运行限流与超时参数已保存并立即生效。'
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存运行限流设置失败'
  } finally {
    savingLimits.value = false
    emit('busy', false)
  }
}

onMounted(() => { void load() })
</script>

<template>
  <section class="bot-lan-settings" aria-label="Bot 联网搜索与运行配置">
    <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
    <p v-if="notice" role="status" class="saved-note">{{ notice }}</p>

    <form class="bot-lan-card bot-structured-card" @submit.prevent="saveSearch">
      <header class="bot-card-header">
        <h2>联网搜索</h2>
        <span class="bot-lan-pill" :class="{ running: searchForm.provider !== 'NONE' || searchForm.fallbackFreeEnabled }">
          {{ searchForm.provider === 'NONE' ? (searchForm.fallbackFreeEnabled ? '免 Key 兜底' : '已关闭') : searchForm.provider }}
        </span>
      </header>

      <div class="bot-card-body">
        <div class="bot-field-grid two-cols">
          <div class="bot-field" :class="{ 'span-full': !needsApiKey }">
            <label for="bot-search-provider">搜索引擎</label>
            <select id="bot-search-provider" v-model="searchForm.provider" :disabled="loading || savingSearch">
              <option value="DUCKDUCKGO">DuckDuckGo（免 Key）</option>
              <option value="TAVILY">Tavily Search</option>
              <option value="BRAVE">Brave Search</option>
              <option value="DEEPSEEK">DeepSeek Search</option>
              <option value="CUSTOM">自定义 JSON 接口</option>
              <option value="NONE">关闭</option>
            </select>
          </div>

          <div v-if="needsApiKey" class="bot-field">
            <label for="bot-search-key">API Key</label>
            <div class="bot-key-field">
              <input
                id="bot-search-key"
                v-model="searchForm.apiKey"
                :type="showKey ? 'text' : 'password'"
                autocomplete="new-password"
                :placeholder="searchState?.apiKeyConfigured ? `已保存（${searchState.apiKeyHint}），留空不变` : searchForm.provider === 'DEEPSEEK' && searchState?.deepSeekKeyAvailable ? '留空复用 DeepSeek Key' : '输入 API Key'"
                :disabled="loading || savingSearch || searchForm.clearApiKey"
              />
              <button type="button" class="icon-button" :aria-label="showKey ? '隐藏' : '显示'" @click="showKey = !showKey">
                <UiIcon :name="showKey ? 'eye' : 'eye-off'" :size="15" />
              </button>
            </div>
          </div>

          <div v-if="searchForm.provider === 'CUSTOM'" class="bot-field span-full">
            <label for="bot-search-endpoint">接口地址</label>
            <input
              id="bot-search-endpoint"
              v-model="searchForm.endpointUrl"
              type="url"
              placeholder="https://search.example.com/api"
              :disabled="loading || savingSearch"
            />
          </div>

          <div class="bot-field">
            <label for="bot-search-results">单次结果数（1–10）</label>
            <input id="bot-search-results" v-model.number="searchForm.maxResults" type="number" min="1" max="10" :disabled="loading || savingSearch" />
          </div>

          <div class="bot-field">
            <label for="bot-search-timeout">请求超时（秒）</label>
            <input id="bot-search-timeout" v-model.number="searchForm.timeoutSeconds" type="number" min="5" max="45" :disabled="loading || savingSearch" />
          </div>
        </div>

        <div class="bot-toggle-strip">
          <label class="bot-switch-item" for="bot-search-fallback">
            <span>免 Key 搜索兜底</span>
            <input id="bot-search-fallback" v-model="searchForm.fallbackFreeEnabled" type="checkbox" :disabled="loading || savingSearch" />
          </label>
          <label v-if="needsApiKey && searchState?.apiKeyConfigured" class="bot-switch-item" for="bot-search-clear-key">
            <span>清除已保存 Key</span>
            <input id="bot-search-clear-key" v-model="searchForm.clearApiKey" type="checkbox" :disabled="loading || savingSearch" />
          </label>
        </div>
      </div>

      <footer class="bot-card-footer">
        <button type="submit" class="primary" :disabled="loading || savingSearch">
          {{ savingSearch ? '保存中…' : '保存联网设置' }}
        </button>
      </footer>
    </form>

    <form class="bot-lan-card bot-structured-card" @submit.prevent="saveLimits">
      <header class="bot-card-header">
        <h2>后台任务限流与超时</h2>
      </header>

      <div class="bot-card-body">
        <div class="bot-field-grid three-cols">
          <div class="bot-field">
            <label for="bot-limit-concurrent">最大并发任务</label>
            <input id="bot-limit-concurrent" v-model.number="limitsForm.maxConcurrentTasks" type="number" min="1" max="10" :disabled="loading || savingLimits" />
          </div>

          <div class="bot-field">
            <label for="bot-limit-task-min">任务总超时（分钟）</label>
            <input id="bot-limit-task-min" v-model.number="limitsForm.taskTimeoutMinutes" type="number" min="1" max="120" :disabled="loading || savingLimits" />
          </div>

          <div class="bot-field">
            <label for="bot-limit-cmd-sec">单命令超时（秒）</label>
            <input id="bot-limit-cmd-sec" v-model.number="limitsForm.commandTimeoutSeconds" type="number" min="10" max="1800" :disabled="loading || savingLimits" />
          </div>

          <div class="bot-field">
            <label for="bot-limit-silence-sec">无响应超时（秒）</label>
            <input id="bot-limit-silence-sec" v-model.number="limitsForm.modelSilenceSeconds" type="number" min="10" max="3600" :disabled="loading || savingLimits" />
          </div>

          <div class="bot-field">
            <label for="bot-limit-facts">每范围记忆上限</label>
            <input id="bot-limit-facts" v-model.number="limitsForm.maxFactsPerScope" type="number" min="5" max="200" :disabled="loading || savingLimits" />
          </div>
        </div>
      </div>

      <footer class="bot-card-footer">
        <button type="submit" class="primary" :disabled="loading || savingLimits">
          {{ savingLimits ? '保存中…' : '保存限流设置' }}
        </button>
      </footer>
    </form>
  </section>
</template>
