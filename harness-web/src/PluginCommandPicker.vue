<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, type ExternalAgentCommand, type PromptTemplate } from './api'
import { expandPromptTemplate } from './commandOutput'
import { completePluginCommand, fetchPluginCommands, matchingPluginCommands, slashCommandQuery, type PluginCommand } from './pluginCommands'
import UiIcon from './UiIcon.vue'
const props = defineProps<{ sessionId?: string; workspaceId?: string; disabled: boolean; text: string; input?: HTMLTextAreaElement; agents: ExternalAgentCommand[] }>()
const emit = defineEmits<{ select: [value: string] }>()
const pluginCommands = ref<PluginCommand[]>([]), templateCommands = ref<PluginCommand[]>([]), query = ref<string | null>(null), error = ref(''), loading = ref(false), active = ref(0)
const panel = ref<HTMLElement>(), dismissedText = ref<string | null>(null)
const availableHeight = ref(300)
const open = computed(() => query.value !== null)
const commands = computed<PluginCommand[]>(() => [
  ...props.agents.filter(value => value.enabled),
  ...templateCommands.value,
  ...pluginCommands.value,
])
const matching = computed(() => matchingPluginCommands(commands.value, query.value || ''))
const activeId = computed(() => open.value && !loading.value && matching.value[active.value] ? `plugin-command-${active.value}` : undefined)
let generation = 0

// 使关闭或切换会话前发出的请求失效，不保留上一范围的候选项。
function close(dismiss = false) {
  if (dismiss) dismissedText.value = props.input?.value ?? props.text
  generation++; query.value = null; pluginCommands.value = []; templateCommands.value = []; loading.value = false; error.value = ''
}
// 每次唤起重新读取启用选择，安装、停用或范围变化在下一次打开时生效。
async function load() {
  const version = ++generation
  pluginCommands.value = []; templateCommands.value = []; error.value = ''; loading.value = true
  const templatePath = props.sessionId
    ? `/sessions/${props.sessionId}/prompt-templates`
    : props.workspaceId ? `/workspaces/${props.workspaceId}/prompt-templates` : ''
  try {
    const [values, templates] = await Promise.all([
      fetchPluginCommands(api, props.sessionId),
      templatePath ? api<PromptTemplate[]>(templatePath).catch(() => [] as PromptTemplate[]) : Promise.resolve([] as PromptTemplate[]),
    ])
    if (version === generation) {
      pluginCommands.value = values
      templateCommands.value = templates.map(item => ({
        id: item.id,
        description: item.description,
        templateContent: item.content,
        sourcePath: item.sourcePath,
      }))
    }
  }
  catch { if (version === generation) error.value = '插件命令读取失败。' }
  finally { if (version === generation) loading.value = false }
}
// 输入、光标移动及选区变化后，只在首个命令标记中展示补全。
function sync() {
  const input = props.input
  const value = input && document.activeElement === input && !props.disabled && dismissedText.value !== input.value
    ? slashCommandQuery(input.value, input.selectionStart, input.selectionEnd) : null
  if (value === null) { if (open.value) close(); return }
  const composerTop = input!.closest('.composer')?.getBoundingClientRect().top || 0
  const boundaryTop = input!.closest('.chat-panel')?.getBoundingClientRect().top || 0
  availableHeight.value = Math.max(0, composerTop - boundaryTop - 16)
  const opening = !open.value
  query.value = value
  if (opening) void load()
}
// 用户明确回到输入框时，允许再次打开刚关闭的候选菜单。
function focus() { dismissedText.value = null; sync() }
// 选择只填入草稿并恢复光标，发送仍由用户确认。
async function choose(command: PluginCommand) {
  if (props.disabled || loading.value) return
  const raw = props.input?.value || props.text
  const value = command.templateContent
    ? expandPromptTemplate(raw, command.templateContent)
    : completePluginCommand(raw, command.id)
  close(true); emit('select', value.text)
  await nextTick(); props.input?.focus(); props.input?.setSelectionRange(value.caret, value.caret)
}
function commandGroup(command: PluginCommand) {
  return command.agentId ? '外部智能体' : command.templateContent ? '项目模板' : '插件命令'
}
// 在发送快捷键之前处理补全，输入法确认和修饰键回车继续遵循原来的规则。
function keydown(event: KeyboardEvent): boolean {
  if (!open.value || event.isComposing || event.keyCode === 229) return false
  if (event.key === 'Escape') { if (event.repeat) return true; event.preventDefault(); close(true); return true }
  if (event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) { if (event.key === 'Tab') close(true); return false }
  if (['ArrowDown', 'ArrowUp'].includes(event.key) && matching.value.length) {
    event.preventDefault(); active.value = (active.value + (event.key === 'ArrowDown' ? 1 : -1) + matching.value.length) % matching.value.length
    return true
  }
  if (event.repeat) return false
  if (event.key === 'Enter' && loading.value) { event.preventDefault(); return true }
  if (['Enter', 'Tab'].includes(event.key) && matching.value[active.value]) {
    event.preventDefault(); void choose(matching.value[active.value]!); return true
  }
  if (event.key === 'Tab') close(true)
  return false
}
// 点击菜单与输入框之外时关闭，避免占用其他选择器。
function outside(event: PointerEvent) { if (event.target !== props.input && !panel.value?.contains(event.target as Node)) close(true) }
watch(() => props.text, () => { void nextTick(sync) })
watch(() => [props.sessionId, props.disabled], () => { dismissedText.value = null; close() })
watch([query, commands], () => { active.value = 0 })
watch(activeId, () => { void nextTick(() => { if (activeId.value) panel.value?.querySelector(`#${activeId.value}`)?.scrollIntoView({ block: 'nearest' }) }) })
watch(() => props.input, (input, previous) => {
  for (const [name, callback] of [['focus', focus], ['click', focus], ['keyup', sync], ['select', sync], ['blur', sync]] as const) {
    previous?.removeEventListener(name, callback); input?.addEventListener(name, callback)
  }
}, { flush: 'post' })
onMounted(() => { document.addEventListener('pointerdown', outside); window.addEventListener('resize', sync) })
onUnmounted(() => {
  generation++; document.removeEventListener('pointerdown', outside); window.removeEventListener('resize', sync)
  for (const [name, callback] of [['focus', focus], ['click', focus], ['keyup', sync], ['select', sync], ['blur', sync]] as const) props.input?.removeEventListener(name, callback)
})
defineExpose({ keydown, open, activeId })
</script>
<template>
  <Transition name="ui-pop">
    <section v-if="open" ref="panel" class="slash-command-menu" :style="{ maxHeight: `${availableHeight}px` }" aria-label="斜杠命令">
      <header><span><UiIcon name="cube" :size="15" /> 斜杠命令</span><small>↑↓ 选择 · Enter 填入</small></header>
      <p v-if="loading" role="status">正在读取命令…</p>
      <p v-if="error" role="alert">{{ error }} <button type="button" @mousedown.prevent @click="load">重试</button></p>
      <div v-if="!loading && matching.length" id="plugin-command-options" class="slash-command-options" role="listbox" aria-label="可用命令">
        <template v-for="(command, index) in matching" :key="command.agentId ? `agent:${command.id}` : command.templateContent ? `tpl:${command.id}` : `plugin:${command.id}`">
          <div v-if="index === 0 || commandGroup(matching[index - 1]!) !== commandGroup(command)" class="command-group" :class="{ 'has-divider': index > 0 }" role="presentation">{{ commandGroup(command) }}</div>
          <button :id="`plugin-command-${index}`" type="button" role="option" tabindex="-1" :aria-selected="active === index" :class="{ active: active === index }" :title="command.sourcePath ? `${command.sourcePath}：${command.description}` : `/${command.id}: ${command.description}`" @mouseenter="active = index" @mousedown.prevent @click="choose(command)"><span><strong>/{{ command.id }}</strong><small>{{ command.description }}</small></span><UiIcon v-if="active === index" name="chevron" :size="15" /></button>
        </template>
      </div>
      <p v-else-if="!loading && !error" role="status">{{ commands.length ? '没有匹配的命令' : '暂无可用命令，可在设置 → 扩展中启用插件或外部智能体' }}</p>
      <footer>选择后可补充任务要求，再发送消息。<span>Esc 关闭</span></footer>
    </section>
  </Transition>
