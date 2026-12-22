import assert from 'node:assert/strict'
import { createServer, request } from 'node:http'
import { readFile } from 'node:fs/promises'
import { resolve, sep, extname } from 'node:path'
import { pathToFileURL } from 'node:url'

// 由 QaStreamHttpTest 提供真实后端;代理只负责模拟第一个 HTTP 连接断开。
const backend = process.env.QA_TEST_BACKEND
const token = process.env.QA_TEST_TOKEN
assert.ok(backend && token, '请通过 QaStreamHttpTest 启动浏览器测试')
const { chromium } = await import(process.env.PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright-core')
const dist = resolve('dist')
const types = { '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html' }
let posts = 0
let resumes = 0
let interrupted = false

const proxy = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://localhost').pathname
  if (path.startsWith('/api/')) {
    const initial = req.method === 'POST' && path === '/api/qa/stream'
    if (initial) posts++
    if (req.method === 'GET' && path.startsWith('/api/qa/stream/')) resumes++
    const upstream = request(new URL(req.url, backend), { method: req.method, headers: req.headers }, (incoming) => {
      res.writeHead(incoming.statusCode, incoming.headers)
      let received = ''
      incoming.on('data', (chunk) => {
        if (res.destroyed) return
        res.write(chunk)
        if (initial && !interrupted) {
          received += chunk.toString()
          if (/event:delta\r?\n[\s\S]*?\r?\n\r?\n/.test(received)) {
            interrupted = true
            setTimeout(() => {
              res.destroy()
              incoming.destroy()
            }, 100)
          }
        }
      })
      incoming.on('end', () => res.end())
      incoming.on('error', () => res.destroy())
      res.on('close', () => incoming.destroy())
    })
    upstream.on('error', () => res.destroy())
    req.pipe(upstream)
    return
  }
  const file = resolve(dist, '.' + (path === '/' ? '/index.html' : path))
  if (!file.startsWith(dist + sep)) {
    res.writeHead(404).end()
    return
  }
  try {
    res.writeHead(200, { 'Content-Type': types[extname(file)] || 'application/octet-stream' })
    res.end(await readFile(file))
  } catch {
    res.end()
  }
})

let browser
try {
  await new Promise((resolve) => proxy.listen(0, '127.0.0.1', resolve))
  browser = await chromium.launch({
    headless: true,
    ...(process.env.QA_BROWSER_PATH ? { executablePath: process.env.QA_BROWSER_PATH } : { channel: 'msedge' }),
  })
  const page = await browser.newPage()
  await page.addInitScript(({ token }) => {
    localStorage.setItem('amo-rag.token', token)
    localStorage.setItem('amo-rag.user', JSON.stringify({ username: 'browser-test', role: 'USER' }))
  }, { token })
  await page.goto(`http://127.0.0.1:${proxy.address().port}/#/chat`)
  await page.locator('textarea').fill('断线测试')
  await page.locator('.composer__send').click()
  await page.locator('.status-tag--reconnect').waitFor({ timeout: 15_000 })
  await page.locator('.status-tag--ok').waitFor({ timeout: 20_000 })
  assert.match(await page.locator('.answer').innerText(), /定稿已恢复\[E1\]/)
  await page.locator('.cite-chip').click()
  await page.getByText('测试证据', { exact: true }).waitFor()
  assert.equal(posts, 1)
  assert.ok(resumes > 0 && interrupted)
  console.log('浏览器 SSE 断线恢复通过：真实 HTTP、原任务定稿、引用抽屉、仅一次 POST')
} finally {
  await browser?.close()
  proxy.closeAllConnections()
  await new Promise((resolve) => proxy.close(resolve))
}
