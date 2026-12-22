# 接口清单

后端对外提供的全部 HTTP 接口。**本文档由代码手工整理，不是生成物** —— 与 `@RestController` 不一致时以代码为准（见文末「已知缺口」）。

- 调用方：`web/`（Vue 3 前端），统一封装在 `web/src/api.js`
- 无统一路径前缀，全部以 `/api` 开头；健康检查例外（`/health`）
- 开发期由 Vite 代理 `/api`，生产由反向代理把前端与 API 挂到同一域名 —— 两边都是同源，后端**没有配 CORS**

---

## 1. 通用约定

### 1.1 响应信封

除 SSE 与健康检查的 503 分支外，所有响应都是同一个结构：

```json
{ "code": 0, "message": "ok", "data": { } }
```

- `code == 0` 表示成功；非 0 时与 HTTP 状态码一致（不另立业务码表）
- 失败时 `data` 恒为 `null`，错误信息在 `message`，可直接展示给用户

```json
{ "code": 404, "message": "文档不存在: id=12", "data": null }
```

### 1.2 认证

| 令牌 | 存放位置 | 有效期 | 用途 |
|---|---|---|---|
| access token (JWT) | 请求头 `Authorization: Bearer <token>` | 默认 30 分钟（`app.auth.ttl-minutes`） | 除白名单外全部接口 |
| refresh token | httpOnly cookie `refresh_token` | 默认 7 天（`app.auth.refresh-ttl-days`） | 仅 `/api/auth/refresh`、`/api/auth/logout` |

refresh cookie 的属性：`HttpOnly`、`SameSite=Strict`、`Path=/api/auth`、生产 `Secure`。`Path` 限定成 `/api/auth` 是为了让其它接口**没机会**把这枚 cookie 带出去。

**白名单**（免鉴权）：`/api/auth/login`、`/api/auth/register`、`/api/auth/refresh`、`/api/auth/logout`、`/health`、`/health/live`、`/health/ready`、`/error`。其余一律要求令牌 —— 这是「默认拒绝」策略，新增接口忘了配置也不会裸奔。

### 1.3 错误码

| HTTP | 触发场景 |
|---|---|
| 400 | 参数校验失败、JSON 语法错、参数类型不匹配、缺 multipart part、不支持的文件类型、密码超 72 字节 |
| 401 | 未登录、令牌失效、刷新令牌无效、用户名或密码错误 |
| 403 | 已登录但无权访问该资源 |
| 404 | 文档不存在（含「不属于本租户」，不区分，避免探测） |
| 405 | 方法不支持（如对登录接口发 GET） |
| 409 | 用户名已占用、文件已存在（同租户内 sha256 相同） |
| 413 | 文件超过大小限制（Spring 层拦截，`50MB`／请求 `55MB`） |
| 415 | Content-Type 不是 `application/json` |
| 429 | 登录尝试过于频繁（`LoginAttemptLimiter`，消息里带还需等待的分钟数） |
| 500 | 未预期异常（响应体不泄漏堆栈，完整堆栈只进日志） |
| 503 | 模型服务不可用、问答状态为 FAILED、readiness 探针数据库不可用 |

### 1.4 分页

`GET /api/documents` 使用分页信封：

```json
{ "items": [], "total": 0, "page": 1, "size": 50 }
```

- `page` 小于 1 时按 1 处理；`size` 小于等于 0 时按 50、上限 200
- `total` 只有信封上有，视图层分页器依赖它 —— 前端不要在 `api.js` 里提前拆掉 `.items`

---

## 2. 端点总表

| # | 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|---|
| 1 | POST | `/api/auth/register` | 否 | 注册，成功即发令牌 |
| 2 | POST | `/api/auth/login` | 否 | 登录 |
| 3 | POST | `/api/auth/refresh` | cookie | 换一对新令牌 |
| 4 | POST | `/api/auth/logout` | cookie | 吊销令牌族并清 cookie |
| 5 | POST | `/api/documents` | 是 | 上传文档（multipart） |
| 6 | GET | `/api/documents/{id}` | 是 | 查单个文档 |
| 7 | GET | `/api/documents` | 是 | 文档列表（分页） |
| 8 | POST | `/api/documents/{id}/ingest` | 是 | 解析 + 切片（同步） |
| 9 | POST | `/api/documents/{id}/vectorize` | 是 | 向量化切片（同步，计费） |
| 10 | POST | `/api/qa` | 是 | 问答（一次性返回） |
| 11 | POST | `/api/qa/stream` | 是 | 问答（SSE 流式） |
| 12 | GET | `/api/qa/stream/{streamId}` | 是 | 断线续传 |
| 13 | GET | `/api/metrics/summary` | 是 | 运行指标聚合 |
| 14 | GET | `/health/live` | 否 | 存活探针 |
| 15 | GET | `/health`、`/health/ready` | 否 | 就绪探针（含数据库） |

