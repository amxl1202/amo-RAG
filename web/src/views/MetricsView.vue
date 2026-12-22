<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../api'

const days = ref(7)
const summary = ref(null)
const loading = ref(false)
const error = ref('')
let requestId = 0

const num = value => value == null ? '—' : Number(value).toLocaleString('zh-CN')
const pct = value => value == null ? '—' : (value * 100).toFixed(1) + '%'
const ms = value => value == null ? '—' : Math.round(value).toLocaleString('zh-CN') + ' ms'
const yuan = value => value == null ? '—' : '¥' + Number(value).toFixed(value < .01 ? 4 : 2)
const proportion = (value, total) => (total > 0 ? Math.max(0, Math.min(100, value / total * 100)) : 0) + '%'

const outcomes = computed(() => {
  const s = summary.value
  return s ? [
    { title: '有依据', value: s.answered, color: '#2d806d' },
    { title: '拒答', value: s.refused, color: '#bb924f' },
    { title: '服务异常', value: s.failed, color: '#b85658' },
  ] : []
})
const latencies = computed(() => {
  const s = summary.value
  return s ? [
    { title: '检索 P50', value: s.p50RetrievalMs, color: '#8dbab2' },
    { title: '检索 P95', value: s.p95RetrievalMs, color: '#2d806d' },
    { title: '回答 P50', value: s.p50AnswerMs, color: '#96acba' },
    { title: '回答 P95', value: s.p95AnswerMs, color: '#39647b' },
  ] : []
})
const latencyMax = computed(() => Math.max(1, ...latencies.value.map(item => item.value)))
const tokenParts = computed(() => {
  const s = summary.value
  return s ? [
    { title: '生成输入', value: s.generationPromptTokens, color: '#2d806d' },
    { title: '生成输出', value: s.generationCompletionTokens, color: '#83b7a7' },
    { title: '自检输入', value: s.checkPromptTokens, color: '#39647b' },
    { title: '自检输出', value: s.checkCompletionTokens, color: '#a5bdca' },
  ] : []
})

async function refresh() {
  const id = ++requestId
  loading.value = true
  error.value = ''
  summary.value = null
  try {
    const result = await api.metricsSummary(days.value)
    if (id === requestId) summary.value = result
  } catch (e) {
    if (id === requestId) error.value = e.message
  } finally {
    if (id === requestId) loading.value = false
  }
}
function changeDays(value) {
  if (days.value === value) return
  days.value = value
  refresh()
}
onMounted(refresh)
onUnmounted(() => { requestId++ })
</script>

