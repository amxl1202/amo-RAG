/**
 * 与后端打交道的唯一入口。
 *
 * 三件事集中在这里做,否则会散落到每个视图里:
 * 1. 带上 Authorization 头;
 * 2. 把 { code, message, data } 拆成"要么返回 data,要么抛错";
 * 3. 401 时清掉会话并通知外层跳登录页。
 *
 * 令牌放在 localStorage:刷新页面不掉登录态。代价是 XSS 能读到它 ——
 * 所以答案渲染必须过 DOMPurify(见 ChatView),把注入面收敛掉。
 * 换到内存存储可以让 XSS 读不到,但每次刷新都要重新登录,对演示形态不划算。
 */

import { ref } from 'vue'

const TOKEN_KEY = 'amo-rag.token'
const USER_KEY = 'amo-rag.user'
const SIGNED_OUT_KEY = 'amo-rag.signed-out'

/**
 * 当前用户做成 ref(review N13)。
 *
 * 之前 currentUser() 直接读 localStorage —— 不是响应式源,computed 不会因登录/登出重算,
 * 表现是"A 退出、B 登录,顶栏还显示 A"。现在 saveSession/clearSession 同步写这个 ref,
 * 读它的 computed 就自动跟随登录状态。不要用 watch(route) 兜底 —— 那只在路由变化时刷新,
 * 同一页面内切换账号仍然错。
 */
const currentUserRef = ref(readUserFromStorage())

function readUserFromStorage() {
  try {
    return JSON.parse(localStorage.getItem(USER_KEY) || 'null')
  } catch {
    return null
  }
}

export class ApiError extends Error {
  constructor(message, status) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

let sessionExpiredHandler = () => {}

/** 由 main.js 注入:会话失效时该做什么(通常是跳登录页)。 */
export function onSessionExpired(handler) {
  sessionExpiredHandler = handler
}

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}

export function currentUser() {
  return currentUserRef.value
}

export function saveSession(payload) {
  localStorage.removeItem(SIGNED_OUT_KEY)
  localStorage.setItem(TOKEN_KEY, payload.token)
  localStorage.setItem(USER_KEY, JSON.stringify({ username: payload.username, role: payload.role }))
  currentUserRef.value = { username: payload.username, role: payload.role }
}

export function clearSession() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
  currentUserRef.value = null
}

function expireSession() {
  // 主动退出期间，迟到的 401 不应覆盖退出导航。
  if (localStorage.getItem(SIGNED_OUT_KEY)) return
  clearSession()
  sessionExpiredHandler()
}

/**
 * 用 httpOnly cookie 里的刷新令牌换一个新的访问令牌。
 *
 * <p>"同时在飞只允许一个":页面加载时会并发好几个请求,如果每个 401 都去刷新,
 * 就会拿同一枚刷新令牌并发提交 —— 服务端会把它判成重放并吊销整族,用户直接被踢下线。
 * 所以用一个共享的 Promise 把并发收敛成一次。
 */
let refreshing = null

export async function tryRefresh() {
  if (localStorage.getItem(SIGNED_OUT_KEY)) return null
  if (!refreshing) {
    refreshing = fetch('/api/auth/refresh', { method: 'POST', credentials: 'same-origin' })
            .then((response) => (response.ok ? response.json() : null))
            .then((payload) => {
              if (payload && payload.code === 0 && !localStorage.getItem(SIGNED_OUT_KEY)) {
                saveSession(payload.data)
                return payload.data
              }
              return null
            })
            .catch(() => null)
            .finally(() => {
              refreshing = null
            })
  }
  return refreshing
}

async function logout() {
  // 服务端注销失败时 cookie 可能仍有效，显式退出后必须阻止静默刷新，直到重新登录。
  localStorage.setItem(SIGNED_OUT_KEY, '1')
  clearSession()
  // 等已发出的刷新完成，再注销新的 cookie，避免轮换与注销竞争。
  // 刷新本身失败不应中断注销：否则服务端会话不会被吊销。
  await refreshing?.catch(() => {})
  const result = await request('/api/auth/logout', { method: 'POST' })
  if (result?.loggedOut !== true) throw new ApiError('服务器未确认注销会话', 0)
  return result
}