共 15 个处理方法、16 条路径（`/health` 与 `/health/ready` 共用同一方法）。

---

## 3. 认证

### 3.1 POST /api/auth/register

```json
{ "username": "alice", "password": "s3cret-pass" }
```

| 字段 | 约束 |
|---|---|
| `username` | 3–32 位，仅 `A-Za-z0-9_` |
| `password` | 8–64 **字符**；UTF-8 编码后不得超过 72 **字节**（BCrypt 硬上限） |

响应 200：

```json
{
  "code": 0,
  "message": "ok",
  "data": { "token": "<jwt>", "tokenType": "Bearer", "expiresInSeconds": 1800, "username": "alice", "role": "USER" }
}
```

同时下发 `Set-Cookie: refresh_token=...; HttpOnly; SameSite=Strict; Path=/api/auth; Max-Age=604800`。

错误：`400` 校验失败、密码超 72 字节；`409` 用户名已被占用。

> 注册成功直接返回令牌，省掉「注册后再登录」一次往返。

### 3.2 POST /api/auth/login

请求体同注册。响应同注册。

错误：`400` 密码超 72 字节；`401` 用户名或密码错误；`429` 由登录限流器触发（见 `LoginAttemptLimiter`）。

> 用户不存在时也走一次 BCrypt 比对（对固定哈希），避免用响应耗时判断用户名是否存在。

### 3.3 POST /api/auth/refresh

无请求体，凭 cookie。响应同注册，并轮换 cookie。

错误：`401` cookie 缺失或已失效（不返回 400 —— 对客户端来说「没有会话」和「会话失效」是同一种处理）。

> 刷新令牌一次性使用：旧令牌立即作废，复用旧令牌会连带吊销整个令牌族。

### 3.4 POST /api/auth/logout

无请求体，凭 cookie。

```json
{ "code": 0, "message": "ok", "data": { "loggedOut": true } }
```

幂等：cookie 不存在也返回 200，并下发一个 `Max-Age=0` 的同名 cookie 让浏览器立刻丢弃。

---

## 4. 文档

### 4.1 POST /api/documents

`multipart/form-data`，字段名 `file`。

支持扩展名来自 `ParserRegistry`，当前为 `txt` / `md` / `markdown` / `docx` / `pdf`（校验与解析共用同一份来源，不会出现「能传进来但解析不了」）。

响应 200：

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 12,
    "originalName": "技术方案.docx",
    "sha256": "9f2c…",
    "fileSize": 184320,
    "status": "UPLOADED",
    "createdAt": "2026-11-18T15:20:11"
  }
}
```

错误：`400` 空文件／类型不支持／超过 50MB；`409` 同租户内已存在相同 sha256 的文件；`413` 被 Spring 提前拦截。

> 上传只落盘 + 落库，**不等解析**：状态写 `UPLOADED` 后立即返回，解析由后台线程池异步触发。

### 4.2 GET /api/documents/{id}

响应：`DocumentView`（字段同上）。

错误：`404` 不存在或不属于本租户。

> 注意 `DocumentView` 不包含 `failReason`，失败原因目前只存在库里，接口拿不到（见「已知缺口」）。

### 4.3 GET /api/documents

| 查询参数 | 默认 | 说明 |
|---|---|---|
| `page` | 1 | 从 1 开始，小于 1 按 1 |
| `size` | 50 | 上限 200 |
| `status` | 无 | 精确匹配，取值见状态机 |

响应：分页信封，`items` 为 `DocumentView[]`。

### 4.4 POST /api/documents/{id}/ingest

无请求体。**同步**执行解析 + 切片，替换该文档已有切片。

```json
{ "code": 0, "message": "ok", "data": { "documentId": 12, "chunkCount": 37, "status": "CHUNKED" } }
```

错误：`404` 文档不存在；`500` 解析结果为空（空文件、纯图片扫描件）／存储文件读取失败。

> 上传后会自动异步触发一次；这个接口用于**重跑** —— 改了切片参数或上次失败想重试。返回值就是真实片数，不是「已受理」。

### 4.5 POST /api/documents/{id}/vectorize

无请求体。**同步**调用 DashScope 向量化该文档全部切片。

```json
{ "code": 0, "message": "ok", "data": { "documentId": 12, "chunkCount": 37, "totalTokens": 12480 } }
```

错误：`404` 文档不存在；`400` 文档没有切片（未 ingest）；`503` 向量化服务不可用。

同步返回用量是刻意的：向量化是唯一按 token 计费的步骤，只回「已提交」没法核对成本。

---

## 5. 问答

### 5.1 POST /api/qa

```json
{ "question": "混合检索的 recall@5 是多少？" }
```

`question` 必填，最长 500 字。

响应 200：

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "question": "混合检索的 recall@5 是多少？",
    "status": "ANSWERED",
    "answer": "混合检索的 recall@5 是 1.0000[E1]。",
    "citations": [
      {
        "label": "E1",
        "chunkId": 3021,
        "documentId": 12,
        "documentTitle": "eval-baseline",
        "sectionPath": "2. 检索效果 > 2.1 混合召回",
        "pageStart": 3,
        "pageEnd": 3,
        "charStart": 1840,
        "charEnd": 1912,
        "content": "混合（RRF k=60，线上用这档） recall@5 1.0000 …"
      }
    ],
    "reason": null,
    "promptTokens": 1832,
    "completionTokens": 96,
    "retrievalMillis": 84,
    "answerMillis": 2310
  }
}
```