<template>
  <div class="page">
    <header class="page-head">
      <div><h1>运行指标</h1><p>跟踪问答结果、响应时间、模型消耗和自检恢复情况。</p></div>
      <div class="toolbar">
        <div class="range" role="group" aria-label="统计时间范围">
          <button v-for="n in [1, 7, 30]" :key="n" :aria-pressed="days === n" :class="{ active: days === n }" @click="changeDays(n)">{{ n === 1 ? '近 1 天' : '近 ' + n + ' 天' }}</button>
        </div>
        <button class="btn small" :disabled="loading" @click="refresh()">↻ 刷新</button>
      </div>
    </header>
    <div v-if="error" class="error-bar" role="alert">{{ error }}<button class="btn small" @click="refresh">重试</button></div>
    <div v-else-if="loading" class="panel empty" role="status">正在加载近 {{ days }} 天的指标…</div>
    <template v-else-if="summary">
      <p v-if="!summary.total" class="panel empty no-data">当前时间范围内暂无问答记录，产生问答后将在这里显示统计。</p>
      <section class="headline-grid" aria-label="核心指标">
        <div class="panel metric"><span>问答总数</span><strong>{{ num(summary.total) }}</strong><small>近 {{ days }} 天</small></div>
        <div class="panel metric"><span>拒答率</span><strong>{{ summary.total ? pct(summary.refusalRate) : '—' }}</strong><small>{{ num(summary.refused) }} 条拒答</small></div>
        <div class="panel metric"><span>P95 回答耗时</span><strong>{{ summary.total ? ms(summary.p95AnswerMs) : '—' }}</strong><small>生成与自检</small></div>
        <div class="panel metric"><span>单题估算成本</span><strong>{{ summary.total ? yuan(summary.avgCostPerQuestionYuan) : '—' }}</strong><small>累计 {{ yuan(summary.estimatedCostYuan) }}</small></div>
      </section>
      <div class="metrics-grid">
        <section class="panel chart-panel">
          <div class="chart-head"><h2>问答结果分布</h2><span>共 {{ num(summary.total) }} 题</span></div>
          <div class="outcome-value">{{ summary.total ? pct(summary.answered / summary.total) : '—' }}<span>有依据</span></div>
          <div class="stacked" aria-hidden="true">
            <div v-for="item in outcomes" :key="item.title" :style="{ width: proportion(item.value, summary.total), background: item.color }"></div>
          </div>
          <div v-for="item in outcomes" :key="item.title" class="legend-row"><span><i :style="{ background: item.color }"></i>{{ item.title }}</span><strong>{{ num(item.value) }}</strong><span>{{ summary.total ? pct(item.value / summary.total) : '—' }}</span></div>
          <p class="note">离线评估集的预设拒答题占 10/59（约 17%），实际问题分布可能不同。</p>
        </section>
        <section class="panel chart-panel">
          <div class="chart-head"><h2>服务延迟</h2><span>毫秒 · 同一刻度</span></div>
          <div class="latency-chart">
            <div v-for="item in latencies" :key="item.title" class="latency-row">
              <span>{{ item.title }}</span><div class="bar-track" aria-hidden="true"><i :style="{ width: proportion(item.value, latencyMax), background: item.color }"></i></div><strong>{{ summary.total ? ms(item.value) : '—' }}</strong>
            </div>
          </div>
          <p class="note">回答耗时包括生成与自检。P95 表示 95% 的记录在此耗时以内。</p>
        </section>
        <section class="panel chart-panel">
          <div class="chart-head"><h2>自检与可靠性</h2><span>问题级统计</span></div>
          <div class="quality-summary">
            <div><span>最终失败率</span><strong>{{ summary.checkedQuestions ? pct(summary.checkFailureRate) : '—' }}</strong></div>
            <div><span>重试成功率</span><strong>{{ summary.checkRetriedQuestions ? pct(summary.checkRetrySuccessRate) : '—' }}</strong></div>
          </div>
          <dl class="data-rows">
            <div><dt>执行自检 / 最终失败</dt><dd>{{ num(summary.checkedQuestions) }} / {{ num(summary.checkFailedQuestions) }}</dd></div>
            <div><dt>重试 / 恢复</dt><dd>{{ num(summary.checkRetriedQuestions) }} / {{ num(summary.checkRecoveredQuestions) }}</dd></div>
            <div><dt>输出异常 / 其中序号异常</dt><dd>{{ num(summary.checkInvalidOutputQuestions) }} / {{ num(summary.checkInvalidIndexQuestions) }}</dd></div>
            <div><dt>问答失败率</dt><dd>{{ summary.total ? pct(summary.failureRate) : '—' }}</dd></div>
            <div><dt>平均引用条数</dt><dd>{{ summary.total ? Number(summary.avgCitations).toFixed(1) : '—' }}</dd></div>
          </dl>
        </section>
        <section class="panel chart-panel">
          <div class="chart-head"><h2>模型消耗</h2><span>累计 token</span></div>
          <div class="outcome-value">{{ num(summary.totalTokens) }}<span>token</span></div>
          <div class="stacked" aria-hidden="true"><div v-for="part in tokenParts" :key="part.title" :style="{ width: proportion(part.value, summary.totalTokens), background: part.color }"></div></div>
          <div class="token-legend">
            <div v-for="part in tokenParts" :key="part.title"><span><i :style="{ background: part.color }"></i>{{ part.title }}</span><strong>{{ num(part.value) }}</strong></div>
          </div>
          <dl class="data-rows">
            <div><dt>估算总成本</dt><dd>{{ yuan(summary.estimatedCostYuan) }}</dd></div>
            <div><dt>断线问答数</dt><dd>{{ num(summary.disconnectedStreamQuestions) }}</dd></div>
            <div><dt>断线问答 token（含断线前）</dt><dd>{{ num(summary.disconnectedStreamTokens) }}</dd></div>
          </dl>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.toolbar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.range { display: flex; border: 1px solid var(--line); padding: 3px; background: white; border-radius: 7px; }
