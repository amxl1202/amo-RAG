# 项目流程总结

四条主流程 + 一条贯穿线。每条都标了「会被追问的点」，面试前按这里过一遍即可。

## 0. 模块地图

| 包 | 承担 | 一句话 |
|---|---|---|
| `auth` | 登录注册、JWT、刷新令牌、限流 | 谁在访问 |
| `user` | 用户表映射 | — |
| `document` | 上传、入库编排、切片落库、向量化 | 文档的生命周期 |
| `parse` | 格式 → 结构块 | 把 4 种格式压成同一形状 |
| `chunk` | 结构块 → 切片 | 按语义边界切 |
| `embedding` / `vector` | 向量化客户端、pgvector 存取 | 可替换的端口 |
| `retrieval` | 向量 + 关键词 + RRF 融合 | 召回 |
| `generation` | 提示词、模型调用、引用解析、自检 | 作答与拒答 |
| `qa` | 编排 + SSE | 对外的一问一答 |
| `metrics` / `eval` | 线上指标、离线评估 | 数字从哪来 |
| `common` | 响应信封、异常、HTTP 客户端 | 公共件 |

数据流主干：**上传 → 存盘 → 异步解析 → 切片 → 落库 → 向量化 → 检索 → 生成 → 自检 → 记录指标**。

---

## 1. 流程一：登录与注册

### 1.1 表单设计（`web/src/views/LoginView.vue`）

一个组件复用两种模式，`mode` 在 `login` / `register` 之间切换。原生表单根据模式设置密码 autocomplete，支持显示或隐藏密码。

| 项 | 做法 |
|---|---|
| 字段 | `username`、`password`，`reactive` 单个对象 |
| 校验 | 原生 `<form>` 与 `required`，提交时由 `submit()` 检查用户名 `/^[A-Za-z0-9_]{3,32}$/`、密码长度 8–64；后端额外校验 BCrypt 的 72 字节上限 |
| 提交前 | 校验失败时设置 `error` 并返回，表单内显示提示 |
| 提交中 | `loading` 置真 → 按钮禁用，防连点 |
| 成功后 | `saveSession()` 写 `amo-rag.token` / `amo-rag.user` 并清除主动退出标记 → 仅允许跳 chat、documents、metrics 工作台路由，否则回 `/chat` |
| 失败 | 将 `e.message` 显示在表单内的错误提示 |
| 退出 | 先清本地会话并记录 `amo-rag.signed-out`，等待在途刷新，调用后端注销；失败时在登录页显示服务端注销未确认，阻止残留 cookie 静默恢复会话 |

两个细节值得说：前端校验只是**体验**，后端 `@Valid` 才是**约束**（前端能绕过）；`api.js` 对 `/api/auth` 路径豁免了「401 自动刷新」逻辑 —— 否则登录密码错会触发一次无意义的刷新，还会把用户踢回登录页。

### 1.2 后端注册

```
requireBcryptLength → BCrypt.encode → userMapper.insert → 捕获 DuplicateKeyException → issueSession
```

- **哈希**：`PasswordEncoder`（BCrypt，强度 10）。明文不入库、不进日志、不进响应，任何地方都没有第二次出现的机会。
- **写库**：MyBatis-Plus，`UserEntity` 用 `@TableName("users")` + `@TableId(type = AUTO)`，`insert` 后 id 自动回填。`tenant_id` **不在代码里设**，走数据库列默认值 `1`。
- **并发注册**：不写「先查再插」，直接插、靠唯一索引 `uk_users_username` 兜底，`DuplicateKeyException` 显式转 409 且只记一行 warn —— 让它落到全局处理器会被记成 500 并打一整页堆栈，把真正的 500 淹掉。

### 1.3 后端登录

```
requireBcryptLength → 限流 checkAllowed → selectOne(username)
→ 用户不存在时用 DUMMY_HASH 也比对一次 → 失败记一次 → 401 统一话术 → 成功 clear 计数
```

三条硬要求：