| `status` | 含义 | HTTP |
|---|---|---|
| `ANSWERED` | 正常作答 | 200 |
| `REFUSED` | 材料不足或证据矛盾，正常业务结果 | 200 |
| `FAILED` | 检索两路都挂、模型调用失败或自检不可用 | 503（转成错误响应） |

自检结果格式错误时会额外校验一次相同材料与句子，仍不可用时返回“答案校验暂时不可用，未能生成定稿”，流式和非流式文案一致。
`reason` 仅在拒答时非空，取值来自 `EvidenceEvaluator.Reason`（如 `CONTRADICTORY_EVIDENCE`）。

> `QaAnswer` 内部的 `gate` / `verdict` / `unknownLabels` / `degraded` **未暴露**到响应体，只用于内部评估与日志。

### 5.2 POST /api/qa/stream

请求体同 5.1，响应为 `text/event-stream`。连接最长挂起 180 秒。

| event | data | 说明 |
|---|---|---|
| `open` | `{"streamId":"..."}` | 建立连接，给出可续传的流 ID |
| `delta` | `{"text":"增量"}` | 生成中的增量，未定稿，可能被自检删改 |
| `final` | `QaResponse` | 自检后的定稿答案与引用 |
| `error` | `{"message":"...","retryable":true}` | 失败；`retryable` 由本次问答故障的性质决定 |
| `replay-end` | `{"streamId":"..."}` | 仅续传接口发出，见 5.3 |

`open`、`delta`、`final`、`error` 均带 `id:`，从 1 递增。`replay-end` 为续传控制事件，不占序号。

**为什么 delta 和 final 都推**：只推定稿等于放弃流式的意义（生成几秒、自检还要一两秒）；只推 delta 又会让被删掉的句子留在屏幕上。两段式是同时满足体感与可溯源的折中。

**客户端注意**：`EventSource` 无法自定义请求头，带不了 `Authorization`。前端 `api.js` 的 `askStream` 是手写的 `fetch` + `ReadableStream` 解析（`parseFrame`），不要改用 `EventSource`。

### 5.3 GET /api/qa/stream/{streamId}

| 查询参数 | 默认 | 说明 |
|---|---|---|
| `lastEventId` | 0 | 补齐该 id 之后的事件 |

回放缓冲里剩余的事件。原连接中断后，服务端仍会完成同一次生成与自检。若任务仍在执行，补完历史后追加一个 `replay-end` 事件并关闭连接，前端继续携带最新事件 ID 请求原流，直到收到 `final` 或 `error`。

仅创建原流的用户且租户一致时可续传。未知、过期或非本人流 ID 返回 `404`，负数 `lastEventId` 返回 `400`。已完成流的缓冲保留五分钟。

实例内最多保留 256 条流，每条保留最多 2000 个普通事件及终态事件，每分钟清理过期缓冲。容量满时提交新流返回 `503`。原连接断开仍可能产生模型费用，且重启与跨实例请求无法续传。

---

## 6. 指标

### 6.1 GET /api/metrics/summary

| 查询参数 | 默认 | 说明 |
|---|---|---|
| `days` | 7 | 统计窗口，取 1–90，越界自动夹紧 |

