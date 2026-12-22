<script setup>
import { computed, nextTick, onMounted, onUnmounted, reactive, ref } from 'vue'
import { marked } from 'marked'
import DOMPurify from 'dompurify'
import { ElMessage } from 'element-plus/es/components/message/index.mjs'
import { api } from '../api'

defineOptions({ name: 'ChatView' })
const question = ref('')
const turns = ref([])
const loading = ref(false)
const scroller = ref(null)
const composer = ref(null)
const evidenceClose = ref(null)
const evidencePanel = ref(null)
const follow = ref(true)
const sourceTurn = ref(null)
const activeCitation = ref(null)
const mobileEvidence = ref(false)
let sequence = 0
let citationTrigger = null
const compactLayout = window.matchMedia('(max-width: 1050px)')

const EXAMPLES = [
  'HNSW 与 IVFFlat 的核心差别在哪里？',
  '混合检索里两路分数为什么不能直接相加？',
  '笔记中提到的服务器型号是什么？',
]
const REASON_TEXT = {
  NO_HITS: '检索没有命中任何材料',
  WEAK_EVIDENCE: '检索到的材料证据不足',
  MODEL_INSUFFICIENT: '生成模型未能给出充分依据',
  UNSUPPORTED: '问题超出了材料的支持范围',
  CHANNELS_DOWN: '检索通道暂不可用',
  CONTRADICTORY_EVIDENCE: '材料中存在互相矛盾的说法',
  CHECK_UNAVAILABLE: '答案校验暂时不可用',
}

function toHtml(text) {
  // 引用链接与 Markdown 必须一起经过最后的净化。
  const linked = String(text || '').replace(/\[\s*(E\d+)\s*\]/g, '<a class="cite-link" href="#cite-$1">[$1]</a>')
  return DOMPurify.sanitize(marked.parse(linked), { USE_PROFILES: { html: true } })
}

function onScroll() {
  const el = scroller.value
  if (el) follow.value = el.scrollHeight - el.scrollTop - el.clientHeight < 100
}

async function scrollToBottom(force = false) {
  if (force) follow.value = true
  await nextTick()
  if (follow.value && scroller.value) scroller.value.scrollTop = scroller.value.scrollHeight
}

function selectSource(turn, citation, trigger = null) {
  sourceTurn.value = turn
  activeCitation.value = citation
  if (trigger && compactLayout.matches) {
    citationTrigger = trigger
    mobileEvidence.value = true
    nextTick(() => evidenceClose.value?.focus())
  }
}
function closeEvidence() {
  if (!mobileEvidence.value) return
  mobileEvidence.value = false
  nextTick(() => citationTrigger?.focus())
}
function keepEvidenceFocus(event) {
  if (!mobileEvidence.value) return
  const controls = [...evidencePanel.value.querySelectorAll('button:not([disabled])')]
  const first = controls[0]
  const last = controls[controls.length - 1]
  if (event.shiftKey && document.activeElement === first) {
    event.preventDefault()
    last?.focus()
  } else if (!event.shiftKey && document.activeElement === last) {
    event.preventDefault()
    first?.focus()
  }
}
function onLayoutChange(event) {
  if (!event.matches) closeEvidence()
}
onMounted(() => compactLayout.addEventListener('change', onLayoutChange))
onUnmounted(() => compactLayout.removeEventListener('change', onLayoutChange))
function onAnswerClick(event, turn) {
  const link = event.target.closest('a[href^="#cite-"]')
  if (!link) return
  event.preventDefault()
  const citation = turn.citations.find(c => c.label === link.getAttribute('href').slice(6))
  if (citation) selectSource(turn, citation, link)
  else ElMessage.warning('没有找到这个引用的原文')
}

function pageText(citation) {
  if (!citation?.pageStart) return '无页码'
  return citation.pageEnd && citation.pageEnd !== citation.pageStart
    ? '第 ' + citation.pageStart + '–' + citation.pageEnd + ' 页'
    : '第 ' + citation.pageStart + ' 页'
}

const sourceCount = computed(() => sourceTurn.value?.citations.length || 0)

