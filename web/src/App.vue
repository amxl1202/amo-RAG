<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, currentUser } from './api'

const route = useRoute()
const router = useRouter()
const user = computed(currentUser)
const showShell = computed(() => !route.meta.public)
const mobileOpen = ref(false)
const collapsed = ref(false)
const loggingOut = ref(false)
const logoutWarning = ref('')

const navItems = [
  { name: 'chat', label: '知识问答', icon: '<path d="M4 5h16v12H9l-5 4z"/><path d="M8 9h8M8 13h5"/>' },
  { name: 'documents', label: '文档管理', icon: '<path d="M5 3h10l4 4v14H5z"/><path d="M14 3v5h5M8 12h8M8 16h6"/>' },
  { name: 'metrics', label: '运行指标', icon: '<path d="M4 4v16h16M8 16v-5m5 5V7m5 9v-8"/>' },
]
const pageTitle = computed(() => navItems.find(item => item.name === route.name)?.label || '工作台')
watch(() => route.fullPath, () => {
  mobileOpen.value = false
  if (route.name !== 'login') logoutWarning.value = ''
})

async function logout() {
  if (loggingOut.value) return
  loggingOut.value = true
  logoutWarning.value = ''
  try {
    await api.logout()
  } catch (e) {
    logoutWarning.value = '本地已退出，服务端注销未确认：' + e.message
  } finally {
    loggingOut.value = false
    await router.replace({ name: 'login' })
  }
}
</script>

