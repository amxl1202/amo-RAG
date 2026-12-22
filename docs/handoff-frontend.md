# 前端维护与交接

> 读者为维护 amo-RAG 前端的开发者。本文以当前工作区的 web/ 实现为准，其中的接口细则由 [API 契约](api.md) 维护，历史审核记录保留当时的上下文。

## 1. 启动与验证

在项目根目录依次启动数据库、后端和前端（后两项使用独立终端）：

```bash
./scripts/dev-db.sh
./scripts/mvn25.sh -q spring-boot:run "-Dspring-boot.run.arguments=--server.port=8080"
cd web && npm ci && npm run dev
```

Vite 使用 5173 端口，将 /api 代理给 localhost:8080。生产环境同样需要由反向代理将静态资源和 API 放在同一域名下。

- 新库可以通过登录页注册账号，再上传文档。仓库中的 samples/ 提供演示语料。
- scripts/demo-smoke.sh 会注册或登录 demo 账号、检查真实问答链路，需要可用的数据库和配置好的模型服务，涉及模型调用费用。
- docs/screenshots/ 是早期三页版本的历史截图。当前界面以本地构建结果为准。

本机曾遇到的环境问题（Windows）：

| 现象 | 处理 |
|---|---|
| esbuild.exe 读项目文件时出现 winapi error #5 | 已知是本机对下载二进制的访问限制，可将 node_modules 放在允许的目录中并创建指向它的 junction，具体参见 [主交接文档](handoff.md)。 |
| localhost 请求返回代理的 502 | 确保代理绕过 localhost 与 127.0.0.1，例如 curl --noproxy '*'。 |
| 开发服务随托管任务结束消失 | 在自己的终端启动开发服务。 |

## 2. 当前前端结构

```text
web/
├─ index.html                   挂载点
├─ vite.config.js               API 代理、Markdown 独立 chunk
├─ package.json                 Vue 3.5 / Vite 6 / Element Plus / vue-router / marked / dompurify
├─ src/
│  ├─ main.js                   Vue、router、全局会话失效回调、消息组件样式
│  ├─ router.js                 hash 路由、五个懒加载视图、未登录守卫
│  ├─ api.js                    鉴权、会话、ApiResponse、SSE 帧解析及续传
│  ├─ App.vue                   工作台导航、退出、问答视图 KeepAlive
│  ├─ styles.css                全局色板、字体、按钮、状态和辅助样式
│  └─ views/
│     ├─ HomeView.vue           公开首页、示例问答及证据展示
│     ├─ LoginView.vue          原生登录/注册表单及校验
│     ├─ ChatView.vue           流式问答、失败重试、复制、引用证据面板
│     ├─ DocumentsView.vue      文件上传、分页/筛选、自动轮询、文档操作
│     └─ MetricsView.vue        结果分布、延迟、自检质量、Token 与成本
├─ test/                       Node 原生测试（认证、SSE）
└─ e2e/stream-resume.mjs         真实 HTTP + 浏览器的 SSE 续传回归
```

状态管理使用 Vue 的 ref、reactive 与 computed。令牌、当前用户以及主动退出标记保存在 localStorage，当前用户另有响应式 ref。问答记录使用页面内的 turns，KeepAlive 让记录在工作台内部路由切换时保留。刷新页面或离开工作台会清空该记录，当前没有持久化的聊天历史。

### 2.1 组件与样式如何引入

页面使用原生 HTML 表单、按钮、下拉框、表格以及自主维护的 CSS。全局样式使用 styles.css 中的 CSS 变量，组件样式主要为 scoped CSS，桌面和移动端均有明确的布局断点。

main.js 只引入 Element Plus 的 message、message-box 样式，消息服务从相应的组件模块导入。应用没有执行 app.use(ElementPlus)，也没有配置组件自动注册插件。

新增 Element Plus 组件时，在实际使用它的 Vue 文件中同时导入组件和样式。例如需要对话框时：

```vue
<script setup>
import { ref } from 'vue'
import { ElDialog } from 'element-plus/es/components/dialog/index.mjs'
import 'element-plus/es/components/dialog/style/css'

const visible = ref(false)
</script>

<template>
  <button type="button" @click="visible = true">查看详情</button>
  <ElDialog v-model="visible" title="详情" />
</template>
```

下拉框从同一 select 模块引入两个组件，select 样式已经包含 option 样式：

```js
import { ElSelect, ElOption } from 'element-plus/es/components/select/index.mjs'
import 'element-plus/es/components/select/style/css'
```

仅在模板中写 el-dialog、el-select 会导致 Vue 运行时无法解析组件，而 Vite 可以正常构建。因此新增组件后的验收必须实际打开浏览器，检查组件显示与交互、控制台无 Failed to resolve component 警告。避免为引入单个组件恢复整包注册或整包 CSS。