async function ask(text) {
  const content = (text ?? question.value).trim()
  if (!content || content.length > 500 || loading.value) return
  const turn = reactive({ id: ++sequence, question: content, status: 'STREAMING' })
  turns.value.push(turn)
  question.value = ''
  scrollToBottom(true)
  await runTurn(turn)
}

async function runTurn(turn) {
  if (loading.value) return
  loading.value = true
  if (sourceTurn.value === turn) {
    sourceTurn.value = null
    activeCitation.value = null
    mobileEvidence.value = false
  }
  Object.assign(turn, {
    status: 'STREAMING', raw: '', text: '', html: '', citations: [],
    reason: null, reconnecting: false, retryable: true, meta: null,
  })
  try {
    const result = await api.askStream(turn.question, {
      onDelta(piece) {
        turn.raw += piece
        scrollToBottom()
      },
      onReconnecting() { turn.reconnecting = true },
      onFinal(final) {
        Object.assign(turn, {
          status: final.status,
          text: final.answer,
          html: final.status === 'ANSWERED' ? toHtml(final.answer) : '',
          reason: final.reason,
          citations: final.citations || [],
          meta: {
            tokens: final.promptTokens + final.completionTokens,
            retrieval: final.retrievalMillis,
            answer: final.answerMillis,
          },
        })
        if (turn.status === 'ANSWERED' && turn.citations.length && (!sourceTurn.value || !mobileEvidence.value)) {
          selectSource(turn, turn.citations[0])
        }
      },
    })
    if (!result) throw new Error('连接中断，未收到定稿')
  } catch (e) {
    Object.assign(turn, {
      status: 'FAILED', text: e.message, retryable: e.retryable !== false,
      html: '', citations: [],
    })
  } finally {
    loading.value = false
    scrollToBottom()
  }
}

function newConversation() {
  if (loading.value) return
  turns.value = []
  question.value = ''
  sourceTurn.value = null
  activeCitation.value = null
  mobileEvidence.value = false
  nextTick(() => composer.value?.focus())
}

function handleEnter(event) {
  if (event.isComposing || event.shiftKey || event.keyCode === 229) return
  event.preventDefault()
  ask()
}

async function copy(text) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
  } catch {
    ElMessage.warning('无法自动复制，请选中文字后复制')
  }
}
</script>

