import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import { onSessionExpired } from './api'
// 保持按需加载。新增 Element Plus 组件时须同时导入组件与样式，见 docs/handoff-frontend.md。
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'
import './styles.css'

const app = createApp(App)
app.use(router)

onSessionExpired(() => {
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    router.replace({ name: 'login', query: { redirect: current.fullPath } })
  }
})

app.mount('#app')