async function request(path, { method = 'GET', body, form } = {}) {
  const headers = {}
  if (!form) {
    headers['Content-Type'] = 'application/json'
  }
  const token = getToken()
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }

  const send = () => fetch(path, {
    method,
    headers,
    body: form ? body : body === undefined ? undefined : JSON.stringify(body),
  })

  let response
  try {
    response = await send()
  } catch (e) {
    // 网络层失败时 fetch 抛的是 TypeError,文案是 "Failed to fetch",对用户没有信息量
    throw new ApiError('无法连接服务,请确认后端已启动', 0)
  }

  const isAuthPath = path.startsWith('/api/auth')
  if (response.status === 401 && !isAuthPath) {
    // 访问令牌 30 分钟就过期,先用手上的刷新令牌静默换一次,换到了就把原请求重放一遍 ——
    // 用户不该因为"正好在第 31 分钟点了一下"就看见登录页
    const renewed = await tryRefresh()
    if (renewed) {
      headers.Authorization = `Bearer ${renewed.token}`
      response = await send()
    }
    if (response.status === 401) {
      expireSession()
      throw new ApiError('登录已失效,请重新登录', 401)
    }
  }

  const text = await response.text()
  let payload = null
  try {
    payload = text ? JSON.parse(text) : null
  } catch {
    // 非 JSON(例如反代返回的 HTML 错误页),保留原始文本给排查用
    throw new ApiError(text ? text.slice(0, 200) : `请求失败(${response.status})`, response.status)
  }

  if (!response.ok || (payload && payload.code !== 0)) {
    throw new ApiError((payload && payload.message) || `请求失败(${response.status})`, response.status)
  }
  return payload ? payload.data : null
}

/**
 * 流式提问。
 *
 * <h2>为什么不用 EventSource</h2>
 * EventSource 不能带自定义头,而我们的鉴权是 {@code Authorization: Bearer}。
 * 把令牌塞进 URL 会进浏览器历史、Referer 和服务端访问日志 —— 那是拿凭据换便利。
 * 所以用 {@code fetch} + {@code ReadableStream} 自己解析 SSE 帧,头部照常带。
 *
 * <h2>三件必须做对的事</h2>
 * 1. <b>帧以空行结束</b>:一个事件可能跨多个网络包到达,也可能一个包里有两个事件。
 *    把不完整的尾巴留在 buffer 里,是 SSE 解析的全部要点;少做这一步表现为"偶尔丢几个字"。
 * 2. <b>要消费 {@code open} 事件里的 streamId</b>:它是断线重连的唯一钥匙。
 * 3. <b>断线要能续传</b>:带着 {@code lastEventId} 回来取,而不是让用户再等一遍三秒;
 *    访问令牌过期(401)时先静默刷新再重发,不能直接把人踢去登录页。
 *
 * @param {string} question
 * @param {{onDelta?:Function, onFinal?:Function, onReconnecting?:Function}} handlers
 */
export async function askStream(question, { onDelta, onFinal, onReconnecting } = {}) {
  const state = { streamId: null, lastEventId: 0, final: null }

  const dispatch = (eventName, rawData, eventId) => {
    let payload
    try {
      payload = JSON.parse(rawData)
    } catch {
      throw new ApiError('收到不完整的流式事件', 0)
    }
    if (eventId !== null) {
      const id = Number(eventId)
      if (!Number.isSafeInteger(id) || id <= 0) {
        throw new ApiError('收到无效的流式事件编号', 0)
      }
      if (id <= state.lastEventId) return
      state.lastEventId = id
    }
    if (eventName === 'open') {
      state.streamId = payload.streamId || null
    } else if (eventName === 'delta') {
      onDelta?.(payload.text || '')
    } else if (eventName === 'final') {
      state.final = payload
      onFinal?.(payload)
    } else if (eventName === 'error') {
      const error = new ApiError(payload.message || '生成失败', 503)
      error.retryable = Boolean(payload.retryable)
      throw error
    }
  }

  try {
    const response = await fetchStream('/api/qa/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question }),
    })
    await consumeSse(response, dispatch, () => state.final !== null)
  } catch (e) {
    // 服务端已明确结束,或尚未收到流 ID 时,无法通过续传恢复。
    if (e.retryable !== undefined || !state.streamId || state.final) throw e
  }

  // EOF 也可能是反向代理主动关连接;已知流 ID 就继续同一次问答。
  if (!state.final && state.streamId) {
    onReconnecting?.()
    const deadline = Date.now() + 180_000
    while (!state.final && Date.now() < deadline) {
      try {
        const query = `?lastEventId=${state.lastEventId}`
        const response = await fetchStream(`/api/qa/stream/${encodeURIComponent(state.streamId)}${query}`, {
          signal: AbortSignal.timeout(Math.min(15_000, Math.max(1, deadline - Date.now()))),
        })
        await consumeSse(response, dispatch, () => state.final !== null)
      } catch (e) {
        if (e.retryable !== undefined || (e instanceof ApiError && e.status >= 400 && e.status < 500)) {
          throw e
        }
      }
      if (!state.final) await new Promise((resolve) => setTimeout(resolve, 1000))
    }
  }

  if (!state.final) throw new ApiError('连接中断，未收到定稿', 0)
  return state.final
}