<template>
  <div class="chat-workspace" @keydown.esc="closeEvidence">
    <section class="chat-main" aria-label="问答记录" :inert="mobileEvidence">
      <div class="chat-header">
        <div>
          <span class="chat-heading">当前问答</span>
          <span class="chat-count">{{ turns.length }} 个问题</span>
        </div>
        <button class="btn small" :disabled="loading" @click="newConversation"><span class="plus" aria-hidden="true">＋</span> 新建问答</button>
      </div>
      <div ref="scroller" class="chat-scroll" @scroll.passive="onScroll">
        <div v-if="!turns.length" class="welcome">
          <span class="welcome-mark" aria-hidden="true"><svg viewBox="0 0 48 48" width="40" height="40" fill="none"><path d="M11 8h20l7 7v25H11z" stroke="currentColor" stroke-width="2.2" stroke-linejoin="round"/><path d="M30 8v8h8M17 21h15M17 27h11" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><circle cx="33" cy="34" r="6" fill="#e4f1ec" stroke="currentColor" stroke-width="2"/><path d="m30 34 2 2 4-4" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg></span>
          <h1>从你的文档中<br class="welcome-break"> 找到有依据的答案。</h1>
          <p>直接询问知识库中的资料。每个引用都可以打开原文，证据不足时系统会明确拒答。</p>
          <div class="example-list">
            <div class="example-label">试试这些示例问题</div>
            <button v-for="example in EXAMPLES" :key="example" class="example" @click="ask(example)">
              <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><circle cx="10" cy="10" r="6"/><path d="m15 15 5 5"/></svg>
              <span>{{ example }}</span><span aria-hidden="true" class="example-arrow">↗</span>
            </button>
          </div>
          <RouterLink class="welcome-link" to="/documents">还没有资料？前往文档管理 →</RouterLink>
        </div>
        <div v-else class="conversation">
          <article v-for="turn in turns" :key="turn.id" class="turn">
            <div class="question-row">
              <span class="question-label">你</span>
              <div class="question-bubble">{{ turn.question }}</div>
            </div>
            <div class="answer-head">
              <span class="assistant-mark" aria-hidden="true">a</span>
              <strong>amo-RAG</strong>
              <span v-if="turn.status === 'STREAMING' && turn.reconnecting" class="status-tag status-tag--reconnect">重连中…</span>
              <span v-else-if="turn.status === 'STREAMING'" class="status-tag status-tag--pending">{{ turn.raw ? '候选答案 · 待校验' : '正在处理' }}</span>
              <span v-else-if="turn.status === 'ANSWERED'" class="status-tag status-tag--ok">有依据</span>
              <span v-else-if="turn.status === 'REFUSED'" class="status-tag status-tag--refuse">已拒答</span>
              <span v-else class="status-tag status-tag--fail">服务异常</span>
            </div>
            <div class="answer-body">
              <template v-if="turn.status === 'STREAMING'">
                <p class="stream-note" role="status">{{ turn.reconnecting ? '连接恢复中，尝试继续原任务。' : '正在检索、生成并核验引用，请稍候。' }}</p>
                <p v-if="turn.raw" class="candidate">{{ turn.raw }}<span class="cursor" aria-hidden="true">▍</span></p>
              </template>
              <template v-else-if="turn.status === 'ANSWERED'">
                <div class="answer" v-html="turn.html" @click="onAnswerClick($event, turn)" />
                <div v-if="turn.citations.length" class="citation-list">
                  <p class="small-label">引用来源 · {{ turn.citations.length }} 条</p>
                  <button v-for="citation in turn.citations" :key="citation.label + citation.chunkId" class="cite-chip" :class="{ selected: sourceTurn === turn && activeCitation === citation }" @click="selectSource(turn, citation, $event.currentTarget)">
                    <span class="citation-number">{{ citation.label }}</span><span>{{ citation.documentTitle }}</span><span aria-hidden="true">↗</span>
                  </button>
                </div>
              </template>
              <div v-else class="settled-message" :class="{ failure: turn.status === 'FAILED' }" role="status">
                <strong>{{ turn.status === 'REFUSED' ? (REASON_TEXT[turn.reason] || '材料不足，无法作答') : '未能生成定稿' }}</strong>
                <p>{{ turn.text }}</p>
                <button v-if="turn.status === 'FAILED' && turn.retryable" class="btn small" :disabled="loading" @click="runTurn(turn)">↻ 重试此问题</button>
              </div>
              <div v-if="turn.meta" class="answer-foot">
                <span v-if="turn.meta">生成 {{ turn.meta.tokens }} token · 检索 {{ turn.meta.retrieval }} ms · 回答 {{ turn.meta.answer }} ms</span>
                <button v-if="turn.status === 'ANSWERED'" class="btn small ghost" @click="copy(turn.text)">复制答案</button>
              </div>
            </div>
          </article>
        </div>
      </div>
      <div class="composer-area">
        <button v-if="!follow && turns.length" class="btn small jump" @click="scrollToBottom(true)">↓ 回到最新</button>
        <form class="composer" @submit.prevent="ask()">
          <textarea ref="composer" v-model="question" aria-label="输入问题" placeholder="输入你想了解的问题…" maxlength="500" rows="2" @keydown.enter="handleEnter" />
          <div class="composer-bottom">
            <span class="composer-hint">Enter 发送 · Shift+Enter 换行</span>
            <span class="counter">{{ question.length }}/500</span>
            <button class="btn primary composer__send" type="submit" :disabled="loading || !question.trim()">
              {{ loading ? '处理中' : '发送' }} <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m5 12 7-7 7 7M12 5v15" stroke-linecap="round" stroke-linejoin="round"/></svg>
            </button>
          </div>
        </form>
        <p class="composer-note">基于已向量化的材料回答 · 点击引用核对原文</p>
      </div>
    </section>

    <button v-if="mobileEvidence" class="evidence-backdrop" aria-label="关闭引用面板" @click="closeEvidence" />
    <aside ref="evidencePanel" class="evidence-panel" :class="{ 'evidence-open': mobileEvidence }" :role="mobileEvidence ? 'dialog' : undefined" :aria-modal="mobileEvidence || undefined" aria-label="引用原文" @keydown.tab="keepEvidenceFocus">
      <header class="evidence-head">
        <div><h2>引用原文</h2><p v-if="sourceCount">{{ sourceCount }} 条引用 · 逐条核对</p><p v-else>答案的证据来源</p></div>
        <button ref="evidenceClose" class="icon-btn evidence-close" aria-label="关闭引用原文" @click="closeEvidence">✕</button>
      </header>
      <div v-if="activeCitation" class="evidence-content">
        <p class="small-label">对应问题</p><p class="source-question">{{ sourceTurn.question }}</p>
        <div class="source-tabs" aria-label="选择引用">
          <button v-for="citation in sourceTurn.citations" :key="citation.label" :class="{ chosen: activeCitation === citation }" :aria-pressed="activeCitation === citation" @click="selectSource(sourceTurn, citation)">{{ citation.label }}</button>
        </div>
        <div class="source-title"><span class="citation-number">{{ activeCitation.label }}</span><h3>{{ activeCitation.documentTitle }}</h3></div>
        <dl class="source-details">
          <div><dt>章节</dt><dd>{{ activeCitation.sectionPath || '无章节' }}</dd></div>
          <div><dt>位置</dt><dd>{{ pageText(activeCitation) }}</dd></div>
          <div><dt>字符区间</dt><dd>{{ activeCitation.charStart }}–{{ activeCitation.charEnd }}</dd></div>
        </dl>
        <div class="quote-head"><span>证据片段</span><button class="btn small ghost" @click="copy(activeCitation.content)">复制原文</button></div>
        <blockquote class="quote-body">{{ activeCitation.content }}</blockquote>
      </div>
      <div v-else class="evidence-empty">
        <svg viewBox="0 0 48 48" width="50" height="50" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><rect x="9" y="7" width="25" height="32" rx="3"/><path d="M15 15h13M15 22h13M15 29h8"/><circle cx="33" cy="33" r="8" fill="#f5f8f7"/><path d="m39 39 5 5"/></svg>
        <strong>等待第一条引用</strong><p>提问后，选择答案中的引用编号，即可在这里阅读原文和出处。</p>
      </div>
    </aside>
  </div>
