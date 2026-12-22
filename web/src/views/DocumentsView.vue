<script setup>
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus/es/components/message/index.mjs'
import { ElMessageBox } from 'element-plus/es/components/message-box/index.mjs'
import { api } from '../api'

const route = useRoute()
const router = useRouter()
const STATUS = {
  UPLOADED: { text: '等待切片', tone: 'pending' },
  PARSING: { text: '解析中', tone: 'pending' },
  CHUNKED: { text: '待向量化', tone: 'pending' },
  READY: { text: '可检索', tone: 'ok' },
  FAILED: { text: '处理失败', tone: 'fail' },
}
const documents = ref([])
const total = ref(0)
const loading = ref(false)
const uploading = ref(false)
const error = ref('')
const busy = reactive(new Map())
const fileInput = ref(null)
const dragging = ref(false)
const requestedPage = Number(route.query.page)
const page = ref(Number.isSafeInteger(requestedPage) && requestedPage > 0 && requestedPage <= 2147483647 ? requestedPage : 1)
const size = ref([20, 50, 100].includes(Number(route.query.size)) ? Number(route.query.size) : 20)
const statusFilter = ref(typeof route.query.status === 'string' && Object.hasOwn(STATUS, route.query.status) ? route.query.status : '')
let requestId = 0
let pendingRequests = 0
let pollTimer
let mounted = true

const pageCount = computed(() => Math.max(1, Math.ceil(total.value / size.value)))
const stats = computed(() => ({
  ready: documents.value.filter(d => d.status === 'READY').length,
  pending: documents.value.filter(d => ['UPLOADED', 'PARSING', 'CHUNKED'].includes(d.status)).length,
  failed: documents.value.filter(d => d.status === 'FAILED').length,
}))
const isProcessing = row => ['UPLOADED', 'PARSING'].includes(row.status)
const statusOf = status => STATUS[status] || { text: status, tone: 'refuse' }

function humanSize(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / 1024 / 1024).toFixed(2) + ' MB'
}
const humanTime = value => value ? String(value).replace('T', ' ').slice(0, 16) : '—'
const extension = name => name?.split('.').pop()?.toUpperCase() || 'FILE'

function syncQuery() {
  router.replace({ query: { ...route.query, page: page.value, size: size.value, status: statusFilter.value || undefined } })
}

async function refresh(background = false) {
  if (background && pendingRequests) return
  const id = ++requestId
  pendingRequests++
  if (!background) {
    loading.value = true
    error.value = ''
  }
  try {
    const data = await api.listDocuments({ page: page.value, size: size.value, status: statusFilter.value || undefined })
    if (!mounted || id !== requestId) return
    total.value = data.total ?? data.items.length
    if (page.value > pageCount.value) {
      page.value = pageCount.value
      syncQuery()
      await refresh()
      return
    }
    documents.value = data.items || []
    error.value = ''
  } catch (e) {
    if (mounted && requestId === id) error.value = e.message
  } finally {
    pendingRequests--
    if (requestId === id) loading.value = false
  }
}

function changePage(value) {
  page.value = value
  syncQuery()
  refresh()
}
function changeFilter(event) {
  statusFilter.value = event.target.value
  changePage(1)
}
function changeSize(event) {
  size.value = Number(event.target.value)
  changePage(1)
}

async function upload(file) {
  if (!file || uploading.value) return
  if (!/\.(pdf|docx|md|markdown|txt)$/i.test(file.name)) {
    ElMessage.warning('请选择 PDF、DOCX、MD、Markdown 或 TXT 文件')
    return
  }
  if (file.size > 50 * 1024 * 1024 || !file.size) {
    ElMessage.warning('请选择不超过 50 MB 的非空文件')
    return
  }
  uploading.value = true
  try {
    await api.upload(file)
    ElMessage.success('上传成功，等待解析与切片')
    if (mounted) {
      page.value = 1
      statusFilter.value = ''
      syncQuery()
      await refresh()
    }
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    uploading.value = false
  }
}

