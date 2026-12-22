<script setup>
import { useRouter } from 'vue-router'
import { getToken } from '../api'

const router = useRouter()
function enterApp() {
  router.push(getToken() ? '/chat' : { name: 'login', query: { redirect: '/chat' } })
}
const features = [
  { title: '建立你的知识库', desc: '上传 PDF、DOCX、Markdown 和 TXT，自动解析并切片，手动触发向量化。', icon: 'M5 3h10l4 4v14H5zM14 3v5h5M8 12h8M8 16h6' },
  { title: '检索与核验', desc: '将关键词和向量检索融合排序，生成答案后检查声明的引用和证据是否匹配。', icon: 'M3 11l4 4 7-8M15 15l5 5M9 3a7 7 0 1 0 8 10' },
  { title: '查看原文依据', desc: '点击答案中的引用编号，查看相应的文档、章节、页码与完整证据片段。', icon: 'M4 5h16v14H4zM9 5v14M12 9h5M12 13h5' },
]
</script>

<template>
  <div class="home">
    <header class="home-nav">
      <RouterLink to="/" class="home-brand" aria-label="amo-RAG 首页"><span class="brand-icon" aria-hidden="true"><svg viewBox="0 0 32 32" width="26" height="26" fill="none"><path d="M7 9l9-5 9 5-9 5-9-5Z" fill="currentColor"/><path d="m7 16 9 5 9-5M7 23l9 5 9-5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/></svg></span><strong>amo-RAG</strong></RouterLink>
      <button class="btn primary" @click="enterApp">进入工作台 <span aria-hidden="true">→</span></button>
    </header>

    <main>
      <section class="hero">
        <div class="hero-copy">
          <div class="hero-label"><span></span> 可追溯的文档知识问答</div>
          <h1>让资料<br>成为<span>可信答案。</span></h1>
          <p>把散落的文档汇集到自己的知识库，直接提问并获得带有出处的答案。阅读、检索与核对证据，都在一个工作台。</p>
          <button class="btn primary hero-cta" @click="enterApp">开始使用 <span aria-hidden="true">↗</span></button>
          <div class="formats">支持 <span>PDF</span><span>DOCX</span><span>MD</span><span>TXT</span></div>
        </div>
        <div class="product-preview" aria-label="问答工作台界面示意">
          <div class="preview-top"><span class="preview-brand"><i></i> amo-RAG · 知识问答</span><span>界面示意</span></div>
          <div class="preview-body">
            <div class="preview-chat">
              <span class="preview-user">你</span>
              <div class="demo-question">HNSW 与 IVFFlat 的核心差别在哪里？</div>
              <div class="preview-assistant"><span class="assistant-logo">a</span><strong>amo-RAG</strong><span class="status-tag status-tag--ok">有依据</span></div>
              <div class="demo-answer">核心差别在于是否需要训练：HNSW 使用图结构组织向量，可以直接插入，而 IVFFlat 需要提前聚类。<span class="demo-cite">E1</span></div>
              <div class="demo-label">引用来源</div>
              <div class="demo-chip"><b>E1</b> RAG 检索链路设计笔记 <span>↗</span></div>
              <div class="demo-input">输入问题… <span>↑</span></div>
            </div>
            <div class="preview-source">
              <h2>引用原文</h2><small>示例证据</small>
              <div class="demo-source-tab">E1</div>
              <strong>RAG 检索链路设计笔记</strong>
              <p>章节 · 2.1 索引选型</p>
              <blockquote>HNSW 与 IVFFlat 的核心差别在于是否需要训练。IVFFlat 需要先用已有数据聚类出若干中心点…</blockquote>
              <span class="source-caption">原文片段 · 引用定位</span>
            </div>
          </div>
        </div>
      </section>
      <section class="features">
        <div class="features-head"><h2>从文档到证据</h2><p>把知识库、问答和来源核查串联在一起。</p></div>
        <div class="feature-grid">
          <article v-for="feature in features" :key="feature.title" class="feature">
            <svg viewBox="0 0 24 24" width="26" height="26" fill="none" stroke="currentColor" stroke-width="1.55" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="feature.icon"/></svg>
            <div><h3>{{ feature.title }}</h3><p>{{ feature.desc }}</p></div>
          </article>
        </div>
      </section>
    </main>
    <footer><span>amo-RAG · 文档知识问答</span><button class="btn ghost small" @click="enterApp">进入工作台 →</button></footer>
  </div>
</template>