1. **密码错与用户不存在返回同一句话**（`用户名或密码错误`）。区分开等于送一个用户名枚举接口。
2. **等时比对**：用户不存在时也拿固定哈希跑一次 BCrypt（几十毫秒），否则响应耗时能读出「这个号不存在」。常量而不是每次 encode，是因为 encode 本身就要几十毫秒。
3. **限流**：同一用户名 5 次失败 / 5 分钟窗口 → 429，等待时间**向上取整到 5 分钟档**（精确到分钟等于告诉撞库者什么时候可以再试）。内存 Map，超 1024 个键清一次过期项，防被随机用户名刷爆内存。

### 1.4 令牌体系

| | access token | refresh token |
|---|---|---|
| 形式 | JWT（HS256） | 32 字节随机串 → Base64URL |
| 有效期 | 30 分钟 | 7 天 |
| 存放 | 响应体 → 前端 localStorage | httpOnly cookie `refresh_token` |
| 服务端 | 不存（无状态） | 存表，**只存 SHA-256 哈希** |
| 可吊销 | 否 | 是（按族吊销） |

JWT 的 claim：`sub`（userId）、`username`、`role`、`tenant`、`iss`、`iat`、`exp`。`tenant` 缺失的旧令牌**直接判无效**，避免「旧令牌能看新租户数据」。

刷新令牌为什么不用 JWT：它需要**可吊销**和**可检测重放**，而无状态令牌要做到这点还得存表，那不如一开始就存表，顺带省掉签名开销。

**轮换与重放**：每次 refresh 校验旧令牌 → `claim` 条件更新标记已用 → 同族发新令牌。旧令牌再次出现（`used_at` 非空）= 重放，**整族吊销**，宁可让用户重登也不能让窃取者继续刷新。并发刷新抢不到 `claim` 的，按重放同样处理。

**cookie 属性**：`HttpOnly`（XSS 拿不到）、`SameSite=Strict`（唯一的 CSRF 防线）、`Path=/api/auth`（其它接口没机会把它带出去）、`Secure`（生产必须开，`AuthCookieGuard` 在 prod profile 下发现没开会喊一声）。

### 1.5 请求如何被识别

`JwtAuthFilter`（`OncePerRequestFilter`）：取 `Authorization: Bearer x` → `parse` → 构造 `UsernamePasswordAuthenticationToken` 放进 `SecurityContext` → controller 用 `@AuthenticationPrincipal AuthPrincipal principal` 拿到 `userId / username / role / tenantId`。

策略是**默认拒绝**：白名单只列 4 个认证接口 + 3 个健康检查 + `/error`，其余 `anyRequest().authenticated()`。新增接口忘了配置只会「访问不了」，不会「裸奔」。

> 会被追问：① 密码为什么不用 MD5/SHA —— 无盐、可暴力、太快；② 为什么 429 不返回精确秒数；③ refresh 为什么放 cookie 不放 localStorage —— XSS 能读 localStorage；④ JWT 无法主动失效怎么办 —— access 短（30 分钟）+ refresh 可吊销，配合前端 401 静默刷新。

---

## 2. 贯穿线：租户原理

**不是 ThreadLocal，是显式传参。** 这条链路是：

```
JWT 的 tenant claim → AuthPrincipal.tenantId → Service 方法第一个/最后一个参数 → SQL 的 where tenant_id = ?
```

为什么不用 ThreadLocal：漏传参数是**编译错误**，漏设 ThreadLocal 是**静默的数据串租**。前者当场发现，后者要等用户投诉。代价是每个方法多一个参数，这个代价值得。

数据层三档处理：

| 表 | 隔离方式 |
|---|---|
| `documents` / `qa_records` / `users` | 直接有 `tenant_id` 列（`ALTER TABLE ... DEFAULT 1` 后加的） |
| `document_chunks` / `chunk_embeddings` | **没有** `tenant_id`，靠 `join documents d on ... and d.tenant_id = ?` 间接隔离 |
| 去重索引 | `UNIQUE (tenant_id, sha256)` 而不是 `UNIQUE (sha256)` |

去重必须带租户，否则会泄漏「别人有这份文件」：B 传同名文件收到 409，等于确认了 A 的存在。