/** 流式提交与续传共用鉴权逻辑;迟到的 401 优先使用已刷新的访问令牌。 */
async function fetchStream(path, options = {}) {
  const send = (token) => fetch(path, {
    ...options,
    headers: {
      ...options.headers,
      Accept: 'text/event-stream',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
  })
  const token = getToken()
  let response = await send(token)
  if (response.status === 401) {
    const currentToken = getToken()
    const renewedToken = currentToken && currentToken !== token ? currentToken : (await tryRefresh())?.token
    if (renewedToken) response = await send(renewedToken)
    if (response.status === 401) {
      expireSession()
      throw new ApiError('登录已失效，请重新登录', 401)
    }
  }
  if (!response.ok || !response.body) {
    throw new ApiError(`流式请求失败(${response.status})`, response.status)
  }
  return response
}

/** 按 SSE 的行协议读取,兼容 LF、CRLF、CR 以及网络分包中的 UTF-8 字符与换行。 */
async function consumeSse(response, dispatch, isComplete) {
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let lines = []
  try {
    while (!isComplete()) {
      const { done, value } = await reader.read()
      buffer += done ? decoder.decode() : decoder.decode(value, { stream: true })
      let boundary = buffer.search(/[\r\n]/)
      while (boundary >= 0) {
        const cr = buffer[boundary] === '\r'
        if (cr && boundary === buffer.length - 1 && !done) break
        const width = cr && buffer[boundary + 1] === '\n' ? 2 : 1
        const line = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + width)
        if (line) {
          lines.push(line)
        } else {
          parseFrame(lines, dispatch)
          lines = []
          if (isComplete()) return
        }
        boundary = buffer.search(/[\r\n]/)
      }
      if (done) break
    }
  } finally {
    // 未以空行结束的事件不算已接收,续传从上一个完整事件编号开始。
    reader.cancel().catch(() => {})
  }
}

function parseFrame(lines, dispatch) {
  let eventName = 'message'
  let eventId = null
  const dataLines = []
  for (const line of lines) {
    if (line.startsWith('event:')) eventName = line.slice(6).trim()
    else if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''))
    else if (line.startsWith('id:')) eventId = line.slice(3).trim()
  }
  if (dataLines.length) dispatch(eventName, dataLines.join('\n'), eventId)
}

export const api = {
  register: (username, password) => request('/api/auth/register', {
    method: 'POST',
    body: { username, password },
  }),
  login: (username, password) => request('/api/auth/login', {
    method: 'POST',
    body: { username, password },
  }),
  listDocuments: ({ page = 1, size = 20, status } = {}) => {
    // 接口是分页信封 {items,total,page,size} —— 这里返回整个信封,不要在 api 层拆 .items:
    // total 只有信封上有,视图层的分页器要靠它;拆了就会退化成"永远只有第一页"
    const params = new URLSearchParams({ page: String(page), size: String(size) })
    if (status) {
      params.set('status', status)
    }
    return request(`/api/documents?${params}`)
  },
  upload: (file) => {
    const form = new FormData()
    form.append('file', file)
    return request('/api/documents', { method: 'POST', body: form, form: true })
  },
  ingest: (id) => request(`/api/documents/${id}/ingest`, { method: 'POST' }),
  vectorize: (id) => request(`/api/documents/${id}/vectorize`, { method: 'POST' }),
  ask: (question) => request('/api/qa', { method: 'POST', body: { question } }),
  /** 运行指标聚合:总数/拒答率/两层延迟分位/token 与成本(后端已就绪)。 */
  metricsSummary: (days = 7) => request(`/api/metrics/summary?days=${days}`),
  logout,
  askStream,
}