.range button { border: 0; border-radius: 5px; padding: 7px 12px; color: var(--muted); background: transparent; font-size: .82rem; white-space: nowrap; }
.range button.active { background: var(--accent-soft); color: var(--accent); font-weight: 700; }
.no-data { margin-bottom: 18px; padding: 18px; }
.headline-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 15px; margin-bottom: 20px; }
.metric { padding: 21px; display: flex; flex-direction: column; gap: 11px; }
.metric > span { color: var(--muted); font-size: .84rem; font-weight: 600; }
.metric strong { color: var(--ink); font-size: clamp(21px,2.3vw,32px); font-variant-numeric: tabular-nums; letter-spacing: -.035em; white-space: nowrap; }
.metric small { color: var(--muted); font-size: .77rem; }
.metrics-grid { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 18px; }
.chart-panel { padding: 23px; min-width: 0; }
.chart-head { display: flex; justify-content: space-between; gap: 8px; align-items: center; margin-bottom: 22px; flex-wrap: wrap; }
.chart-head h2 { font-size: 1.1rem; font-weight: 650; }
.chart-head > span { color: var(--muted); font-size: .78rem; }
.outcome-value { display: flex; align-items: baseline; gap: 9px; font-weight: 700; font-size: 30px; line-height: 1; letter-spacing: -.035em; font-variant-numeric: tabular-nums; }
.outcome-value span { font-size: .8rem; color: var(--muted); font-weight: 500; letter-spacing: normal; }
.stacked { display: flex; height: 16px; border-radius: 5px; overflow: hidden; background: #e8efee; margin: 17px 0; }
.stacked div { flex-shrink: 0; }
.legend-row { display: grid; grid-template-columns: minmax(100px,1fr) 1fr 72px; align-items: center; gap: 8px; font-size: .86rem; padding: 9px 0; border-bottom: 1px solid #e8eeee; }
.legend-row > span:first-child, .token-legend span { display: flex; align-items: center; gap: 7px; }
.legend-row > span:last-child { color: var(--muted); text-align: right; }
.legend-row strong, .token-legend strong { text-align: right; font-variant-numeric: tabular-nums; }
.legend-row i, .token-legend i { width: 9px; height: 9px; border-radius: 2px; flex-shrink: 0; }
.note { color: var(--muted); font-size: .79rem; line-height: 1.7; margin-top: 16px; }
.latency-chart { display: grid; gap: 19px; padding: 10px 0 16px; }
.latency-row { display: grid; grid-template-columns: 67px minmax(0,1fr) 85px; align-items: center; gap: 10px; font-size: .8rem; }
.latency-row strong { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
.bar-track { height: 13px; background: #eef2f2; border-radius: 4px; overflow: hidden; }
.bar-track i { display: block; height: 100%; border-radius: 4px; }
.quality-summary { display: grid; grid-template-columns: repeat(2,1fr); gap: 10px; margin-bottom: 11px; }
.quality-summary div { display: grid; gap: 8px; background: #f4f8f6; border-radius: 7px; padding: 14px; }
.quality-summary span { color: var(--muted); font-size: .8rem; }
.quality-summary strong { font-size: 26px; font-variant-numeric: tabular-nums; }
.data-rows { margin: 0; }
.data-rows div { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 11px 0; border-bottom: 1px solid #e8eeee; font-size: .84rem; }
.data-rows div:last-child { border: 0; padding-bottom: 0; }
.data-rows dt { color: var(--muted); }
.data-rows dd { margin: 0; font-weight: 650; flex: none; text-align: right; font-variant-numeric: tabular-nums; }
.token-legend { display: grid; gap: 12px 16px; grid-template-columns: repeat(2,minmax(0,1fr)); font-size: .82rem; padding: 1px 0 10px; }
.token-legend div { display: flex; justify-content: space-between; gap: 7px; align-items: center; }
@media (max-width: 1120px) { .headline-grid { grid-template-columns: repeat(2,minmax(0,1fr)); } .metrics-grid { grid-template-columns: 1fr; } }
@media (max-width: 520px) { .metric { padding: 15px; } .chart-panel { padding: 18px; } .headline-grid { gap: 10px; } .token-legend { grid-template-columns: 1fr; } .latency-row { grid-template-columns: 65px minmax(0,1fr) 73px; gap: 7px; } }
</style>