<template>
  <RouterView v-if="!showShell" :logout-warning="logoutWarning || undefined" />
  <div v-else class="shell" :class="{ collapsed }" @keydown.esc="mobileOpen = false">
    <button v-if="mobileOpen" class="nav-backdrop" aria-label="关闭导航" @click="mobileOpen = false" />
    <aside class="sidebar" :class="{ 'mobile-open': mobileOpen }">
      <RouterLink class="brand" to="/" title="amo-RAG 首页">
        <span class="brand-mark" aria-hidden="true"><svg viewBox="0 0 32 32" width="27" height="27" fill="none"><path d="M7 9l9-5 9 5-9 5-9-5Z" fill="currentColor"/><path d="m7 16 9 5 9-5M7 23l9 5 9-5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/></svg></span>
        <span class="brand-text"><strong>amo-RAG</strong><small>知识工作台</small></span>
      </RouterLink>
      <nav aria-label="工作台导航" class="navigation">
        <span class="nav-heading">工作空间</span>
        <RouterLink v-for="item in navItems" :key="item.name" :to="{ name: item.name }" class="nav-link" :title="item.label">
          <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true" v-html="item.icon" />
          <span>{{ item.label }}</span>
        </RouterLink>
      </nav>
      <div class="sidebar-foot">
        <RouterLink class="nav-link" to="/" title="返回首页">
          <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M3 11 12 3l9 8v10h-6v-7H9v7H3z"/></svg><span>项目首页</span>
        </RouterLink>
      </div>
    </aside>
    <div class="workspace">
      <header class="topbar">
        <div class="topbar-left">
          <button class="icon-btn desktop-toggle" aria-label="切换侧边栏" :aria-expanded="!collapsed" @click="collapsed = !collapsed">
            <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.7"><rect x="3" y="4" width="18" height="16" rx="2"/><path d="M9 4v16"/></svg>
          </button>
          <button class="icon-btn mobile-toggle" aria-label="打开导航" :aria-expanded="mobileOpen" @click="mobileOpen = !mobileOpen">
            <svg viewBox="0 0 24 24" width="21" height="21" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M4 6h16M4 12h16M4 18h16"/></svg>
          </button>
          <span class="section-name">{{ pageTitle }}</span>
        </div>
        <div class="account">
          <span class="avatar">{{ (user?.username || '?').charAt(0).toUpperCase() }}</span>
          <span class="account-name"><strong>{{ user?.username }}</strong><small>{{ user?.role === 'ADMIN' ? '管理员' : '成员' }}</small></span>
          <button class="btn small ghost" :disabled="loggingOut" @click="logout">{{ loggingOut ? '退出中…' : '退出' }}</button>
        </div>
      </header>
      <main class="main-content">
        <RouterView v-slot="{ Component }">
          <KeepAlive include="ChatView">
            <component :is="Component" :key="route.name" />
          </KeepAlive>
        </RouterView>
      </main>
    </div>
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100vh; height: 100dvh; overflow: hidden; }
.sidebar { width: 222px; flex-shrink: 0; background: var(--nav); color: #d6e4e6; display: flex; flex-direction: column; overflow: hidden; transition: width .2s; z-index: 20; }
.brand { display: flex; align-items: center; gap: 13px; padding: 28px 22px; color: #f0f5f4; white-space: nowrap; }
.brand-mark { display: grid; place-items: center; background: #2c655f; color: #d3f2e7; width: 43px; height: 43px; border-radius: 10px; flex-shrink: 0; }
.brand-text { display: grid; gap: 3px; }
.brand-text strong { font-size: 1.15rem; letter-spacing: -.04em; }
.brand-text small { font-size: .72rem; color: #aac5c7; letter-spacing: .04em; }
.navigation { padding: 15px 12px; flex: 1; }
.nav-heading { display: block; color: #a6bec3; font-size: .74rem; padding: 0 12px 12px; }
.nav-link { display: flex; align-items: center; gap: 13px; border-radius: 7px; min-height: 45px; padding: 12px; margin-bottom: 5px; white-space: nowrap; color: #d5e4e5; font-size: .91rem; }
.nav-link:hover { background: #244452; color: white; }
.nav-link.router-link-exact-active { background: #2b514f; color: #e9fff3; box-shadow: inset 3px 0 #9ed9c4; font-weight: 650; }
.nav-link svg { flex: none; }
.sidebar-foot { border-top: 1px solid #36515b; padding: 12px; }
.workspace { flex: 1; display: flex; flex-direction: column; min-width: 0; min-height: 0; }
.topbar { min-height: 68px; background: white; border-bottom: 1px solid var(--line); display: flex; align-items: center; justify-content: space-between; padding: 0 22px; gap: 14px; }
.topbar-left, .account { display: flex; align-items: center; gap: 11px; min-width: 0; }
.section-name { font-size: 1rem; font-weight: 650; white-space: nowrap; }
.avatar { display: grid; place-items: center; background: var(--accent-soft); color: var(--accent); width: 36px; height: 36px; border-radius: 50%; font-weight: 700; flex-shrink: 0; }
.account-name { display: grid; gap: 2px; min-width: 0; }
.account-name strong { font-size: .87rem; max-width: 150px; overflow: hidden; text-overflow: ellipsis; }
.account-name small { color: var(--muted); font-size: .73rem; }
.main-content { flex: 1; min-height: 0; overflow: auto; }
.mobile-toggle, .nav-backdrop { display: none; }
@media (min-width: 761px) {
  .collapsed .sidebar { width: 76px; }
  .collapsed .brand { padding: 28px 16px; }
  .collapsed .brand-text, .collapsed .nav-link span, .collapsed .nav-heading { display: none; }
  .collapsed .navigation { padding-top: 28px; }
  .collapsed .nav-link { justify-content: center; }
}
@media (max-width: 760px) {
  .sidebar { position: fixed; top: 0; bottom: 0; left: 0; transform: translateX(-100%); visibility: hidden; transition: transform .2s, visibility .2s; }
  .sidebar.mobile-open { transform: translateX(0); visibility: visible; }
  .nav-backdrop { display: block; position: fixed; inset: 0; border: 0; background: #0d253777; z-index: 19; }
  .desktop-toggle { display: none; }
  .mobile-toggle { display: grid; }
  .topbar { padding: 0 12px; min-height: 60px; }
  .account-name { display: none; }
  .account { gap: 3px; }
}
</style>
