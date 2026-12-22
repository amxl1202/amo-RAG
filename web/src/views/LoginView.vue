<script setup>
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, saveSession } from '../api'

defineProps({ logoutWarning: String })
const route = useRoute()
const router = useRouter()
const mode = ref('login')
const loading = ref(false)
const showPassword = ref(false)
const error = ref('')
const form = reactive({ username: '', password: '' })
const register = computed(() => mode.value === 'register')

function changeMode() {
  mode.value = register.value ? 'login' : 'register'
  error.value = ''
  showPassword.value = false
}
async function submit() {
  if (loading.value) return
  error.value = ''
  if (!/^[A-Za-z0-9_]{3,32}$/.test(form.username)) {
    error.value = '用户名需为 3–32 位字母、数字或下划线'
    return
  }
  if (form.password.length < 8 || form.password.length > 64) {
    error.value = '密码长度需在 8–64 位之间'
    return
  }
  loading.value = true
  try {
    const call = register.value ? api.register : api.login
    const session = await call(form.username, form.password)
    saveSession(session)
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/chat'
    const target = router.resolve(redirect)
    const allowed = ['chat', 'documents', 'metrics'].includes(target.name)
    await router.replace(allowed ? target.fullPath : '/chat')
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="auth-page">
    <aside class="auth-side">
      <RouterLink to="/" class="auth-brand"><span class="auth-symbol"><svg viewBox="0 0 32 32" width="32" height="32" fill="none"><path d="M7 9l9-5 9 5-9 5-9-5Z" fill="currentColor"/><path d="m7 16 9 5 9-5M7 23l9 5 9-5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/></svg></span> amo-RAG</RouterLink>
      <div class="auth-story">
        <svg class="auth-art" viewBox="0 0 320 190" fill="none" aria-hidden="true"><rect x="22" y="20" width="170" height="136" rx="9" fill="#244953" stroke="#699e97"/><path d="M46 48h83M46 66h116M46 84h102M46 102h69" stroke="#9cc9bc" stroke-width="3" stroke-linecap="round"/><rect x="132" y="80" width="158" height="90" rx="9" fill="#17333f" stroke="#99c7b7"/><path d="M152 103h103M152 122h77M152 141h93" stroke="#97c2b7" stroke-width="3" stroke-linecap="round"/><circle cx="265" cy="151" r="20" fill="#316f64" stroke="#bfebd9"/><path d="m255 151 7 7 12-14" stroke="#d9f4e9" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"/></svg>
        <h2>阅读资料，<br>追溯每一条依据。</h2>
        <p>管理你的知识库，用自然语言提问，沿着答案中的引用核查原文。</p>
      </div>
      <span class="auth-caption">文档知识问答 · amo-RAG</span>
    </aside>
    <main class="auth-main">
      <RouterLink to="/" class="back-home">← 返回首页</RouterLink>
      <div class="auth-form">
        <h1>{{ register ? '创建账户' : '欢迎回来' }}</h1>
        <p>{{ register ? '创建账号，开始建立自己的知识库。' : '登录你的账户，进入知识工作台。' }}</p>
        <p v-if="logoutWarning" class="logout-warning" role="alert">{{ logoutWarning }}</p>
        <form @submit.prevent="submit">
          <label for="username">用户名</label>
          <input id="username" v-model="form.username" placeholder="输入用户名" autocomplete="username" maxlength="32" required>
          <label for="password">密码</label>
          <div class="password-field">
            <input id="password" v-model="form.password" :type="showPassword ? 'text' : 'password'" placeholder="输入密码" :autocomplete="register ? 'new-password' : 'current-password'" maxlength="64" required>
            <button type="button" :aria-label="showPassword ? '隐藏密码' : '显示密码'" :aria-pressed="showPassword" @click="showPassword = !showPassword">{{ showPassword ? '隐藏' : '显示' }}</button>
          </div>
          <p v-if="register" class="field-note">用户名 3–32 位字母、数字或下划线，密码 8–64 位。</p>
          <p v-if="error" role="alert" class="form-error">{{ error }}</p>
          <button class="btn primary submit" :disabled="loading" type="submit">{{ loading ? '处理中…' : register ? '注册并登录' : '登录' }} <span aria-hidden="true">→</span></button>
        </form>
        <div class="mode-switch">{{ register ? '已有账号？' : '还没有账号？' }} <button :disabled="loading" @click="changeMode">{{ register ? '返回登录' : '创建账户' }}</button></div>
      </div>
    </main>
  </div>
</template>

<style scoped>
.auth-page { display: grid; grid-template-columns: minmax(360px, .88fr) minmax(0,1.12fr); min-height: 100vh; background: #fff; }
.auth-side { display: flex; flex-direction: column; min-height: 100vh; padding: 37px clamp(32px,6vw,82px); background: var(--nav); color: white; }
.auth-brand { display: flex; align-items: center; gap: 11px; font-size: 1.2rem; font-weight: 700; letter-spacing: -.04em; }
.auth-symbol { display: grid; place-items: center; width: 44px; height: 44px; border-radius: 8px; background: #2b605d; color: #c5eada; }
.auth-story { margin: auto 0; max-width: 450px; padding: 40px 0; }
.auth-art { width: min(320px,100%); margin-bottom: 25px; }
.auth-story h2 { font-weight: 650; font-size: clamp(29px,3.8vw,48px); line-height: 1.4; letter-spacing: -.045em; }
.auth-story p { color: #b7d0d0; margin-top: 18px; line-height: 1.8; }
.auth-caption { font-size: .79rem; color: #aac6c8; }
.auth-main { padding: 35px clamp(24px,7vw,90px); display: flex; flex-direction: column; }
.back-home { color: var(--muted); font-size: .88rem; font-weight: 600; align-self: flex-end; }
.back-home:hover { color: var(--accent); }
.auth-form { max-width: 420px; width: 100%; margin: auto; padding: 36px 0; }
.auth-form h1 { font-size: 34px; font-weight: 650; letter-spacing: -.045em; margin-bottom: 12px; }
.auth-form > p { color: var(--muted); line-height: 1.7; }
.auth-form form { margin-top: 34px; display: grid; gap: 10px; }
.auth-form label { font-weight: 650; font-size: .9rem; }
.auth-form input { width: 100%; padding: 12px; min-height: 47px; border: 1px solid #c9d8d6; background: #fff; border-radius: 7px; color: var(--ink); margin-bottom: 9px; }
.password-field { position: relative; }
.password-field input { padding-right: 60px; }
.password-field button { position: absolute; right: 8px; top: 8px; min-height: 31px; background: transparent; border: 0; border-radius: 4px; color: var(--accent); font-size: .82rem; font-weight: 600; }
.submit { min-height: 46px; margin-top: 12px; justify-content: space-between; font-size: .92rem; }
.field-note { color: var(--muted); font-size: .8rem; line-height: 1.65; }
.form-error { color: var(--danger); font-size: .85rem; line-height: 1.55; background: #fff3f1; border: 1px solid #efd6cf; padding: 9px 12px; border-radius: 6px; }
.auth-form > .logout-warning { color: var(--warning); font-size: .85rem; line-height: 1.55; background: #fff6e7; border: 1px solid #edd9b9; padding: 9px 12px; border-radius: 6px; margin-top: 15px; }
.mode-switch { text-align: center; font-size: .89rem; margin-top: 24px; color: var(--muted); }
.mode-switch button { background: transparent; border: 0; color: var(--accent); font-weight: 700; padding: 5px; }
@media (max-width: 760px) { .auth-page { grid-template-columns: 1fr; min-height: 100dvh; } .auth-side { min-height: auto; padding: 18px 22px; } .auth-story, .auth-caption { display: none; } .auth-main { padding: 23px; min-height: calc(100vh - 80px); } .auth-form { padding: 30px 0 55px; } }
</style>