function pickFile(event) {
  const file = event.target.files[0]
  event.target.value = ''
  upload(file)
}
function dropFile(event) {
  dragging.value = false
  if (event.dataTransfer.files.length > 1) {
    ElMessage.warning('请一次上传一份文档')
    return
  }
  upload(event.dataTransfer.files[0])
}

async function operate(row, action) {
  if (busy.has(row.id) || isProcessing(row)) return
  busy.set(row.id, action)
  try {
    const result = await api[action](row.id)
    ElMessage.success(action === 'ingest'
      ? '已重新切片：' + result.chunkCount + ' 片'
      : '向量化完成：' + result.chunkCount + ' 条，消耗 ' + result.totalTokens + ' token')
  } catch (e) {
    if (action === 'vectorize') ElMessageBox.alert(e.message, '向量化失败', { confirmButtonText: '知道了' }).catch(() => {})
    else ElMessage.error(e.message)
  } finally {
    if (mounted) await refresh()
    busy.delete(row.id)
  }
}

watch(() => documents.value.some(isProcessing), pending => {
  clearInterval(pollTimer)
  if (pending) pollTimer = setInterval(() => {
    if (!document.hidden) refresh(true)
  }, 3000)
})
onMounted(() => refresh())
onUnmounted(() => {
  mounted = false
  clearInterval(pollTimer)
})
</script>