<style scoped>
.home { min-height: 100vh; max-width: 1600px; margin: 0 auto; background: #f5f8f7; }
.home-nav { max-width: 1320px; padding: 24px clamp(20px,5vw,64px); margin: auto; display: flex; align-items: center; justify-content: space-between; gap: 12px; border-bottom: 1px solid var(--line); }
.home-brand { display: flex; gap: 11px; align-items: center; font-size: 1.25rem; letter-spacing: -.04em; color: var(--nav); }
.brand-icon { display: grid; place-items: center; width: 40px; height: 40px; background: var(--nav); color: #c6f0dc; border-radius: 9px; }
.hero { display: grid; grid-template-columns: minmax(260px,.85fr) minmax(0,1.15fr); gap: clamp(30px,5vw,70px); align-items: center; max-width: 1320px; padding: clamp(46px,7vw,98px) clamp(20px,5vw,64px); margin: 0 auto; }
.hero-label { display: flex; gap: 8px; align-items: center; font-size: .84rem; color: var(--accent); font-weight: 650; margin-bottom: 24px; }
.hero-label span { width: 8px; height: 8px; border-radius: 50%; background: var(--accent); }
.hero h1 { color: var(--nav); font-size: clamp(39px, 4.4vw, 64px); line-height: 1.22; font-weight: 700; letter-spacing: -.06em; }
.hero h1 span { color: var(--accent); }
.hero-copy > p { margin: 25px 0; color: var(--muted); line-height: 1.9; max-width: 460px; font-size: 1.02rem; }
.hero-cta { padding: 13px 24px; min-height: 48px; font-size: .96rem; }
.formats { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; margin-top: 26px; color: var(--muted); font-size: .8rem; }
.formats span { border: 1px solid #d4e1de; background: #fff; border-radius: 5px; padding: 4px 8px; color: #48665f; font-weight: 600; font-size: .75rem; }
.product-preview { border: 1px solid #b9cfca; border-radius: 15px; background: white; box-shadow: 0 18px 40px #19382e13; overflow: hidden; }
.preview-top { display: flex; justify-content: space-between; align-items: center; border-bottom: 1px solid #cbdad9; padding: 16px; gap: 15px; font-size: .74rem; color: #c4d5d8; background: var(--nav); }
.preview-brand { color: #f1f7f6; font-weight: 650; display: flex; align-items: center; gap: 7px; }
.preview-brand i { width: 8px; height: 8px; background: #96cdbd; border-radius: 50%; }
.preview-body { display: grid; grid-template-columns: minmax(0,1.35fr) minmax(0,1fr); min-height: 355px; }
.preview-chat { display: flex; flex-direction: column; align-items: flex-start; gap: 12px; padding: 20px 16px; min-width: 0; }
.preview-user { align-self: flex-end; font-size: .7rem; color: var(--muted); }
.demo-question { background: #eaf2ef; border-radius: 7px 7px 2px 7px; align-self: flex-end; padding: 10px 12px; font-size: .85rem; line-height: 1.6; }
.preview-assistant { display: flex; align-items: center; gap: 6px; font-size: .72rem; flex-wrap: wrap; margin-top: 7px; }
.preview-assistant .status-tag { font-size: .66rem; }
.assistant-logo { display: grid; place-items: center; width: 24px; height: 24px; background: var(--accent); color: white; border-radius: 5px; font-family: Georgia,serif; font-size: 19px; }
.demo-answer { font-size: .85rem; line-height: 1.8; }
.demo-cite { margin-left: 3px; background: #f6ead9; border-radius: 3px; padding: 1px 4px; color: #845329; font-size: .7rem; font-weight: 700; }
.demo-label { color: var(--muted); font-size: .72rem; margin-top: 3px; }
.demo-chip { display: flex; gap: 7px; align-items: center; border: 1px solid #d4e3df; border-radius: 6px; padding: 6px; font-size: .73rem; }
.demo-chip b { background: #f6ebda; color: #8b5b2c; padding: 3px 4px; border-radius: 3px; }
.demo-input { margin-top: auto; border: 1px solid #b1cbc2; border-radius: 8px; padding: 11px; color: var(--muted); font-size: .75rem; align-self: stretch; display: flex; justify-content: space-between; align-items: center; }
.demo-input span { display: grid; place-items: center; width: 24px; height: 24px; border-radius: 5px; background: var(--accent); color: white; font-size: 1rem; }
.preview-source { background: #f6f8f7; border-left: 1px solid var(--line); padding: 20px 16px; min-width: 0; }
.preview-source h2 { font-size: .92rem; }
.preview-source small, .preview-source p { color: var(--muted); font-size: .74rem; margin-top: 7px; }
.preview-source small { display: block; }
.demo-source-tab { background: var(--accent); color: white; font-weight: 650; font-size: .7rem; display: inline-block; padding: 5px 9px; border-radius: 5px; margin: 22px 0 12px; }
.preview-source strong { display: block; font-size: .87rem; }
.preview-source blockquote { font-size: .81rem; line-height: 1.8; margin: 17px 0; padding: 12px; background: white; border-left: 3px solid #b98b53; }
.source-caption { color: var(--muted); font-size: .7rem; }
.features { max-width: 1320px; margin: auto; padding: 0 clamp(20px,5vw,64px) 58px; }
.features-head { padding: 27px 0 24px; border-top: 1px solid #ceddd8; }
.features-head h2 { font-size: 1.6rem; letter-spacing: -.035em; margin-bottom: 7px; }
.features-head p { color: var(--muted); font-size: .9rem; }
.feature-grid { display: grid; grid-template-columns: repeat(3,1fr); gap: 24px; }
.feature { display: flex; gap: 12px; align-items: flex-start; border-left: 2px solid #cdded8; padding-left: 16px; }
.feature svg { color: var(--accent); flex: none; }
.feature h3 { font-size: 1rem; margin-bottom: 8px; }
.feature p { font-size: .86rem; color: var(--muted); line-height: 1.75; }
footer { border-top: 1px solid var(--line); max-width: 1320px; margin: auto; padding: 18px clamp(20px,5vw,64px); display: flex; align-items: center; justify-content: space-between; font-size: .82rem; color: var(--muted); }
@media (max-width: 900px) { .hero { grid-template-columns: 1fr; } .hero-copy > p { max-width: 620px; } .product-preview { max-width: 660px; } .feature-grid { grid-template-columns: 1fr; gap: 22px; } }
@media (max-width: 500px) { .hero { padding-top: 34px; padding-bottom: 36px; } .hero h1 { font-size: 42px; } .preview-body { grid-template-columns: 1fr; } .preview-source { border-left: 0; border-top: 1px solid var(--line); } .preview-chat { min-height: 300px; } .home-nav { padding: 16px; } }
</style>