### 2.2 构建口径

五个页面均为动态 import，manualChunks 将 marked 与 dompurify 提取为 markdown chunk。Element Plus 通过显式子模块导入裁剪，未设置整包 element-plus 的 manualChunks。

本轮最终 npm run build 实测（Vite 6.4.5，十进制 kB，未压缩）：

| 产物 | 体积 |
|---|---:|
| 主入口 JS（index-*.js 中的入口文件） | 120.32 kB |
| Markdown 渲染 chunk | 70.36 kB |
| 主样式（index-*.css） | 55.52 kB |
| 文档页面 JS | 70.07 kB |

这是单个文件的构建体积。首屏实际下载量受路由、共享 chunk、缓存和压缩影响，各路由样式和脚本也各自独立。更新构建后从 Vite 输出重新记录即可，无需固化带哈希的文件名。

## 3. 后端契约

普通 JSON 接口统一信封 { "code": 0, "message": "ok", "data": ... }。登录、注册、刷新、注销和健康检查属于白名单，其余 API 需要 Authorization: Bearer <token>。SSE 的响应体采用事件帧协议，final 事件中的数据是 QaResponse 本身。

| 方法 | 路径 | 返回内容 |
|---|---|---|
| POST | /api/auth/register、/api/auth/login | AuthResponse + 刷新 cookie |
| POST | /api/auth/refresh、/api/auth/logout | 轮换访问令牌 / 吊销当前刷新令牌族 |
| GET | /api/documents?page=&size=&status= | 分页信封 {items,total,page,size} |
| POST | /api/documents | multipart，字段名 file |
| GET | /api/documents/{id} | DocumentView |
| POST | /api/documents/{id}/ingest | documentId、chunkCount、status |
| POST | /api/documents/{id}/vectorize | documentId、chunkCount、totalTokens |
| POST | /api/qa | 完整 QaResponse |
| POST | /api/qa/stream | SSE（open、delta、final、error） |
| GET | /api/qa/stream/{streamId}?lastEventId= | 回放原流，未结束时附带 replay-end |
| GET | /api/metrics/summary?days=7 | 租户内统计、延迟、自检、成本、断线用量 |
| GET | /health/live、/health/ready、/health | 进程存活 / 数据库就绪（后两者同义） |

接口字段及错误码的完整定义见 [API 契约](api.md)。

### 3.1 认证

默认访问令牌有效期 1800 秒，刷新 cookie 有效期 7 天。刷新令牌使用 httpOnly Cookie，由服务端轮换并在注销时吊销当前令牌族。

对于受保护接口的 401，先通过 api.js 静默刷新一次。刷新失败才清理失效会话并跳回登录。注册和登录成功后保存会话，允许回到 chat、documents、metrics 等工作台路由；其他重定向目标回到问答页。

### 3.2 文档

DocumentView 包含 id、originalName、sha256、fileSize、status、createdAt。失败原因 failReason 目前未出现在响应中。

| 状态 | 界面含义 |
|---|---|
| UPLOADED | 等待切片 |
| PARSING | 解析中 |
| CHUNKED | 待向量化 |
| READY | 可检索（切片与向量已就绪） |
| FAILED | 处理失败，可重试切片 |

向量化接口同步执行并在成功后写 READY，按 token 计费，由用户手动触发。CHUNKED 文档尚未具备完整混合检索所需的向量。

### 3.3 问答

请求为 {question}，最长 500 字。ANSWERED 和 REFUSED 是正常业务结果，FAILED 表示服务异常，非流式返回 503，流式通过 error 事件报告失败及 retryable。

QaResponse 中正常作答的 reason 为 null，拒答可包含 NO_HITS、WEAK_EVIDENCE、MODEL_INSUFFICIENT、UNSUPPORTED、CONTRADICTORY_EVIDENCE 等原因。每个引用的 label 为 E1、E2 等本题局部编号，content 是完整被引用切片，sectionPath 是章节，pageStart/pageEnd 可以为 null，字符区间为 [charStart, charEnd)。

promptTokens 与 completionTokens 仅统计生成侧，answerMillis 包含生成及自检耗时，retrievalMillis 是检索耗时。运行指标接口中的 totalTokens 包含生成与自检两侧用量。

### 3.4 常见错误

| 状态 | 页面处理 |
|---|---|
| 400 | 显示后端提供的可读参数错误 |
| 401 | 登录页显示账号密码错误；保护接口先尝试刷新 |
| 409 | 显示重复用户名或重复文档等冲突 |
| 429 | 显示限流提示 |
| 503 | 显示服务故障；SSE 保留后端给出的 retryable |

