<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from './api'
import { cacheRate, chartBars, compactTokens, dayTotal, heatmapWeeks, type UsageStatistics } from './usage'
import UiIcon from './UiIcon.vue'
import BotLookAvatar from './bots/BotLookAvatar.vue'
import { botApi, type BotUsageReport, type BotUsageTotals } from './bots/api'
const ranges = [{ days: 1, label: '今天' }, { days: 7, label: '7 天' }, { days: 30, label: '30 天' }, { days: 0, label: '全部' }] as const
const colors: Record<string, string> = { harness: 'var(--usage-harness)', 'claude-code': 'var(--usage-claude)', codex: 'var(--usage-codex)', workbuddy: 'var(--usage-workbuddy)', qoder: 'var(--usage-qoder)', antigravity: 'var(--usage-antigravity)' }
const days = ref<number>(7)
const rangeLabel = computed(() => ({ 1: '今天', 7: '近 7 天', 30: '近 30 天', 0: '全部时间' }[days.value]))
const stats = ref<UsageStatistics | null>(null)
const botUsage = ref<BotUsageReport | null>(null)
const loading = ref(false)
// 请求超过 300ms 才显示等待动效，避免缓存命中时闪烁。
const slow = ref(false)
let slowTimer: number | undefined
const heatScroll = ref<HTMLElement>()
const error = ref('')
const activeBarTip = ref('')
const activeHeatTip = ref('')
const total = computed(() => stats.value ? stats.value.totals.inputTokens + stats.value.totals.outputTokens : 0)
const botTotalsSum = (t?: BotUsageTotals | null) => (t ? t.inputTokens + t.outputTokens : 0)
const chart = computed(() => chartBars(stats.value ?? { days: [], hours: [] }))
const bars = computed(() => chart.value.bars)
// 小时图每 6 小时标注一次并对齐到对应柱子所在列，其余只标首尾日期。
const axisLabels = computed(() => chart.value.unit === 'hour'
  ? [0, 6, 12, 18, 23].map(hour => ({ text: bars.value[hour].date, column: hour + 1 }))
  : [...new Set([bars.value[0]?.date, bars.value[bars.value.length - 1]?.date].filter(Boolean))].map(text => ({ text, column: 0 })))
