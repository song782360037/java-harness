<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type ApprovalReviewerSettings, type ApprovalRules, type ModelProfile } from './api'
import SettingsLoading from './SettingsLoading.vue'
import UiIcon from './UiIcon.vue'
const emit = defineEmits<{ busy: [value: boolean] }>()
const kinds = [
  { key: 'deny', label: '拒绝', icon: 'close', placeholder: 'git push\nnpm publish' },
  { key: 'ask', label: '询问', icon: 'chat', placeholder: 'git checkout\ngit reset' },
  { key: 'allow', label: '允许', icon: 'check', placeholder: 'mvn test\nnpm test' },
] as const
const texts = ref<Record<'deny' | 'ask' | 'allow', string>>({ deny: '', ask: '', allow: '' })
const baseline = ref({ ...texts.value })
const dirty = computed(() => kinds.some(kind => texts.value[kind.key] !== baseline.value[kind.key]))
// 与保存时一致：忽略空行。
const ruleCount = (key: 'deny' | 'ask' | 'allow') => texts.value[key].split('\n').filter(line => line.trim()).length
const revision = ref(0), loaded = ref(false), busy = ref(false), error = ref(''), notice = ref('')
// 每行一条规则，按词前缀匹配，不区分大小写。
function apply(rules: ApprovalRules) {
  revision.value = rules.revision
  texts.value = { deny: rules.deny.join('\n'), ask: rules.ask.join('\n'), allow: rules.allow.join('\n') }
  baseline.value = { ...texts.value }
}
async function load() {
  error.value = ''
  try { apply(await api<ApprovalRules>('/approval-policy')); loaded.value = true }
  catch (cause) { error.value = cause instanceof Error ? cause.message : '审批规则读取失败' }
}
async function save() {
  if (busy.value) return
  busy.value = true; error.value = ''
  const lines = (value: string) => value.split('\n').map(line => line.trim()).filter(Boolean)
  try {
    apply(await api<ApprovalRules>('/approval-policy', { revision: revision.value, deny: lines(texts.value.deny), ask: lines(texts.value.ask), allow: lines(texts.value.allow) }))
    return true
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '保存失败'; return false }
  finally { busy.value = false }
}
const reviewerOptions = [
  { value: 'NONE', label: '不使用' },
  { value: 'JEV', label: '仅 Jev' },
  { value: 'LLM', label: '仅 LLM' },
  { value: 'JEV_LLM', label: 'Jev → LLM' },
] as const
const reviewer = ref<ApprovalReviewerSettings | null>(null)
const profiles = ref<ModelProfile[]>([])
const jevApiKey = ref(''), clearJevApiKey = ref(false)
const reviewerBusy = ref(false), reviewerError = ref('')
const reviewerSnapshot = () => JSON.stringify({ ...reviewer.value, jevApiKey: jevApiKey.value, clearJevApiKey: clearJevApiKey.value })
const reviewerBaseline = ref('')
const reviewerDirty = computed(() => !!reviewer.value && reviewerSnapshot() !== reviewerBaseline.value)
async function loadReviewer() {
  reviewerError.value = ''
  try {
    const [settings, models] = await Promise.all([api<ApprovalReviewerSettings>('/approval-reviewer'), api<ModelProfile[]>('/model-profiles')])
    reviewer.value = settings; profiles.value = models; jevApiKey.value = ''; clearJevApiKey.value = false
    reviewerBaseline.value = reviewerSnapshot()
  } catch (cause) { reviewerError.value = cause instanceof Error ? cause.message : '评审器设置读取失败' }
}
async function saveReviewer() {
  if (!reviewer.value || reviewerBusy.value) return
  reviewerBusy.value = true; reviewerError.value = ''
  try {
    // 隐藏区块里的输入不提交：未使用 Jev 时既不改 Key 也不清除；超时为空时回到默认值。
    const value = reviewer.value
    reviewer.value = await api<ApprovalReviewerSettings>('/approval-reviewer', { ...value,
      jevTimeoutSeconds: Number(value.jevTimeoutSeconds) || 10, llmTimeoutSeconds: Number(value.llmTimeoutSeconds) || 20,
      jevApiKey: usesJev() && !clearJevApiKey.value ? jevApiKey.value : '', clearJevApiKey: usesJev() && clearJevApiKey.value })
    jevApiKey.value = ''; clearJevApiKey.value = false
    reviewerBaseline.value = reviewerSnapshot()
    return true
  } catch (cause) { reviewerError.value = cause instanceof Error ? cause.message : '保存失败'; return false }
  finally { reviewerBusy.value = false }
}
/** 规则和评审器用同一个保存入口，只提交有变化的部分，两者互不影响。 */
async function saveAll() {
  // 入口先定下提交范围，保存期间的新输入留到下一次保存。
  const rules = dirty.value, review = reviewerDirty.value
  if (busy.value || reviewerBusy.value || !rules && !review) return
  notice.value = ''; emit('busy', true)
  const saved = [rules ? await save() : true, review ? await saveReviewer() : true]
  emit('busy', false)
  if (saved.every(Boolean)) notice.value = '已保存，对之后提出的动作生效'
}
const usesJev = () => reviewer.value?.reviewers === 'JEV' || reviewer.value?.reviewers === 'JEV_LLM'
const usesLlm = () => reviewer.value?.reviewers === 'LLM' || reviewer.value?.reviewers === 'JEV_LLM'
onMounted(() => { void load(); void loadReviewer() })
</script>
<template>
  <section class="approval-settings" aria-label="审批规则">
    <p v-if="error" role="alert" class="dialog-error">{{ error }} <button type="button" :disabled="busy" @click="load">{{ loaded ? '重新加载' : '重试' }}</button></p>
    <p v-if="reviewerError" role="alert" class="dialog-error">{{ reviewerError }} <button type="button" :disabled="reviewerBusy" @click="loadReviewer">重新加载</button></p>
    <SettingsLoading v-if="!loaded && !reviewer && !error && !reviewerError" label="正在读取审批规则" />
    <form v-if="loaded || reviewer" class="approval-form" @submit.prevent="saveAll">
    <section v-if="loaded" class="approval-card">
      <header class="approval-card-heading"><h2>命令规则</h2></header>
      <div class="approval-rules">
        <div v-for="kind in kinds" :key="kind.key" class="approval-rule" :class="`is-${kind.key}`">
          <div class="approval-rule-heading"><span class="approval-rule-icon" aria-hidden="true"><UiIcon :name="kind.icon" :size="14" /></span><label :for="`approval-${kind.key}`">{{ kind.label }}</label><span class="approval-rule-count">{{ ruleCount(kind.key) }}</span></div>
          <textarea :id="`approval-${kind.key}`" v-model="texts[kind.key]" rows="6" spellcheck="false" :placeholder="kind.placeholder" :disabled="busy" />
        </div>
      </div>
    </section>
    <section v-if="reviewer" class="approval-card">
      <header class="approval-card-heading"><h2 id="approval-reviewers-title">智能审批评审器</h2></header>
      <div class="reviewer-options" role="radiogroup" aria-labelledby="approval-reviewers-title">
        <label v-for="option in reviewerOptions" :key="option.value" class="reviewer-option" :class="{ selected: reviewer.reviewers === option.value }">
          <input v-model="reviewer.reviewers" type="radio" name="approval-reviewers" :value="option.value" :disabled="reviewerBusy" />
          <strong>{{ option.label }}<span v-if="option.value === 'JEV_LLM'" class="reviewer-badge">推荐</span></strong>
        </label>
      </div>
      <div v-if="usesJev() || usesLlm()" class="reviewer-config">
        <div v-if="usesJev()" class="reviewer-panel">
          <h3>TypeSafe Jev</h3>
          <div class="approval-grid">
            <label>API Key<input v-model="jevApiKey" class="approval-input" type="password" autocomplete="off" :placeholder="reviewer.jevApiKeyConfigured ? '已保存，留空保持不变' : '填写 API Key'" :disabled="reviewerBusy || clearJevApiKey" /></label>
            <label>模型<input v-model="reviewer.jevModel" class="approval-input" spellcheck="false" :disabled="reviewerBusy" /></label>
            <label>服务地址<input v-model="reviewer.jevBaseUrl" class="approval-input" spellcheck="false" :disabled="reviewerBusy" /></label>
            <label>超时（秒）<input v-model.number="reviewer.jevTimeoutSeconds" class="approval-input" type="number" min="1" max="60" :disabled="reviewerBusy" /></label>
          </div>
          <label v-if="reviewer.jevApiKeyConfigured" class="approval-check"><input v-model="clearJevApiKey" type="checkbox" :disabled="reviewerBusy" @change="jevApiKey = ''" /> 清除已保存的 Key</label>
        </div>
        <div v-if="usesLlm()" class="reviewer-panel">
          <h3>LLM 评审</h3>
          <div class="approval-grid">
            <label>评审模型<select v-model="reviewer.llmProfileId" class="approval-input" :disabled="reviewerBusy"><option value="">请选择模型</option><option v-for="profile in profiles" :key="profile.id" :value="profile.id" :disabled="!profile.model.configured && profile.id !== reviewer.llmProfileId">{{ profile.providerName }} / {{ profile.displayName }}{{ profile.model.configured ? '' : '（待配置）' }}</option></select></label>
            <label>超时（秒）<input v-model.number="reviewer.llmTimeoutSeconds" class="approval-input" type="number" min="1" max="120" :disabled="reviewerBusy" /></label>
          </div>
        </div>
      </div>
    </section>
    <footer class="approval-card-footer approval-save-bar"><span v-if="dirty || reviewerDirty" class="settings-save-hint">未保存</span><span v-else-if="notice" role="status" class="saved-note">{{ notice }}</span><span v-else></span><button type="submit" class="primary" :disabled="busy || reviewerBusy || (!dirty && !reviewerDirty)">{{ busy || reviewerBusy ? '保存中…' : '保存' }}</button></footer>
    </form>
  </section>
</template>