**现状要诚实说**：`users.tenant_id` 用的是数据库默认值 `1`，注册流程里**没有分配租户的入口**，也没有租户表。所以这是「机制就绪、业务未启用」—— 隔离逻辑（每个读写都带 tenant）是真的，多租户的运营能力（建租户、邀请成员、切换）还没做。被问到时这样答，比硬说「支持多租户」可信。

> 会被追问：① 子表为什么不加 tenant_id —— 冗余换查询简单，但会带来「两处不一致」的风险，目前选了 join；② 跨租户越权怎么防 —— 归属校验下沉在 service 里，不依赖 controller 前置检查，任何新调用点（定时任务、启动恢复）都绕不过；③ 404 而不是 403 的原因 —— 不暴露「这个 id 存在但不属于你」。

---

## 3. 流程二：上传文件

### 3.1 前端

原生文件输入和拖放区，`accept=".pdf,.docx,.md,.markdown,.txt"` 与后端格式白名单一致。上传前校验格式、非空和 50 MB 上限，`uploading` 防止重复请求。成功后重置到全部状态第一页，等待解析时自动轮询；切片完成后由用户手动向量化。文件列表分页 total 来自 API 信封。

### 3.2 后端 `DocumentService.upload`

```
空文件 → 扩展名白名单（来自 ParserRegistry，不是硬编码）
→ 大小上限 50MB → 流式算 SHA-256（DigestInputStream，边写临时文件边算）
→ 租户内查重 → 落盘 data/files/{yyyy}/{MM}/{sha256}-{unique}.{ext}
→ insert documents (status=UPLOADED) → 失败回滚删文件 → 异步触发 ingest
```

四个关键取舍：

- **独立文件路径**：文件名包含 SHA-256 与唯一后缀，每次上传独占自己的路径。代价是跨租户相同内容会各自存储，上传失败时可以安全清理本次文件。
- **流式摘要**：50MB 文件不进堆内存。
- **租户内去重**：`(tenant_id, sha256)` 唯一索引，并发靠 `DuplicateKeyException` 兜底。
- **异步解析**：上传请求不等解析，`IngestTrigger` 有界队列 + 线程池，队列满**拒绝并标 FAILED**（不是 `CallerRunsPolicy` 把解析压回上传线程）。

> 会被追问：① 为什么使用 SHA-256 —— 用于按内容去重；② 并发上传同一文件会怎样 —— 两个请求写独立路径，同租户一个 insert 成功、另一个返回 409 并清理本次文件；③ 服务被杀时卡在 PARSING 怎么办 —— 启动时扫「中间态且超 5 分钟未更新」重新入队。

---

## 4. 流程三：文件解析

```
IngestService.ingest：查文档（带 tenant）→ 状态 PARSING
→ ParserRegistry.require(ext).parse(stream)  → List<RawBlock>（无坐标）
→ ParsedDocument.of(...)                     → 结构块 + 全文坐标
→ 空结果直接抛（"文件可能没有可提取的文字层"）→ FAILED + fail_reason
```

**四个解析器，难度递增**：`PlainTextParser`（正则猜结构）→ `MarkdownParser`（显式标记 + 懒续行）→ `DocxParser`（`outlineLvl` 优先、样式名兜底、表格按行成块）→ `PdfParser`（字号 + 坐标反推段落）。

**统一收口在两件事上**：

1. 所有解析器只产出 `(kind, level, page, text)`，**不碰坐标**；坐标由 `ParsedDocument.of` 在同一次 `append` 前后取 `start/end` 切出来 —— 4 个实现各自数长度必错。
2. 归一化约定写进契约测试：块内保留换行、块间恰好一个 `\n`、左闭右开、跨块 `slice` 会带回换行。

> 会被追问：① 扫描件怎么办 —— 无文本层，解析为空，显式判失败而不是静默入库 0 片；② 双栏 PDF —— 不在覆盖范围，`PDFTextStripper` 按坐标排序会串行；③ 为什么不存解析结果 —— 中间态不持久化，改切片参数必须重跑，换来不用给中间态设计表。