<template>
  <div class="page">
    <header class="page-head">
      <div><h1>知识库文档</h1><p>上传你的资料，完成切片和向量化后即可用于知识问答。</p></div>
      <RouterLink class="btn" to="/chat">前往问答 ↗</RouterLink>
    </header>
    <section class="panel upload-panel">
      <div class="upload-info">
        <span class="upload-icon" aria-hidden="true"><svg viewBox="0 0 32 32" width="30" height="30" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><path d="M16 22V5m-6 6 6-6 6 6M5 21v6h22v-6"/></svg></span>
        <div><h2>添加文档</h2><p>PDF / DOCX / Markdown / TXT · 单份最大 50 MB</p></div>
      </div>
      <div class="drop-zone" :class="{ dragging }" @dragover.prevent="dragging = true" @dragleave.prevent="dragging = false" @drop.prevent="dropFile">
        <input ref="fileInput" type="file" accept=".pdf,.docx,.md,.markdown,.txt" class="sr-only" tabindex="-1" @change="pickFile">
        <button class="btn primary" :disabled="uploading" @click="fileInput.click()">{{ uploading ? '上传中…' : '选择文件' }}</button>
        <span>{{ uploading ? '正在上传文档，请稍候' : '或将文件拖到此处' }}</span>
      </div>
      <div class="pipeline" aria-label="文档处理流程">
        <span><b>1</b> 上传</span><i></i><span><b>2</b> 自动解析与切片</span><i></i><span><b>3</b> 手动向量化</span><i></i><span><b>4</b> 可检索</span>
        <small>向量化按 token 计费，由你手动开始。</small>
      </div>
    </section>
    <section class="inventory panel">
      <div class="inventory-head">
        <div><h2>文档清单</h2><p>筛选结果共 <strong>{{ total }}</strong> 份 · 当前页 {{ documents.length }} 份</p></div>
        <div class="toolbar">
          <label class="sr-only" for="status-filter">筛选状态</label>
          <select id="status-filter" :value="statusFilter" @change="changeFilter">
            <option value="">全部状态</option>
            <option v-for="(status, key) in STATUS" :key="key" :value="key">{{ status.text }}</option>
          </select>
          <button class="btn small" :disabled="loading" @click="refresh()">↻ 刷新</button>
        </div>
      </div>
      <div class="summary-strip">
        <span class="summary-caption">当前页状态</span>
        <span><i class="ready-dot"></i> 可检索 <b>{{ stats.ready }}</b></span>
        <span><i class="pending-dot"></i> 待处理 <b>{{ stats.pending }}</b></span>
        <span><i class="failed-dot"></i> 失败 <b>{{ stats.failed }}</b></span>
      </div>
      <div v-if="error" class="error-bar list-error" role="alert">{{ error }}<button class="btn small" @click="refresh()">重试</button></div>
      <div class="table-scroll" :aria-busy="loading">
        <table>
          <thead><tr><th>文件名称</th><th>大小</th><th>状态</th><th>上传时间</th><th class="operations">操作</th></tr></thead>
          <tbody>
            <tr v-for="row in documents" :key="row.id">
              <td><div class="file-name"><span class="file-type">{{ extension(row.originalName) }}</span><strong :title="row.originalName">{{ row.originalName }}</strong></div></td>
              <td class="muted" data-label="大小">{{ humanSize(row.fileSize) }}</td>
              <td data-label="状态"><span class="status-tag" :class="'status-tag--' + statusOf(row.status).tone">{{ statusOf(row.status).text }}</span></td>
              <td class="muted time" data-label="上传时间">{{ humanTime(row.createdAt) }}</td>
              <td class="operations">
                <span v-if="isProcessing(row)" class="muted">自动处理中</span>
                <div v-else class="row-actions">
                  <button class="btn small ghost" :disabled="loading || busy.has(row.id)" @click="operate(row, 'ingest')">{{ busy.get(row.id) === 'ingest' ? '切片中…' : row.status === 'FAILED' ? '重试切片' : '重新切片' }}</button>
                  <button v-if="row.status === 'CHUNKED' || row.status === 'READY'" class="btn small" :class="{ primary: row.status === 'CHUNKED' }" :disabled="loading || busy.has(row.id)" @click="operate(row, 'vectorize')">{{ busy.get(row.id) === 'vectorize' ? '向量化中…' : row.status === 'READY' ? '重新向量化' : '向量化' }}</button>
                </div>
              </td>
            </tr>
            <tr v-if="!documents.length"><td colspan="5" class="empty">{{ loading ? '正在加载文档…' : statusFilter ? '当前状态没有文档。' : '暂无文档，上传一份资料开始构建知识库。' }}</td></tr>
          </tbody>
        </table>
      </div>
      <div class="pagination">
        <label>每页 <select :value="size" @change="changeSize"><option v-for="n in [20, 50, 100]" :key="n" :value="n">{{ n }}</option></select></label>
        <div><button class="btn small" :disabled="page <= 1 || loading" @click="changePage(page - 1)">← 上一页</button><span>{{ page }} / {{ pageCount }}</span><button class="btn small" :disabled="page >= pageCount || loading" @click="changePage(page + 1)">下一页 →</button></div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.upload-panel { padding: 24px; margin-bottom: 25px; display: grid; grid-template-columns: minmax(0,1fr) minmax(240px,.75fr); gap: 20px 28px; align-items: center; }
