import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'

const storage = new Map()
globalThis.localStorage = {
  getItem: key => storage.get(key) ?? null,
  setItem: (key, value) => storage.set(key, value),
  removeItem: key => storage.delete(key),
}
const { api, saveSession, getToken, currentUser, tryRefresh } = await import('../src/api.js')
const realFetch = globalThis.fetch
const session = { token: 'old', username: 'demo', role: 'USER' }

afterEach(() => {
  globalThis.fetch = realFetch
  storage.clear()
})

test('注销成功后清除本地会话，重新登录才恢复静默刷新', async () => {
  saveSession(session)
  const calls = []
  globalThis.fetch = async (path, options) => {
    calls.push(path)
    assert.equal(options.method, 'POST')
    if (path === '/api/auth/logout') return Response.json({ code: 0, data: { loggedOut: true } })
    return Response.json({ code: 0, data: { ...session, token: 'renewed' } })
  }

  await api.logout()
  assert.equal(getToken(), '')
  assert.equal(currentUser(), null)
  assert.equal(await tryRefresh(), null)
  assert.deepEqual(calls, ['/api/auth/logout'])

  saveSession(session)
  assert.equal((await tryRefresh()).token, 'renewed')
})

test('注销 HTTP 500 或断网向调用者报错，保留本地退出状态', async () => {
  for (const failure of ['server', 'network']) {
    saveSession(session)
    let calls = 0
    globalThis.fetch = async () => {
      calls++
      if (failure === 'network') throw new TypeError('Failed to fetch')
      return Response.json({ code: 500, message: '注销失败' }, { status: 500 })
    }

    await assert.rejects(api.logout(), error => error.status === (failure === 'server' ? 500 : 0))
    assert.equal(getToken(), '')
    assert.equal(currentUser(), null)
    assert.equal(await tryRefresh(), null)
    assert.equal(calls, 1)
  }
})

test('退出等待在途刷新，迟到的刷新响应不能恢复本地身份', async () => {
  saveSession(session)
  const calls = []
  let finishRefresh
  globalThis.fetch = async path => {
    calls.push(path)
    if (path === '/api/auth/refresh') {
      return new Promise(resolve => { finishRefresh = resolve })
    }
    return Response.json({ code: 0, data: { loggedOut: true } })
  }

  const refresh = tryRefresh()
  const logout = api.logout()
  assert.deepEqual(calls, ['/api/auth/refresh'])
  assert.equal(getToken(), '')
  assert.equal(await tryRefresh(), null)
  finishRefresh(Response.json({ code: 0, data: { ...session, token: 'late' } }))
  assert.equal(await refresh, null)
  await logout
  assert.deepEqual(calls, ['/api/auth/refresh', '/api/auth/logout'])
  assert.equal(getToken(), '')
  assert.equal(currentUser(), null)
})