---

## 5. 流程四：切片

`StructureAwareChunkSplitter` 分三步，外加一步重叠：

| 步 | 做什么 |
|---|---|
| ① 标章节 | `Deque` 维护标题栈，按 `headingLevel` 进出栈，给每个块算出 `sectionPath`（`"2. 技术栈 > 2.1 持久层"`） |
| ② 合并 | 按 `target-tokens=300` 把相邻块并进同一片，**标题粘给它所属的正文**；跨章节不合并 |
| ③ 硬切 | 单块超 `max-tokens=400` 时按句末标点切成多片，不在句子中间断 |
| ④ 重叠 | 相邻片之间加 `overlap-tokens=48`，减少边界处检索漏召 |

关键实现细节：切片的 `content` **不是把块文本拼起来，而是 `document.slice(首块.charStart, 末块.charEnd)`** —— 按坐标回全文切，保证 `content` 与 `charStart/charEnd` 严格一致，引用回溯才不会指错位置。

落库：`ChunkDraft` 9 个字段 → `document_chunks`（`replaceAll`，重跑时先删后插）。**解析结论里唯一被保留下来的就是 `charStart/charEnd` 和 `sectionPath`**，归一化全文和结构块列表全丢。

改切片参数的成本：**必须重跑 ingest，并且必须重跑评估** —— 切片边界一变，所有检索指标（recall@5 / MRR）都要重测。

> 会被追问：① 为什么按结构切不按固定长度 —— 固定长度会把标题留在上一片尾巴，检索片段失去「这段在讲什么」的线索；② 300/400/48 怎么定的 —— 对着评估集调出来的，换语料要重测；③ 重叠会不会重复召回 —— 会，靠 RRF 融合时按 chunk id 去重。

---

## 6. 四条流程连起来

```
注册/登录 ──→ 拿到 JWT（含 tenant）──→ 后续每个请求都带它
                                          │
上传 ──→ 磁盘（sha256 命名）+ documents(UPLOADED)
                                          │ 异步
解析 ──→ 内存里的 ParsedDocument（不落库）──→ 切片
                                          │
                          document_chunks(CHUNKED)
                                          │ 手动/调用
                          chunk_embeddings(READY) ──→ 检索 → 生成 → 自检 → 指标
```

状态机为 `UPLOADED → PARSING → CHUNKED → READY`，解析与切片失败进入 `FAILED`（带 `fail_reason`），向量化成功后才写 `READY`。向量化失败返回错误，前端显示服务端提示，当前没有单独的 `EMBEDDING` 持久化状态。

前端通过 SSE 的 `delta` 显示待校验候选，收到 `final` 才渲染定稿和引用。同一个 reactive 问答对象承接全部回调，断开后使用原流 ID 续传。当前服务端没有主动取消任务的接口，关闭或中断浏览器连接后仍可能继续产生模型费用。详见 [前端交接文档](handoff-frontend.md)。

---

## 7. 高频追问速查

| 问题 | 一句话答案 |
|---|---|
| 密码怎么存的 | BCrypt 哈希，明文不落任何地方；72 字节硬上限显式拒绝而不是静默截断 |
| 令牌怎么设计的 | 双令牌：JWT 30 分钟无状态 + 随机串 refresh 7 天可吊销，refresh 只存 SHA-256 |
| 怎么防令牌被偷 | refresh 一次一换，重复使用即判定重放，整族吊销 |
| 租户怎么隔离的 | JWT 带 tenant → 显式传参到每个 service → SQL 全带 tenant_id；去重索引也带租户 |
| 上传为什么这么复杂 | 内容摘要去重 + 独立文件路径 + 租户隔离 + 异步解析 |
| 解析的核心难点 | PDF 没有结构概念，只能靠字号和坐标反推；段落边界不能用句末标点判断 |
| 切片的核心取舍 | 按结构切（标题粘正文）而不是固定长度；content 用坐标回切保证可溯源 |
| 哪里还不完整 | 没有删除接口、没有租户分配入口、没有 OpenAPI、中间态不持久化 |