## 4. 当前页面的交互

- **首页**，公开落地页，展示项目实际能力及明确标注的界面示例。
- **登录/注册**，原生 form，提交时检查用户名正则 /^[A-Za-z0-9_]{3,32}$/ 与密码长度 8–64，原生 required 防止空输入，支持显示/隐藏密码和内联错误。后端负责最终约束（包括 BCrypt 的 72 字节限制）。
- **知识问答**，三栏工作台（窄屏引用抽屉）。支持示例问题、500 字约束、输入法组合状态、Enter 发送、Shift+Enter 换行、按原问题重试、复制答案、复制引用原文和新建问答。用户向上阅读时停止自动滚动，底部可回到最新。
- **文档管理**，单文件拖放或原生 file input，支持 PDF、DOCX、MD、Markdown、TXT，单份非空且不超过 50 MB。分页、筛选与每页大小进入路由 query，上传成功重置到全部状态第一页。当前页状态数按当前页计算，total 使用后端分页信封。存在 UPLOADED/PARSING 时每三秒轮询，标签页隐藏时暂停轮询；每个文档拥有独立请求状态。
- **运行指标**，1、7、30 天时间窗口，结果分布、P50/P95 延迟、自检失败率与重试恢复、生成和自检 token 及估算成本；无样本时明确展示缺省数据。固定评估集 10/59（约 17%）是预设拒答题比例，线上拒答率按线上问题分布解读。

## 5. 不能丢的行为

这些约束记录了已出现过的缺陷及其原因。页面重构或组件替换时，应保留语义并回归相关路径。

### 5.1 渲染顺序

ChatView.toHtml 先将引用编号替换成链接，再通过 marked 解析 Markdown，最后使用 DOMPurify 净化完整 HTML，才交给 v-html。

```js
const linked = String(text || '').replace(
  /\[\s*(E\d+)\s*\]/g,
  '<a class="cite-link" href="#cite-$1">[$1]</a>',
)
return DOMPurify.sanitize(marked.parse(linked), { USE_PROFILES: { html: true } })
```

如果先净化再追加标签，后来插入的 HTML 会绕过净化。如果在替换前将标签转义，则链接可能成为普通文本。用户提问、候选文本与证据原文均使用 Vue 文本插值，保留原文字面内容。

### 5.2 引用编号识别

保留 /\[\s*(E\d+)\s*\]/g 的语义。后端已规范化定稿的引用编号，但旧记录或模型曾出现 [ E1] 等带空格的形式，忽略这些格式会产生肉眼难以发现的不可点击编号。

编号仅匹配 E 加数字，正文中的 [2026, 10]、[1] 等数据保留原样。

### 5.3 引用必须按对应问答查找

onAnswerClick(event, turn) 从 turn.citations 查找编号，同一编号在不同问题中可能代表不同切片。曾经全局查找 E1 会让早期答案的链接打开最近一题的原文。保留对应 question、文档名、章节、页码、字符区间及切片原文，空页码要显示“无页码”。

### 5.4 会话失效与登录失败

api.js 区分 /api/auth 路径。登录密码错误也返回 401，如果按受保护接口的会话过期流程处理，会发生登录页面重定向或错误清会话。

多个并发 401 必须共用 tryRefresh 的同一个 Promise。刷新令牌一次性轮换，并发使用同一枚令牌会触发后端重放检测、吊销整族。

### 5.5 令牌存放

当前访问令牌在 localStorage，刷新不丢会话，因此 Markdown 最后净化尤为重要。刷新令牌在 httpOnly Cookie 中。URL 会进入历史记录、Referer 和日志，不能承载令牌。用户资料通过响应式 currentUserRef 更新，避免退出 A、登录 B 后仍显示 A。

### 5.6 Hash 路由

使用 hash 路由避免给纯 API 后端增加任意路径回落到 index.html 的规则，其中未匹配的 API 路径仍有明确的错误语义。改用 history 模式需要同步设计服务器的静态路由回落与 API 边界。

### 5.7 流式更新必须持有同一个响应式对象

ask 创建 reactive 的 turn，放入 turns 数组，runTurn(turn) 中的 onDelta、onReconnecting、onFinal 及错误处理始终修改该对象。定稿通过 Object.assign 原地更新。

SSE 回调闭包持有的是创建时的对象引用。如果流式过程中直接把数组元素替换为另一对象，后续 delta 仍写入旧对象，界面可能只显示最初几个字。重试复用对应 turn 和该 turn.question，避免生成重复提问或误重试最后一题。

### 5.8 两段式结果及指标口径