响应 `data` 字段（全部为窗口内聚合值，按租户过滤）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `days` | int | 生效的窗口天数 |
| `total` / `answered` / `refused` / `failed` | long | 提问总数与三态计数 |
| `refusalRate` / `failureRate` | double | 拒答率、失败率 |
| `p50RetrievalMs` / `p95RetrievalMs` | double | 检索耗时中位/95 分位 |
| `p50AnswerMs` / `p95AnswerMs` | double | 回答耗时（生成与自检合计）中位/95 分位 |
| `generationPromptTokens` / `generationCompletionTokens` | long | 生成侧 token |
| `checkPromptTokens` / `checkCompletionTokens` | long | 逐句自检侧 token |
| `checkedQuestions` / `checkFailedQuestions` | long | 已记录的自检题数及最终自检失败题数 |
| `checkRetriedQuestions` / `checkRecoveredQuestions` | long | 格式恢复重试题数及恢复成功题数 |
| `checkInvalidOutputQuestions` / `checkInvalidIndexQuestions` | long | 出现格式异常及其中出现序号异常的题数 |
| `checkFailureRate` / `checkRetrySuccessRate` | double | 最终失败 / 已自检、恢复成功 / 已重试 |
| `disconnectedStreamQuestions` / `disconnectedStreamTokens` | long | 初始连接提前断开的题数及这些题的全程 token（含断线前） |
| `totalTokens` | long | 两侧合计 |
| `avgCitations` | double | 平均引用数 |
| `estimatedCostYuan` / `avgCostPerQuestionYuan` | double | 估算成本（元） |

旧记录缺少尝试次数及断线状态，因此从相应的新指标分母中排除。自检 token 累计所有已返回用量的尝试。

---

## 7. 健康检查

### 7.1 GET /health/live

不查数据库，只证明进程活着。

```json
{ "code": 0, "message": "ok", "data": { "status": "UP", "time": "2026-11-18T15:20:11" } }
```

### 7.2 GET /health、GET /health/ready

执行 `SELECT 1`：

```json
{ "code": 0, "message": "ok", "data": { "status": "UP", "db": "UP", "time": "2026-11-18T15:20:11" } }
```

数据库不可用时返回 **503** 且信封为错误结构：`{ "code": 503, "message": "数据库不可用", "data": null }`。

> 探针必须免鉴权：编排器不会带令牌，401 会被读成「不健康」。

---

## 8. 文档状态机

```
UPLOADED --(ingest 开始)--> PARSING --(成功)--> CHUNKED --(vectorize)--> READY
                                     \--(失败)--> FAILED
```

`FAILED` 时 `fail_reason` 记录原因；重新 ingest 成功会显式清空它（用专门的 UPDATE 语句，因为 MyBatis-Plus 的 `updateById` 会跳过 null 字段，清不掉旧原因）。

`EMBEDDING` 在 `DocumentEntity` 的注释里声明了，但当前没有代码写入 —— 向量化直接从 `CHUNKED` 跳到 `READY`。

进程被强杀时文档会卡在 `PARSING`：`IngestTrigger` 在启动时扫描「停在 `UPLOADED`/`PARSING` 且超过 N 分钟未更新」的记录重新入队。

---

## 9. 与前端 `api.js` 的映射

| `api.js` 方法 | 后端端点 |
|---|---|
| `register` / `login` | `/api/auth/register` / `/login` |
| `logout` | `/api/auth/logout`（用裸 `fetch`，为的是带上 cookie） |
| `tryRefresh` | `/api/auth/refresh` |
| `listDocuments` | `GET /api/documents` |
| `upload` | `POST /api/documents` |
| `ingest` | `POST /api/documents/{id}/ingest` |
| `vectorize` | `POST /api/documents/{id}/vectorize` |
| `ask` | `POST /api/qa` |
| `askStream` | `POST /api/qa/stream` + `GET /api/qa/stream/{streamId}` |
| `metricsSummary` | `GET /api/metrics/summary` |

前端未封装 `GET /api/documents/{id}`（视图层不需要单查）。

---

## 10. 已知缺口

1. **没有 OpenAPI 规范**：pom 里没有 springdoc/swagger，本文档是手写的。改接口时容易漏改文档，没有契约测试守着。
2. **没有删除接口**：全项目零个 `@DeleteMapping`。`LocalFileStorage.delete()` 当前用于清理上传失败时的独立文件。
3. **`failReason` 不可见**：`DocumentView` 只暴露 6 个字段，前端看不到解析失败原因，只能看到 `status=FAILED`。
4. **流缓冲保存在内存**：服务重启会丢失尚未被客户端收取的问答事件。
