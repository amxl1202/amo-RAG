import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'

const storage = new Map()
globalThis.localStorage = {
  getItem: (key) => storage.get(key) ?? null,
  setItem: (key, value) => storage.set(key, value),
  removeItem: (key) => storage.delete(key),
}
const { askStream, saveSession } = await import('../src/api.js')
const realFetch = globalThis.fetch

afterEach(() => {
  globalThis.fetch = realFetch
  storage.clear()
})

function events(...messages) {
  return messages.map(([id, name, data]) =>
    `id: ${id}\r\nevent: ${name}\r\ndata: ${JSON.stringify(data)}\r\n\r\n`,
  ).join('')
}

function responseInBytes(text) {
  const bytes = new TextEncoder().encode(text)
  return new Response(new ReadableStream({
    start(controller) {
      // 每字节一包:确保 CRLF、UTF-8 汉字和事件都可能跨包。
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
      controller.close()
    },
  }))
}

test('解析分包的 CRLF 和中文,并在定稿后立即返回', async () => {
  globalThis.fetch = async () => responseInBytes(events(
    [1, 'open', { streamId: 's1' }],
    [2, 'delta', { text: '你好' }],
    [3, 'final', { answer: '你好[E1]', status: 'ANSWERED' }],
  ))
  let draft = ''
  const result = await askStream('问题', { onDelta: (text) => { draft += text } })
  assert.equal(draft, '你好')
  assert.equal(result.answer, '你好[E1]')
})

test('正常 EOF 后继续同一流,去重已收到的编号并补定稿', async () => {
  const calls = []
  globalThis.fetch = async (path, options) => {
    calls.push([path, options.method])
    if (calls.length === 1) {
      return responseInBytes(events(
        [1, 'open', { streamId: 's2' }],
        [2, 'delta', { text: '甲' }],
      ))
    }
    assert.equal(path, '/api/qa/stream/s2?lastEventId=2')
    if (calls.length === 2) {
      return responseInBytes('event: replay-end\ndata: {"streamId":"s2"}\n\n')
    }
    return responseInBytes(events(
      [2, 'delta', { text: '甲' }],
      [3, 'delta', { text: '乙' }],
      [4, 'final', { answer: '甲乙[E1]' }],
    ))
  }
  let draft = ''
  let reconnects = 0
  const result = await askStream('问题', {
    onDelta: (text) => { draft += text },
    onReconnecting: () => { reconnects++ },
  })
  assert.equal(draft, '甲乙')
  assert.equal(result.answer, '甲乙[E1]')
  assert.equal(reconnects, 1)
  assert.equal(calls.filter(([, method]) => method === 'POST').length, 1)
})

test('未完整结束的事件不推进断点,续传 401 后刷新令牌', async () => {
  saveSession({ token: 'old', username: 'test', role: 'USER' })
  const calls = []
  globalThis.fetch = async (path, options) => {
    calls.push(path)
    if (path === '/api/qa/stream') {
      return responseInBytes(events([1, 'open', { streamId: 's3' }])
        + 'id: 2\nevent: delta\ndata: {"text":"被截断"}\n')
    }
    if (path === '/api/auth/refresh') {
      return Response.json({ code: 0, data: { token: 'new', username: 'test', role: 'USER' } })
    }
    assert.equal(path, '/api/qa/stream/s3?lastEventId=1')
    if (options.headers.Authorization === 'Bearer old') return new Response(null, { status: 401 })
    assert.equal(options.headers.Authorization, 'Bearer new')
    return responseInBytes(events([2, 'delta', { text: '完整' }], [3, 'final', { answer: '定稿' }]))
  }
  let draft = ''
  await askStream('问题', { onDelta: (text) => { draft += text } })
  assert.equal(draft, '完整')
  assert.deepEqual(calls, [
    '/api/qa/stream',
    '/api/qa/stream/s3?lastEventId=1',
    '/api/auth/refresh',
    '/api/qa/stream/s3?lastEventId=1',
  ])
})

test('服务端明确不可重试时结束,无需重复请求', async () => {
  let requests = 0
  globalThis.fetch = async () => {
    requests++
    return responseInBytes(events(
      [1, 'open', { streamId: 's4' }],
      [2, 'error', { message: '缺少模型凭据', retryable: false }],
    ))
  }
  await assert.rejects(askStream('问题'), (error) =>
    error.message === '缺少模型凭据' && error.retryable === false)
  assert.equal(requests, 1)
})