</template>
<style scoped>
.command-group { padding: 6px 10px 4px; color: var(--muted); font-size: var(--font-caption); font-weight: 550; }
.command-group.has-divider { margin-top: 4px; padding-top: 8px; border-top: 0.5px solid var(--border); }
.slash-command-menu { position: absolute; z-index: 12; left: 0; right: 0; bottom: calc(100% + 8px); padding: 6px; background: var(--surface); border: 0.5px solid var(--border); border-radius: var(--radius-lg); box-shadow: var(--popover-shadow); color: var(--text); display: flex; flex-direction: column; overflow: hidden; animation: pop-in .15s ease-out; }
header, footer { display: flex; flex-shrink: 0; align-items: center; justify-content: space-between; gap: 12px; padding: 8px 10px; font-size: var(--font-caption); color: var(--muted); }
header { border-bottom: 0.5px solid var(--border); margin-bottom: 4px; }
header > span { display: flex; align-items: center; gap: 6px; font-weight: 550; }
header small, footer { font-size: var(--font-caption); }
footer { border-top: 0.5px solid var(--border); margin-top: 6px; flex-wrap: wrap; }
footer > span { margin-left: auto; }
.slash-command-options { overflow-y: auto; min-height: 0; max-height: min(250px, 32dvh); overscroll-behavior: contain; }
.slash-command-options button { width: 100%; display: flex; align-items: center; justify-content: space-between; gap: 10px; text-align: left; border: 0; background: transparent; padding: 10px; border-radius: var(--radius-md); }
.slash-command-options button.active { background: var(--accent-soft); color: var(--accent); }
.slash-command-options button > span { min-width: 0; }
.slash-command-options strong, .slash-command-options small { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.slash-command-options strong { font-size: var(--font-body); font-weight: 550; }
.slash-command-options small { font-size: var(--font-caption); color: var(--muted); margin-top: 5px; }
p { font-size: var(--font-caption); color: var(--muted); padding: 8px 10px; line-height: 1.7; }
p button { padding: 4px 8px; font-size: var(--font-caption); }
</style>