.upload-info { display: flex; align-items: center; gap: 15px; }
.upload-icon { width: 58px; height: 58px; border-radius: 12px; display: grid; place-items: center; color: var(--accent); background: var(--accent-soft); flex: none; }
h2 { font-size: 1.12rem; font-weight: 650; }
.upload-info p, .inventory-head p { margin-top: 6px; color: var(--muted); font-size: .84rem; line-height: 1.5; }
.drop-zone { display: flex; justify-content: center; align-items: center; gap: 13px; flex-wrap: wrap; border: 1px dashed #9ebdb7; background: #f5f9f7; border-radius: 8px; min-height: 83px; padding: 14px; color: var(--muted); font-size: .84rem; }
.drop-zone.dragging { background: #e5f2ed; border-color: var(--accent); }
.pipeline { grid-column: 1 / -1; display: flex; align-items: center; flex-wrap: wrap; gap: 9px; padding-top: 18px; border-top: 1px solid var(--line); font-size: .82rem; }
.pipeline span { display: flex; align-items: center; gap: 6px; white-space: nowrap; }
.pipeline b { background: #eff4f3; color: var(--accent); display: grid; place-items: center; font-size: .75rem; width: 22px; height: 22px; border-radius: 50%; }
.pipeline i { width: 20px; height: 1px; background: #a7bfb9; }
.pipeline small { margin-left: auto; color: var(--muted); font-size: .76rem; }
.inventory { overflow: hidden; }
.inventory-head { padding: 21px 24px; display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap; }
.toolbar { display: flex; align-items: center; gap: 8px; }
select { appearance: auto; min-height: 35px; border: 1px solid var(--line); border-radius: 6px; background: white; padding: 5px 10px; color: var(--ink); font-size: .84rem; }
.summary-strip { display: flex; gap: 18px; padding: 12px 24px; background: #f7f9f9; border-top: 1px solid var(--line); border-bottom: 1px solid var(--line); font-size: .82rem; flex-wrap: wrap; }
.summary-strip span { display: flex; align-items: center; gap: 6px; }
.summary-caption { color: var(--muted); }
.summary-strip i { width: 8px; height: 8px; border-radius: 50%; }
.ready-dot { background: #2f806d; }.pending-dot { background: #bd8a3b; }.failed-dot { background: #bc5659; }
.list-error { margin: 12px 24px; }
.table-scroll { overflow-x: auto; }
.table-scroll[aria-busy="true"] { opacity: .65; }
table { border-collapse: collapse; width: 100%; min-width: 810px; font-size: .87rem; text-align: left; }
th { background: #fff; color: var(--muted); font-weight: 600; padding: 13px 16px; border-bottom: 1px solid var(--line); white-space: nowrap; }
td { padding: 14px 16px; border-bottom: 1px solid #e8eeee; }
th:first-child, td:first-child { padding-left: 24px; }
th:last-child, td:last-child { padding-right: 24px; }
tbody tr:hover { background: #f9fbfa; }
.file-name { display: flex; align-items: center; gap: 10px; min-width: 150px; }
.file-type { display: grid; place-items: center; background: #edf2f2; color: #56736e; border: 1px solid #dce6e3; border-radius: 6px; padding: 9px 5px; min-width: 45px; font-size: .66rem; font-weight: 750; }
.file-name strong { font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 260px; }
.time { white-space: nowrap; font-variant-numeric: tabular-nums; }
.operations { text-align: right; }
.row-actions { display: flex; align-items: center; justify-content: flex-end; gap: 5px; }
.pagination { padding: 16px 24px; display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; color: var(--muted); font-size: .83rem; }
.pagination label, .pagination div { display: flex; align-items: center; gap: 10px; }
@media (max-width: 1000px) { .pipeline small { width: 100%; margin: 5px 0 0; } }
@media (max-width: 650px) {
  .upload-panel { grid-template-columns: 1fr; padding: 17px; gap: 16px; }
  .inventory-head, .summary-strip, .pagination { padding: 15px; }
  .pipeline { gap: 7px; }
  .pipeline i { width: 9px; }
  .summary-strip { gap: 10px; }
  .table-scroll { overflow-x: visible; }
  table, tbody { display: block; min-width: 0; width: 100%; }
  thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0,0,0,0); }
  tbody tr { display: grid; gap: 9px; grid-template-columns: repeat(2,minmax(0,1fr)); padding: 14px 15px; border-bottom: 1px solid var(--line); }
  tbody td { display: flex; align-items: center; gap: 8px; padding: 0; min-width: 0; border: 0; font-size: .85rem; }
  tbody td:first-child, tbody td.time, tbody td.operations { grid-column: 1 / -1; padding: 0; }
  tbody td[data-label]::before { content: attr(data-label); color: var(--muted); font-size: .74rem; white-space: nowrap; }
  .file-name { width: 100%; }
  .file-name strong { max-width: none; }
  .row-actions { width: 100%; padding-top: 6px; border-top: 1px solid #e8eeee; }
  tbody td.empty { justify-content: center; padding: 20px 0; }
}
</style>