const peak = computed(() => Math.max(0, ...bars.value.map(dayTotal)))
// 只标注日、三、六，其余行留空以保持 7 行网格对齐。
const weekdays = ['日', '', '', '三', '', '', '六']
const weeks = computed(() => stats.value ? heatmapWeeks(stats.value.heatmap) : [])
const heatLabel = computed(() => {
  const tokens = stats.value?.heatmap.tokens ?? []
  return `近一年每日用量热力图：${tokens.filter(value => value > 0).length} 天有用量，合计 ${compactTokens(tokens.reduce((sum, value) => sum + value, 0))} tokens`
})
const labels = computed(() => Object.fromEntries((stats.value?.sources ?? []).map(source => [source.id, source.label])))
const percent = (value: number) => `${(value * 100).toFixed(value > 0 && value < 0.1 ? 1 : 0)}%`
const number = (value: number) => value.toLocaleString('zh-CN')
/** 拉取所选范围的统计；首次读取本地 agent 日志可能需要数秒。 */
async function load(range = days.value) {
  if (loading.value) return
  loading.value = true; error.value = ''
  slowTimer = window.setTimeout(() => { slow.value = true }, 300)
  // 成功后才切换范围，失败时按钮与数据仍保持一致。
  try {
    const [usageData, botsData] = await Promise.all([
      api<UsageStatistics>(`/usage?days=${range}`),
      botApi.usage(range).catch(() => null),
    ])
    stats.value = usageData
    botUsage.value = botsData
    days.value = range
    // 窄屏下热力图可横向滚动，默认停在最近几周。
    await nextTick()
    if (heatScroll.value) heatScroll.value.scrollLeft = heatScroll.value.scrollWidth
  }
  catch (cause) { error.value = cause instanceof Error ? cause.message : '统计读取失败' }
  finally { window.clearTimeout(slowTimer); slow.value = false; loading.value = false }
}
const color = (source: string) => colors[source] ?? 'var(--muted)'
/** 图例只列出当前周期有用量的来源。 */
const activeSources = computed(() => stats.value?.sources.filter(source => bars.value.some(bar => bar.tokens[source.id])) ?? [])
function barLabel(date: string, tokens: Record<string, number>) {
  const parts = Object.entries(tokens).map(([source, value]) => `${labels.value[source] ?? source} ${compactTokens(value)}`)
  return `${date}：${parts.length ? parts.join('，') : '无用量'}`
}
onMounted(load)
onBeforeUnmount(() => window.clearTimeout(slowTimer))
</script>
<template>
  <section class="usage-settings" aria-label="使用统计" :aria-busy="loading">
    <div class="usage-toolbar">
      <div class="usage-ranges" role="group" aria-label="统计范围">
        <button v-for="range in ranges" :key="range.days" type="button" :class="{ selected: days === range.days }" :aria-pressed="days === range.days" :disabled="loading" @click="range.days !== days && load(range.days)">{{ range.label }}</button>
      </div>
      <button type="button" class="usage-refresh" :disabled="loading" @click="load()"><UiIcon name="refresh" :size="15" :class="{ spinning: slow }" /><span>{{ loading ? '读取中' : '刷新' }}</span></button>
    </div>
    <p v-if="error" role="alert" class="dialog-error">{{ error }}</p>
    <div v-if="slow && !stats" class="usage-loading" role="status">
      <p><span class="loading-indicator" aria-hidden="true" />正在读取用量数据</p>
      <div class="usage-cards" aria-hidden="true"><div v-for="item in 5" :key="item" class="usage-skeleton" /></div>
      <div class="usage-skeleton tall" aria-hidden="true" />
    </div>
    <div v-if="stats" class="usage-body" :class="{ stale: slow }">
      <div class="usage-heading-row"><h2 class="usage-heading">{{ rangeLabel }}统计</h2></div>
      <div class="usage-cards">
        <div><span>总 tokens</span><strong :title="number(total)">{{ compactTokens(total) }}</strong></div>
        <div><span>输入</span><strong :title="number(stats.totals.inputTokens)">{{ compactTokens(stats.totals.inputTokens) }}</strong></div>
        <div><span>输出</span><strong :title="number(stats.totals.outputTokens)">{{ compactTokens(stats.totals.outputTokens) }}</strong></div>
        <div><span>缓存命中</span><strong>{{ percent(cacheRate(stats.totals)) }}</strong><small>{{ compactTokens(stats.totals.cachedTokens) }}</small></div>
        <div><span>模型调用</span><strong>{{ number(stats.totals.calls) }}</strong></div>
      </div>
      <div class="usage-heading-row"><h2 class="usage-heading">{{ rangeLabel }} · {{ { hour: '每小时用量', day: '每日用量', month: '每月用量' }[chart.unit] }}</h2><span>{{ activeBarTip || `峰值 ${compactTokens(peak)} tokens` }}</span></div>
      <div class="usage-chart-legend" aria-label="用量来源"><span v-for="source in activeSources" :key="source.id"><i :style="{ background: color(source.id) }" aria-hidden="true" />{{ source.label }}</span></div>
      <div class="usage-chart" :class="{ 'is-empty': peak === 0 }" role="list" aria-label="所选周期用量趋势" @mouseleave="activeBarTip = ''">
        <p v-if="peak === 0" class="usage-chart-empty">所选时间范围内暂无用量记录</p>
        <div v-else v-for="bar in bars" :key="bar.date" class="usage-bar" role="listitem" tabindex="0" :title="barLabel(bar.date, bar.tokens)" :aria-label="barLabel(bar.date, bar.tokens)" @mouseenter="activeBarTip = barLabel(bar.date, bar.tokens)" @focus="activeBarTip = barLabel(bar.date, bar.tokens)" @blur="activeBarTip = ''">
          <div class="usage-stack" :style="{ height: `${dayTotal(bar) / Math.max(1, peak) * 100}%` }">
            <span v-for="source in stats.sources" v-show="bar.tokens[source.id]" :key="source.id" :style="{ flexGrow: bar.tokens[source.id] ?? 0, background: color(source.id) }" />
          </div>
        </div>
      </div>
      <div class="usage-axis" :class="{ hourly: chart.unit === 'hour' }" aria-hidden="true"><span v-for="label in axisLabels" :key="label.text" :style="label.column ? { gridColumn: label.column } : undefined">{{ label.text }}</span></div>
      <div class="usage-heading-row"><h2 class="usage-heading">近一年每日用量</h2><span>{{ activeHeatTip || stats.heatmap.zone }}</span></div>
      <div class="usage-heatmap" @mouseleave="activeHeatTip = ''">
        <div ref="heatScroll" class="heat-scroll">
          <div class="heat-grid" role="img" :aria-label="heatLabel" :style="{ '--weeks': weeks.length }">
            <span aria-hidden="true" /><span v-for="(day, index) in weekdays" :key="index" class="heat-weekday" aria-hidden="true">{{ day }}</span>
            <template v-for="week in weeks" :key="week.days[0].date">
              <span class="heat-month" aria-hidden="true">{{ week.month }}</span>
              <i v-for="day in week.days" :key="day.date" :class="`level-${day.level}`" :title="`${day.date}：${compactTokens(day.tokens)} tokens`" @mouseenter="activeHeatTip = `${day.date}：${compactTokens(day.tokens)} tokens`" />
              <span v-for="pad in 7 - week.days.length" :key="`pad-${pad}`" aria-hidden="true" />
            </template>
          </div>
        </div>
        <div class="heat-legend" aria-hidden="true"><span>少</span><i v-for="level in 5" :key="level" :class="`level-${level - 1}`" /><span>多</span></div>
      </div>
      <h2 class="usage-heading">来源</h2>
      <ul class="usage-sources">
        <li v-for="source in stats.sources" :key="source.id">
          <i :style="{ background: color(source.id) }" aria-hidden="true" />
          <span>{{ source.label }}</span>
          <small v-if="!source.available">未检测到本地日志</small>
          <strong>{{ compactTokens(source.totals.inputTokens + source.totals.outputTokens) }}</strong>
          <small>{{ number(source.totals.calls) }} 次</small>
        </li>
      </ul>
      <h2 class="usage-heading">模型</h2>
      <p v-if="!stats.models.length" class="usage-empty">所选范围内没有用量记录。</p>
      <div v-else class="usage-table-wrap">
        <table class="usage-table">
          <thead><tr><th scope="col">模型</th><th scope="col">来源</th><th scope="col">输入</th><th scope="col">输出</th><th scope="col">缓存</th><th scope="col">调用</th></tr></thead>
          <tbody>
            <tr v-for="item in stats.models" :key="`${item.source}/${item.model}`">
              <th scope="row" :title="item.model">{{ item.model }}</th>
              <td>{{ labels[item.source] ?? item.source }}</td>
              <td>{{ compactTokens(item.totals.inputTokens) }}</td>
              <td>{{ compactTokens(item.totals.outputTokens) }}</td>
              <td>{{ percent(cacheRate(item.totals)) }}</td>
              <td>{{ number(item.totals.calls) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <template v-if="botUsage && botUsage.bots.length">
        <div class="usage-heading-row">
          <h2 class="usage-heading">Bot 团队用量（按成员与来源）</h2>
          <span>
            对话 {{ compactTokens(botTotalsSum(botUsage.bySource.chat)) }} ·
            后台任务 {{ compactTokens(botTotalsSum(botUsage.bySource.task)) }} ·
            例行 {{ compactTokens(botTotalsSum(botUsage.bySource.routine)) }}
          </span>
        </div>
        <div class="usage-table-wrap">
          <table class="usage-table usage-table-bots">
            <thead>
              <tr>
                <th scope="col">成员</th>
                <th scope="col">对话</th>
                <th scope="col">后台任务</th>
                <th scope="col">例行任务</th>
                <th scope="col">缓存命中</th>
                <th scope="col">合计</th>
                <th scope="col">调用</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in botUsage.bots" :key="row.botId">
                <th scope="row">
                  <span class="usage-bot-cell">
                    <BotLookAvatar :shape="row.shape" :color="row.color" :avatar-url="row.avatarUrl" :size="20" />
                    <span>{{ row.botName }}</span>
                  </span>
                </th>
                <td>{{ compactTokens(botTotalsSum(row.chat)) }}</td>
                <td>{{ compactTokens(botTotalsSum(row.task)) }}</td>
                <td>{{ compactTokens(botTotalsSum(row.routine)) }}</td>
                <td>{{ percent(cacheRate(row.totals)) }}</td>
                <td><strong>{{ compactTokens(botTotalsSum(row.totals)) }}</strong></td>
                <td>{{ number(row.totals.calls) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </div>
  </section>
</template>