</template>

<style scoped>
.chat-workspace { height: 100%; display: grid; grid-template-columns: minmax(0, 1fr) minmax(300px, 30%); min-height: 0; background: white; }
.chat-main { min-width: 0; display: flex; flex-direction: column; min-height: 0; position: relative; }
.chat-header { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 16px clamp(18px, 3vw, 36px); border-bottom: 1px solid var(--line); }
.chat-heading { font-size: .95rem; font-weight: 650; }
.chat-count { color: var(--muted); font-size: .78rem; margin-left: 13px; }
.plus { font-size: 1.1rem; }
.chat-scroll { flex: 1; min-height: 0; overflow: auto; padding: 24px clamp(20px, 5vw, 72px); display: flex; flex-direction: column; }
.welcome { width: 100%; max-width: 590px; margin: auto; padding: 22px 0 28px; }
.welcome-mark { display: grid; place-items: center; color: var(--accent); background: var(--accent-soft); width: 66px; height: 66px; border-radius: 18px; margin-bottom: 24px; }
.welcome h1 { font-size: clamp(29px, 3.3vw, 45px); line-height: 1.3; letter-spacing: -.045em; font-weight: 650; margin-bottom: 15px; }
.welcome p { color: var(--muted); line-height: 1.8; max-width: 480px; font-size: .95rem; }
.example-list { display: grid; margin: 27px 0 19px; gap: 8px; }
.example-label, .small-label { color: var(--muted); font-size: .79rem; font-weight: 650; margin-bottom: 4px; }
.example { display: flex; align-items: center; text-align: left; gap: 12px; min-height: 47px; background: white; color: var(--ink); border: 1px solid var(--line); border-radius: 8px; padding: 10px 13px; font-size: .9rem; }
.example svg { color: var(--accent); flex-shrink: 0; }
.example span:nth-child(2) { flex: 1; }
.example-arrow { color: #668780; }
.example:hover { background: #f4f9f7; border-color: #aac9bd; }
.welcome-link { color: var(--accent); font-size: .86rem; font-weight: 600; }
.conversation { width: 100%; max-width: 850px; margin: 0 auto; }
.turn { padding: 12px 0 25px; border-bottom: 1px solid var(--line); margin-bottom: 22px; }
.question-row { display: flex; flex-direction: column; align-items: flex-end; margin-bottom: 24px; gap: 6px; }
.question-label { font-size: .77rem; color: var(--muted); }
.question-bubble { padding: 11px 16px; background: #eaf2ef; border-radius: 10px 10px 3px 10px; max-width: 90%; line-height: 1.65; white-space: pre-wrap; overflow-wrap: anywhere; font-weight: 550; }
.answer-head { display: flex; align-items: center; gap: 9px; margin-bottom: 12px; flex-wrap: wrap; }
.answer-head strong { font-size: .92rem; }
.assistant-mark { display: grid; place-items: center; width: 29px; height: 29px; background: var(--accent); color: white; font-family: Georgia,serif; font-size: 23px; border-radius: 7px; }
.answer-body { padding-left: 38px; }
.answer { line-height: 1.85; font-size: .97rem; overflow-wrap: anywhere; overflow: auto; }
.answer :deep(p) { margin: 0 0 12px; }
.answer :deep(h1), .answer :deep(h2), .answer :deep(h3) { margin: 14px 0 9px; line-height: 1.45; font-size: 1.15em; }
.answer :deep(ul), .answer :deep(ol) { padding-left: 1.45em; margin: 10px 0; }
.answer :deep(pre) { padding: 13px; overflow: auto; background: #f1f5f5; border: 1px solid var(--line); border-radius: 6px; }
.answer :deep(code) { font-size: .92em; }
.answer :deep(blockquote) { margin: 8px 0; border-left: 3px solid var(--accent); padding: 5px 12px; background: #f5f8f7; }
.answer :deep(table) { border-collapse: collapse; width: 100%; }
.answer :deep(th), .answer :deep(td) { border: 1px solid var(--line); padding: 8px; text-align: left; }
.answer :deep(a) { color: var(--accent); text-decoration: underline; text-underline-offset: 3px; }
.answer :deep(.cite-link) { font-size: .8em; font-weight: 700; text-decoration: none; color: #88552a; background: #f8eddb; border-radius: 4px; padding: 2px 4px; }
.answer :deep(img) { max-width: 100%; }
.stream-note { color: var(--muted); font-size: .85rem; line-height: 1.6; margin-bottom: 10px; }
.candidate { color: #506771; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.8; }
.cursor { color: var(--accent); animation: pulse 1s ease-in-out infinite alternate; }
@keyframes pulse { to { opacity: .25; } }
.settled-message { padding: 14px; background: #f4f7f7; border: 1px solid var(--line); border-radius: 8px; overflow-wrap: anywhere; }
.settled-message.failure { background: #fff5f3; border-color: #f0d2cd; }
.settled-message p { color: var(--muted); margin-top: 7px; line-height: 1.65; }
.settled-message button { margin-top: 13px; }
.citation-list { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 18px; }
.citation-list .small-label { width: 100%; }
.cite-chip { display: flex; max-width: 100%; align-items: center; gap: 7px; background: #fff; border: 1px solid var(--line); border-radius: 6px; padding: 6px 9px; font-size: .8rem; color: var(--ink); text-align: left; }
.cite-chip span:nth-child(2) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cite-chip.selected, .cite-chip:hover { border-color: #9fbcb3; background: #f1f7f4; }
.citation-number { border-radius: 4px; background: #f6ebda; color: #875426; font-weight: 700; padding: 3px 6px; font-size: .77rem; flex-shrink: 0; }
.answer-foot { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; color: var(--muted); font-size: .76rem; margin-top: 14px; }
.composer-area { position: relative; flex-shrink: 0; padding: 12px clamp(18px, 5vw, 72px) 16px; background: white; }
.composer { width: 100%; max-width: 850px; margin: 0 auto; border: 1px solid #a8c6be; border-radius: 12px; box-shadow: 0 3px 15px #142e3b0d; padding: 13px; }
.composer:focus-within { border-color: var(--accent); box-shadow: 0 0 0 2px #d8ebe4; }
.composer textarea { border: 0; resize: none; width: 100%; padding: 4px 6px; color: var(--ink); background: transparent; line-height: 1.55; outline: none; min-height: 57px; }
.composer-bottom { display: flex; align-items: center; gap: 11px; }
.composer-hint, .counter { color: var(--muted); font-size: .75rem; }
.counter { margin-left: auto; }
.composer-note { text-align: center; font-size: .73rem; color: var(--muted); margin-top: 11px; }
.jump { position: absolute; top: -34px; left: 50%; transform: translateX(-50%); z-index: 1; box-shadow: 0 3px 12px #142e3b14; }
.evidence-panel { background: #f6f8f7; border-left: 1px solid var(--line); display: flex; flex-direction: column; min-height: 0; min-width: 0; }
.evidence-head { border-bottom: 1px solid var(--line); padding: 19px 22px; display: flex; justify-content: space-between; align-items: center; }
.evidence-head h2 { font-size: .98rem; margin-bottom: 4px; }
.evidence-head p { font-size: .77rem; color: var(--muted); }
.evidence-content { padding: 22px; overflow: auto; }
.source-question { font-size: .86rem; line-height: 1.6; overflow-wrap: anywhere; }
.source-tabs { display: flex; flex-wrap: wrap; gap: 7px; margin: 18px 0; }
.source-tabs button { background: white; color: var(--muted); border: 1px solid var(--line); padding: 6px 10px; border-radius: 6px; font-weight: 650; font-size: .8rem; }
.source-tabs button.chosen { background: var(--accent); color: white; border-color: var(--accent); }
.source-title { display: flex; gap: 9px; align-items: flex-start; padding-top: 17px; border-top: 1px solid var(--line); }
.source-title h3 { font-size: .96rem; line-height: 1.5; overflow-wrap: anywhere; }
.source-details { margin: 15px 0; display: grid; gap: 9px; font-size: .8rem; }
.source-details div { display: grid; grid-template-columns: 65px minmax(0, 1fr); gap: 8px; }
.source-details dt { color: var(--muted); }
.source-details dd { margin: 0; overflow-wrap: anywhere; }
.quote-head { display: flex; align-items: center; justify-content: space-between; font-size: .83rem; font-weight: 650; }
.quote-body { margin: 0; border: 1px solid #e1e5df; border-left: 3px solid #b98b53; border-radius: 5px; background: white; padding: 15px; white-space: pre-wrap; overflow-wrap: anywhere; font-size: .88rem; line-height: 1.8; color: #334953; }
.evidence-empty { margin: auto; padding: 25px; max-width: 300px; text-align: center; color: var(--muted); display: grid; justify-items: center; gap: 12px; line-height: 1.7; }
.evidence-empty svg { color: #769991; }
.evidence-empty strong { color: var(--ink); font-size: .94rem; }
.evidence-empty p { font-size: .83rem; }
.evidence-close, .evidence-backdrop { display: none; }
@media (max-width: 1050px) {
  .chat-workspace { grid-template-columns: minmax(0, 1fr); }
  .evidence-panel { display: none; position: fixed; top: 0; right: 0; bottom: 0; width: min(440px, 94vw); z-index: 40; box-shadow: -8px 0 40px #142e3b20; }
  .evidence-panel.evidence-open { display: flex; }
  .evidence-close { display: grid; }
  .evidence-backdrop { display: block; position: fixed; inset: 0; border: 0; background: #142e3b77; z-index: 39; }
}
@media (max-width: 570px) {
  .chat-header { padding: 12px 15px; }
  .chat-scroll { padding: 12px 16px; }
  .welcome { padding: 14px 0; }
  .welcome-mark { width: 50px; height: 50px; margin-bottom: 15px; }
  .welcome-mark svg { width: 32px; height: 32px; }
  .welcome h1 { font-size: 29px; }
  .welcome-break { display: none; }
  .example-list { margin-top: 18px; }
  .answer-body { padding-left: 0; }
  .composer-area { padding: 10px 12px 12px; }
  .composer-hint { display: none; }
  .chat-count { margin-left: 7px; }
  .composer-note { font-size: .7rem; }
}
</style>