候选 delta 文本只能以“待校验”状态展示。final 到达后才渲染真正回答及引用，不可把候选内容当作已核验答案。拒答是中性业务结果，服务故障独立展示，并根据后端 retryable 决定是否提供重试。

answerMillis 表示生成与自检合计的回答耗时，因此 UI 标注“回答”，不能把该数字当作单次模型生成耗时。promptTokens + completionTokens 可标为“生成 token”，而运行指标的 totalTokens 是生成和自检的累计用量，包含已返回用量的自检重试。检索耗时、回答耗时都来自后端；两者相加是这两个服务端阶段之和，不包含浏览器网络等待等开销。

### 5.9 SSE 鉴权和续传

fetch + ReadableStream 可以带 Bearer 请求头，原生 EventSource 缺少自定义鉴权头的能力。SSE 按空行完成一帧，保留跨包的 UTF-8、CRLF 和半帧缓冲；只有完整事件推进 lastEventId，重放事件按编号去重。

网络断开且已取得 streamId 后，通过 GET 接口继续原任务，避免重新 POST 导致重复生成、增加费用。界面显示“重连中”。收到 final 或明确 error 后结束本轮，不能继续重试。服务端回放只允许原创建者，过期/非本人流返回 404。

### 5.10 异步列表与文档操作

筛选、翻页、时间窗口切换都可能导致多个请求响应乱序，使用递增 requestId 丢弃迟到的旧响应。列表轮询只处理 UPLOADED/PARSING，否则 CHUNKED（等待手动向量化）会导致轮询永久运行。分页 total 是后台筛选结果总数，不能用当前页 items.length 代替。

### 5.11 主动注销需阻止静默恢复

api.logout 先写入主动退出标记 amo-rag.signed-out 并清理本地会话，等待已在途的刷新请求结束后再调用注销接口。tryRefresh 在主动退出期间跳过刷新，迟到的刷新响应也不能重新保存令牌。

注销接口的 HTTP 状态、业务响应及网络异常都需要处理。断网或服务端失败时，本地仍退出，登录页的内联提示明确说明服务端注销未确认。即使原 httpOnly Cookie 尚有效，主动退出标记也阻止静默登录，成功显式登录/注册后才清除该标记。

## 6. 回归与验收

```bash
cd web
npm ci
npm test
npm run build
```

当前前端 Node 测试覆盖 SSE 分包、续传、401 更新令牌、不可重试的 error，以及本地注销、HTTP 500/断网、在途刷新与退出竞争。

真实 HTTP 浏览器回归需先构建前端，再在项目根目录运行：

```bash
REQUIRE_DB=1 RUN_BROWSER_E2E=1 ./scripts/mvn25.sh -Dtest=QaStreamHttpTest test
```

该用例通过模拟问答服务验证实际 Spring HTTP 连接断开、同一任务回放定稿、一次 POST、引用原文与真实浏览器渲染，不需要模型调用。如果本机浏览器使用非默认 Edge，可设置 QA_BROWSER_PATH，Playwright 模块位置可通过 PLAYWRIGHT_MODULE 指定。

页面修改还要实际检查：

- 保护路由跳转登录、注册/登录、密码错误、注销与再次登录。
- 文件类型/大小限制、上传后筛选重置、状态轮询、翻页和每行操作。
- 第一题与后续问题同为 E1 时各自能打开正确的原文。
- 旧失败问题重试不增加重复用户消息，候选文本不会作为定稿保留。
- 断线续传和服务异常可读反馈。
- 1440px 桌面与 390px 手机布局、键盘可达性及控制台组件解析警告。

## 7. 已知边界与后续改进

- 工作台问答历史仅存当前页面会话，暂未提供历史查询和持久化接口。
- 没有主动停止生成的端到端接口。客户端断开连接后服务端仍然执行原任务，这是断线续传的设计取舍。仅停止浏览器接收会继续消耗模型 token，且当前自动续传还可能恢复连接。真正停止生成需要服务端新增由流归属保护的取消操作，将取消信号传递到模型调用、自检和指标记录，并明确取消与定稿竞争的语义。
- 续传为单实例内存缓冲，最多 256 条流、每条最多 2000 普通事件及终态事件、5 分钟过期，不支持服务重启或跨实例。参见 [API 契约](api.md) 和 README。
- 引用原文刻意保留换行及字符区间。PDF 排版可能带来硬换行，重叠切片也可能包含近似内容。界面不得随意修改证据原文。
- 后端尚无文档删除、全文预览/高亮、解析失败原因返回或上传/向量化的实时进度接口。
- 目前没有多标签页刷新协调。新增跨端能力、长期历史或取消服务时，需要同步设计鉴权和费用口径。

其它待办与已落地改进参见 [前端改进清单](frontend-improvements.md)。
