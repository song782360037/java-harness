<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import HtmlPreviewModal from './HtmlPreviewModal.vue'
import { renderMarkdown } from './markdown'
import { highlightCodeLine } from './workspaceExplorer'

const props = defineProps<{ content: string; streaming?: boolean }>()
const rendered = computed(() => renderMarkdown(props.content, highlightCodeLine))
const container = ref<HTMLElement>()
const previewHtml = ref<string | null>(null)
const copyTimers = new Map<HTMLButtonElement, ReturnType<typeof setTimeout>>()

function blockKey(node: ChildNode): string {
  if (node.nodeType !== Node.ELEMENT_NODE) return node.textContent || ''
  const el = node as HTMLElement
  if (el.classList.contains('md-code-block')) {
    const lang = el.querySelector('.md-code-lang')?.textContent || ''
    const code = el.querySelector('pre code')?.innerHTML || ''
    return `code:${lang}:${code}`
  }
  return el.outerHTML
}

/** 增量同步顶层块级节点，流式输出时保留已稳定代码块/表格的滚动位置、划词选区和“已复制”状态。 */
function syncDom(html: string) {
  const root = container.value
  if (!root) return
  const template = document.createElement('template')
  template.innerHTML = html
  const nextNodes = Array.from(template.content.childNodes)
  const currentNodes = Array.from(root.childNodes)

  let i = 0
  while (i < nextNodes.length && i < currentNodes.length) {
    const cur = currentNodes[i]!
    const next = nextNodes[i]!
    if (cur.nodeType === next.nodeType && blockKey(cur) === blockKey(next)) {
      i++
      continue
    }
    // 同为代码块且语言相同：仅更新 <code> 内部，保留横向滚动位置与复制按钮状态。
    if (
      cur.nodeType === Node.ELEMENT_NODE &&
      next.nodeType === Node.ELEMENT_NODE &&
      (cur as HTMLElement).classList.contains('md-code-block') &&
      (next as HTMLElement).classList.contains('md-code-block')
    ) {
      const curLang = (cur as HTMLElement).querySelector('.md-code-lang')
      const nextLang = (next as HTMLElement).querySelector('.md-code-lang')
      const curCode = (cur as HTMLElement).querySelector('pre code')
      const nextCode = (next as HTMLElement).querySelector('pre code')
      if (curCode && nextCode) {
        if (curLang && nextLang && curLang.textContent !== nextLang.textContent) {
          curLang.textContent = nextLang.textContent
        }
        const curActions = (cur as HTMLElement).querySelector('.md-code-actions')
        const nextActions = (next as HTMLElement).querySelector('.md-code-actions')
        if (curActions && nextActions && !!curActions.querySelector('.md-code-preview') !== !!nextActions.querySelector('.md-code-preview')) {
          curActions.replaceWith(nextActions)
        }
        curCode.className = nextCode.className
        curCode.innerHTML = nextCode.innerHTML
        i++
        continue
      }
    }
    root.replaceChild(next, cur)
    i++
  }
  while (root.childNodes.length > nextNodes.length) {
    root.removeChild(root.lastChild!)
  }
  while (i < nextNodes.length) {
    root.appendChild(nextNodes[i]!)
    i++
  }
}

async function onClick(event: MouseEvent) {
  const target = event.target as HTMLElement | null
  const previewBtn = target?.closest<HTMLButtonElement>('.md-code-preview')
  if (previewBtn && container.value?.contains(previewBtn)) {
    const block = previewBtn.closest('.md-code-block')
    const code = block?.querySelector('pre code') ?? block?.querySelector('pre')
    previewHtml.value = code?.textContent ?? ''
    return
  }
  const button = target?.closest<HTMLButtonElement>('.md-code-copy')
  if (!button || !container.value?.contains(button)) return
  const block = button.closest('.md-code-block')
  const code = block?.querySelector('pre code') ?? block?.querySelector('pre')
  const text = code?.textContent ?? ''
  const prevTimer = copyTimers.get(button)
  if (prevTimer) clearTimeout(prevTimer)
  try {
    await navigator.clipboard.writeText(text)
    button.textContent = '已复制'
    button.classList.add('copied')
  } catch {
    button.textContent = '复制失败'
    button.classList.remove('copied')
  }
  const timer = setTimeout(() => {
    copyTimers.delete(button)
    button.textContent = '复制'
    button.classList.remove('copied')
  }, 1800)
  copyTimers.set(button, timer)
}

onMounted(() => syncDom(rendered.value))
watch(rendered, value => syncDom(value))
onUnmounted(() => {
  for (const timer of copyTimers.values()) clearTimeout(timer)
  copyTimers.clear()
})
</script>
<template>
  <div ref="container" class="markdown-content" :class="{ 'is-streaming': streaming }" @click="onClick"></div>
  <HtmlPreviewModal
    v-if="previewHtml !== null"
    :html="previewHtml"
    title="HTML 代码预览"
    @close="previewHtml = null"
  />
</template>
