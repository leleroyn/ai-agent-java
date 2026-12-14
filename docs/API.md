# ai-agent-java 接口文档

自然语言任务接口：外部系统提交一段自然语言指令，服务端用 LLM Agent 执行（可调用 shell / 读写文件 / 待办等工具），返回结构化 JSON 结果。

- **Base URL**：`http://<host>:8080/api/v1/agent`
- **请求/响应**：`Content-Type: application/json`
- **字符编码**：UTF-8。含中文的指令请确保请求体以 UTF-8 发送，否则会返回 `code=1001` + `request body must be valid JSON`。
- **HTTP 状态码不承载业务语义**：所有业务结果（包括参数错误、任务不存在、不可取消）一律返回 **HTTP 200**，结果看响应体的 `code`。两个例外：未捕获的服务内部故障返回 HTTP 500（以便告警）；访问不存在/已下线的接口返回 HTTP 404 + `code=1002`，便于区分“路由不存在”与“服务故障”。
- **鉴权**：**当前无鉴权**。工具包含 shell，等于把远程命令执行暴露在网络上，请勿直连不可信网络。

---

## 1. 响应信封

所有接口返回同一个结构：

```json
{ "code": 0, "message": "...", "data": { } }
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `code` | int | **0 表示成功**，非 0 为各类失败。见下表 |
| `message` | string | 失败原因或补充说明；成功且无内容时该键不出现 |
| `data` | object / array | 业务数据；失败时该键不出现 |

> 值为 null 的字段一律省略（non-null 序列化），解析时不要把任何字段当作必然存在。

### 数字码表

| code | 含义 | 出现的接口 | 调用方该怎么做 |
|---|---|---|---|
| `0` | 成功 | 全部 | 读 `data` |
| `1001` | 请求不合法：字段为空/超长、taskId 格式非法、model profile 不存在、JSON 解析失败 | `POST /task` | 修正请求后重发，**勿原样重试** |
| `1002` | 接口不存在（路径无对应处理器，如已下线或拼错的接口；伴随 HTTP 404） | 任意 | 检查请求路径 |
| `2001` | 任务不存在 | `GET /task/{id}`、`DELETE /task/{id}` | 检查 taskId |
| `2002` | 任务已是终态，无法取消 | `DELETE /task/{id}` | 无需处理，`message` 会给出当前状态 |
| `2003` | 定时任务不存在 | `GET /schedule/{id}`、`GET /schedule/{id}/history`、`PUT /schedule/{id}`、`DELETE /schedule/{id}` | 检查 scheduleId |
| `2004` | 定时任务已是终态，无法取消 | `DELETE /schedule/{id}` | 无需处理，`message` 给出当前状态 |
| `2005` | 定时任务正在 `firing`，本轮快照已定，无法编辑 | `PUT /schedule/{id}` | 无需处理，`message` 给出当前状态；等这一轮 `firing` 结束再改 |
| `3001` | 队列积压超过 `agent.execution.max-queued-tasks`（默认 1000） | `POST /task` | 退避后重试 |
| `9999` | 服务内部错误（同时 HTTP 500） | 全部 | 告警 + 退避重试 |

### 关键区分：接口成功 ≠ 任务成功

任务执行失败是**业务结果**，不是接口失败。查询一个失败的任务会得到 `code=0`，失败详情在 `data` 里：

```json
{ "code": 0, "data": { "taskId": "x", "status": "failed", "error": { "code": "AGENT_TIMEOUT", "...": "..." } } }
```

判断任务是否成功，只看 `data.status`，不要看 `code`（`code` 只说明这次调用本身成没成）。

---

## 2. 任务状态机

```
        POST /task              worker 领取                执行结束
accepted ────────────────► running ────────────────► completed
    │                          │
    │                          ├── 超时/异常 ─────────► failed
    └──── DELETE /task ────────┴── DELETE ────────────► cancelled
```

| status | 含义 | 终态 |
|---|---|---|
| `accepted` | 已入队，等待 worker 领取 | 否 |
| `running` | 正在执行 | 否 |
| `completed` | 执行成功 | 是 |
| `failed` | 执行失败，`data.error` 有详情 | 是 |
| `cancelled` | 被取消 | 是 |

队列存于 MySQL（`agent_task` 表），不在内存里：进程重启后 `accepted` 任务会被重新领取，执行中被中断的任务在租约到期后也会自动重跑。

认领顺序不是纯 FIFO：`options.sync=true` 的任务排在普通任务前面（`sync_requested DESC, created_at ASC`），因为调用方正阻塞在 HTTP 里等结果，异步批量任务多等一轮无感。同一优先级内仍按提交先后。

老库升级需手动执行 `db/migration-005-sync-priority.sql`（新增 `sync_requested` 列）与 `db/migration-007-tool-call-table.sql`（新增 `agent_tool_call` 表：工具调用链），新装由 `schema.sql` 直接带上。

> 工具调用链写在**独立的表**里（任务 : 调用 = 一对多，一条调用一行），不掺进任务行的终态写入：老库没执行 migration-007 时任务照跑、结果照写，只是响应里没有 `tools`。

---

## 3. 提交任务

`POST /task`

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `instruction` | string | 是 | 自然语言指令，≤ 32768 字符 |
| `taskId` | string | 否 | 幂等键，缺省由服务端生成。必须匹配 `[A-Za-z0-9][A-Za-z0-9._+-]{0,63}`，不得含路径分隔符（它会作为工作目录名） |
| `outputSchema` | object | 否 | JSON Schema。提供则强制返回符合该 schema 的 JSON 到 `data.result`；不提供则自由文本放 `data.resultText` |
| `skills` | string[] | 否 | 指定启用的技能名（见 `GET /skills`，大小写敏感）。不提供＝所有已安装技能可见；提供则这些技能正文被直接注入并强制生效。未安装的名字被忽略并记 WARN（不报错）。≤ 8 个 |
| `model` | string | 否 | 主模型 profile（`flash` / `pro`，具体端点由部署配置）。不提供＝用默认（`agent.default-model`，当前 `flash`）；填未知 profile 名返回 `code=1001`，不静默回落。 |
| `options.sync` | boolean | 否 | true＝阻塞等到终态；false（默认）＝立即返回，由调用方轮询。true 时 PDF 来源只取首尾各 5 页（见 DESIGN §11） |
| `options.timeoutSeconds` | int | 否 | **只对 `sync=true` 生效**：本次阻塞调用愿意等的秒数，缺省 120，夹到上限。**异步（`sync=false` 或省略）忽略本值**，执行预算＝`agent.execution.max-timeout-seconds`（`AGENT_MAX_TIMEOUT`），调用方传什么都一样。计时从 worker 领取任务开始，不含排队 |
| `metadata` | object | 否 | 业务上下文，服务端不解释，会**原样回显**（含嵌套结构）于所有响应。≤ 8192 字符 |
| `callbackUrl` | string | 否 | 任务终态后服务端 POST JSON 到该地址。必须以 `http://` 或 `https://` 开头，≤ 1024 字符。投递结果记录在数据库 `callback_status` 列（见 §3A） |

### 3.1 异步提交（推荐）

```bash
curl -X POST http://localhost:8080/api/v1/agent/task \
  -H 'Content-Type: application/json; charset=utf-8' \
  --data-binary @task.json
```

```json
// task.json
{
  "taskId": "demo-async-1",
  "instruction": "从这句话里提取张伟的信息：张伟今年34岁，李娜今年28岁。只返回张伟。",
  "outputSchema": {
    "type": "object",
    "properties": { "name": { "type": "string" }, "age": { "type": "integer" } },
    "required": ["name", "age"]
  },
  "metadata": { "orderId": "A20260917" }
}
```
<!-- 异步提交不发 options.timeoutSeconds：服务端忽略它，异步预算＝AGENT_MAX_TIMEOUT -->

响应（HTTP 200）：

```json
{
  "code": 0,
  "data": {
    "taskId": "demo-async-1",
    "status": "accepted",
    "metadata": { "orderId": "A20260917" },
    "createdAt": "2026-09-17T14:36:59.823Z"
  }
}
```

### 3.2 提交成功怎么判断，以及幂等

**`code=0` 就表示提交成功**：这个 `taskId` 的任务已经在系统里了，`data.status` 告诉你它到哪一步。没有额外字段，结果只看 `code` 一处。

重复提交同一个 `taskId` **不会重跑任务**，而是直接返回它的当前状态，同样是 `code=0`：

```json
// 重复提交时任务还在跑 → 拿到当前进展
{ "code": 0, "data": { "taskId": "idem-1", "status": "accepted", "createdAt": "..." } }

// 重复提交时任务已完成 → 直接拿到结果，不用另外再查一次
{
  "code": 0,
  "data": {
    "taskId": "idem-1",
    "status": "completed",
    "resultText": "ok",
    "usage": { "inputTokens": 1943, "outputTokens": 2, "totalTokens": 1945 },
    "durationMs": 7829
  }
}
```

这是有意把 `taskId` 的语义定成「**确保这个任务存在，并告诉我它的状态**」：你要的结果（任务在跑、或结果已就绪）两种情况下都拿到了，所以不需要区分“这次是不是我新建的”。

实际好处：**提交请求可以无条件重试**。网络超时、响应丢失、客户端崩溃后重发，都不会造成重复执行；重发后你得到的是同一个任务的真实状态或结果。

### 3.3 同步提交

带 `"options": { "sync": true, "timeoutSeconds": 90 }`。

**同步请求对 PDF 只取首尾各 5 页**：调用方在阻塞等结果，72 页扫描件光 OCR 就要 180-300s，必然顶到超时。
文件在下载到任务目录时就地裁剪，之后所有工具（抽取、理解、印章、发票）看到的都是裁过的文件；
返回的 `resultText` 里找不到某字段时，写 `null`，含义是「首尾这些页里没有」，不是「全文没有」。
页数不超过 10 的 PDF 不受影响，异步请求也不裁剪。实测同一份 72 页扫描件：同步 24.4s、异步 207.7s，字段结论一致。

跑完返回（HTTP 200）：

```json
{
  "code": 0,
  "data": {
    "taskId": "v2-sync-1",
    "status": "completed",
    "resultText": "ok",
    "usage": { "inputTokens": 1945, "outputTokens": 2, "totalTokens": 1947 },
    "createdAt": "2026-09-17T14:13:00.685Z",
    "startedAt": "2026-09-17T14:13:00.831Z",
    "completedAt": "2026-09-17T14:13:08.252Z",
    "durationMs": 7418
  }
}
```

**预算内没跑完，`code` 仍是 0**，`data.status` 为非终态即表示仍在执行，请改用 `GET /task/{id}` 轮询同一 id：

```json
{
  "code": 0,
  "data": {
    "taskId": "v2-sync-2",
    "status": "running",
    "createdAt": "2026-09-17T14:13:08.345Z",
    "startedAt": "2026-09-17T14:13:08.535Z"
  }
}
```

### 3.4 结构化输出

带 `outputSchema` 且成功时，`data.result` 是解析后的 JSON 对象（真实响应）：

```json
{
  "code": 0,
  "data": {
    "taskId": "dbq-sync-1",
    "status": "completed",
    "result": { "name": "张伟", "age": 34 },
    "resultText": "{\"name\":\"张伟\",\"age\":34}",
    "usage": { "inputTokens": 1929, "outputTokens": 38, "totalTokens": 1967 },
    "durationMs": 8807
  }
}
```

### 3.5 失败响应示例

```json
// 指令为空
{ "code": 1001, "message": "instruction must not be blank" }

// taskId 含路径穿越
{ "code": 1001, "message": "taskId must match [A-Za-z0-9][A-Za-z0-9._+-]{0,63} and must not contain path separators" }

// JSON 不合法 / 非 UTF-8
{ "code": 1001, "message": "request body must be valid JSON" }

// 队列积压超阈值
{ "code": 3001, "message": "queue depth exceeds agent.execution.max-queued-tasks (1000)" }
```

---

## 3A. 回调通知

任务到达终态（`completed` / `failed` / `cancelled`）后，服务端向 `callbackUrl` 发一次 HTTP POST。

### 请求特征

| 项 | 值 |
|---|---|
| 方法 | POST |
| Content-Type | `application/json; charset=utf-8` |
| 超时 | 10 秒（连接+读取） |
| 重定向 | 不跟随 |
| 重试 | 无（失败不自动重试，由补偿机制或手动触发） |

### 回调 Body

**与 `GET /task/{taskId}` 响应结构完全一致**（同样的信封 + 同样的 `data`，含 §4.1 的 `tools`）：

```json
{
  "code": 0,
  "data": {
    "taskId": "6a86f6d7...",
    "status": "completed",
    "resultText": "1 + 1 = 2",
    "result": {"name":"张伟","age":34},
    "metadata": {"orderId":"A20260917"},
    "usage": {"inputTokens":4759,"outputTokens":9,"totalTokens":4768},
    "createdAt": "2026-09-23T15:20:56.644Z",
    "startedAt": "2026-09-23T15:20:57.799Z",
    "completedAt": "2026-09-23T15:21:08.471Z",
    "durationMs": 10662
  }
}
```

失败时：
```json
{
  "code": 0,
  "data": {
    "taskId": "abc123",
    "status": "failed",
    "error": {"code":"AGENT_TIMEOUT","message":"exceeded 180s budget","retryable":true},
    "metadata": {"orderId":"A20260917"},
    "createdAt": "2026-09-23T15:20:56.644Z",
    "startedAt": "2026-09-23T15:20:57.799Z",
    "completedAt": "2026-09-23T15:23:57.800Z",
    "durationMs": 180001
  }
}
```

接收方用同一套解析逻辑即可处理回调和查询结果。

### 接收方要求

- 返回 **HTTP 2xx** 表示接收成功，服务端记录 `callback_status='success'`
- 非 2xx / 超时 / 连接失败 → `callback_status='failed'`

### 手动重推

数据库 `agent_task` 表的 `callback_status` 列控制投递状态：

| callback_status | 含义 |
|---|---|
| `NULL` | 未配置回调 |
| `success` | 已投递成功 |
| `failed` | 投递失败 |
| `pending` | 等待投递（系统每 30 秒扫描一次） |
| `delivering` | 投递中（内部抢占状态） |

**重推操作**：把状态改回 `pending`，系统自动补偿投递：

```sql
-- 重推单个任务
UPDATE agent_task SET callback_status='pending' WHERE task_id='xxx';

-- 批量重推所有失败的
UPDATE agent_task SET callback_status='pending'
  WHERE callback_status='failed' AND callback_url IS NOT NULL;
```

### 多实例安全

多个服务实例同时补偿时，通过 `UPDATE ... WHERE callback_status='pending'` 条件更新抢占，只有一个实例能拿到 `affected=1` 并执行投递，不会重复推送。

---

## 4. 查询任务

`GET /task/{taskId}`

成功（HTTP 200）：

```json
{
  "code": 0,
  "data": {
    "taskId": "v2-a1",
    "status": "completed",
    "resultText": "ok",
    "usage": { "inputTokens": 1944, "outputTokens": 2, "totalTokens": 1946 },
    "createdAt": "2026-09-17T14:10:21.189Z",
    "startedAt": "2026-09-17T14:10:22.803Z",
    "completedAt": "2026-09-17T14:10:31.698Z",
    "durationMs": 8889
  }
}
```

任务不存在（HTTP **200**，靠 code 区分，且现在带有明确原因）：

```json
{ "code": 2001, "message": "task not found: nope-xyz" }
```

`data` 字段说明：

| 字段 | 说明 |
|---|---|
| `status` | 任务状态，见 §2。**判断成功与否看它** |
| `metadata` | 提交时传的业务上下文原样回显；没传则无此键 |
| `result` | 结构化结果，仅当提交时给了 `outputSchema` 且成功 |
| `resultText` | 最终文本；有 schema 时是 JSON 字符串，无 schema 时是自由文本 |
| `error` | 仅 `status=failed` 时有值：`{code, message, retryable}` |
| `usage` | token 用量；未跑完时可能不存在 |
| `tools` | 这一趟调用的工具链**数组**，一条调用一个元素，见 §4.1；一条都没调 / 未采集时无此键 |
| `createdAt`/`startedAt`/`completedAt` | UTC ISO-8601，入库精度毫秒 |
| `durationMs` | 纯执行耗时，不含排队 |

任务执行失败的响应（`code` 仍为 0）：

```json
{
  "code": 0,
  "data": {
    "taskId": "doc-fail-1",
    "status": "failed",
    "error": {
      "code": "AGENT_TIMEOUT",
      "message": "agent exceeded budget of 1s",
      "retryable": true
    },
    "createdAt": "2026-09-17T13:12:27.246Z",
    "startedAt": "2026-09-17T13:12:27.818Z",
    "completedAt": "2026-09-17T13:12:33.076Z",
    "durationMs": 1566
  }
}
```

**轮询建议**：1–2 秒起步，指数退避到 5 秒。任务通常 5–30 秒完成，多轮工具调用可能到分钟级。

### 4.1 `tools`：工具调用链

任务详情里能看到模型这一趟**按顺序**调了哪些工具、参数是什么、每次多久、成功还是失败。它是数组，
**一次调用一个元素**（库里的 `agent_tool_call` 就是一行一次调用，任务 : 调用 = 一对多）：

```json
"tools": [
  { "seq": 1, "tool": "load_skill_through_path", "args": "{\"skill\":\"seal-recognition\"}", "atMs": 1420, "ms": 310, "state": "success" },
  { "seq": 2, "tool": "execute_shell_command", "args": "{\"command\":\"ips seal src/stamp.png\"}", "atMs": 4980, "ms": 6120, "state": "success" },
  { "seq": 3, "tool": "understand_document", "args": "{\"sources\":\"src/stamp.png\"}", "atMs": 12400, "ms": 830, "state": "error" }
]
```

| 字段 | 说明 |
|---|---|
| `seq` | 调用序号，从 1 开始 |
| `tool` | 工具名 |
| `args` | 参数，JSON **字符串**（按 `agent.trace.max-args-chars` 截断）；关闭采集时该键不出现 |
| `atMs` | 距任务开始的毫秒 |
| `ms` | 本次调用耗时（毫秒）；调用没等到结果就被中断时该键不出现 |
| `state` | `success` / `error` / `denied` / `interrupted`；任务被取消时未收尾的调用记 `interrupted` |

- 记的是**调用事实**，不含返回值：结果本身在 `result` / `resultText`，OCR 中间产物在任务目录里（`delete-workspace-on-finish=false` 时保留）。
- 一条工具都没调时**没有** `tools` 键（不是空数组）。
- 任务重试过（租约到期被重新领取）时返回的是**最近一次运行**的链；之前每次运行的链按 `attempt` 留在表里，查表看得到。
- 超出 `agent.trace.max-entries` 的调用不入库，数组长度最多到它；真实调用次数在服务端日志的 `toolCalls=`。
- 采集开关与截断上限见 §10；表由 `db/migration-007-tool-call-table.sql` 建（见 §2）。老库没建表时任务照跑、结果照写，只是没有 `tools`。
- 工具名里的 `execute_shell_command` 就是模型在跑镜像内置的 `ips` CLI（§6.2），`args.command` 是它执行的完整命令。

---

## 5. 取消任务

`DELETE /task/{taskId}`

取消成功返回**取消后的任务**，不用再补一次查询（HTTP 200）：

```json
{
  "code": 0,
  "data": {
    "taskId": "v2-cancel-1",
    "status": "cancelled",
    "createdAt": "2026-09-17T14:12:15.386Z",
    "startedAt": "2026-09-17T14:12:18.409Z",
    "completedAt": "2026-09-17T14:12:22.929Z"
  }
}
```

任务已终态：

```json
{ "code": 2002, "message": "task is already terminal, nothing to cancel (status=completed)" }
```

任务不存在：

```json
{ "code": 2001, "message": "task not found: nope-xyz" }
```

取消语义：

- **排队中**的任务不会再执行。
- **执行中**的任务：由本实例执行则立即中断线程；由其他实例执行只能标记取消——那一轮仍会跑完，但结果写不进去（终态写入受 `status <> 'cancelled'` 保护）。

---

## 5A. 定时任务

按指定时间触发一个**完整的 agent 任务**（指令 / schema / 技能 / 模型 / metadata / 回调与 `POST /task` 完全同构）。到点后由服务端按原样提交进普通任务队列，**执行、租约、重试、回调全部复用 §2–§4 的链路**，不另起一套执行器。

接口：

```
POST   /api/v1/agent/schedule           创建定时任务
GET    /api/v1/agent/schedule           列出最近任务（?limit=50，上限 200）
GET    /api/v1/agent/schedule/history   触发历史（跨任务，?limit=50，上限 200）
GET    /api/v1/agent/schedule/{id}      查询单个定时任务
GET    /api/v1/agent/schedule/{id}/history  某个定时任务的触发历史（?limit=50）
PUT    /api/v1/agent/schedule/{id}      编辑（仅 active 可编辑：描述 / 触发规则 / 任务内容）
DELETE /api/v1/agent/schedule/{id}      取消（仅 active 可取消）
```

### 创建：一次性（triggerType=once）

```bash
curl -X POST http://localhost:8080/api/v1/agent/schedule \
  -H 'Content-Type: application/json; charset=utf-8' \
  -d '{
    "scheduleId": "report-1231",
    "triggerType": "once",
    "fireAt": "2026-12-31T09:30:00",
    "timezone": "Asia/Shanghai",
    "instruction": "汇总本周销售数据，输出 JSON",
    "outputSchema": { "type": "object", "properties": { "total": { "type": "number" } } },
    "metadata": { "orderId": "A20261231" },
    "callbackUrl": "http://my-service/hook"
  }'
```

### 创建：周期（triggerType=cron）

```json
{
  "scheduleId": "daily-0830",
  "triggerType": "cron",
  "cron": "0 30 8 * * *",
  "timezone": "Asia/Shanghai",
  "instruction": "生成昨日日报"
}
```

`cron` 是 Spring 6 位表达式 `秒 分 时 日 月 周`；`fireAt` 是 ISO 本地日期时间 `yyyy-MM-ddTHH:mm:ss`，按 `timezone` 解释。`timezone` 用 IANA 时区名，缺省 `Asia/Shanghai`（`AGENT_SCHEDULE_TIMEZONE`）。

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `scheduleId` | string | 否 | 幂等键，重复创建返回已存在的行。≤ 34 字符，匹配 `[A-Za-z0-9][A-Za-z0-9._+-]{0,31}`（会据此派生 taskId，须留长度）。缺省自动生成 |
| `triggerType` | string | 是 | `once` 或 `cron` |
| `fireAt` | string | once 必填 | 触发墙钟时刻，如 `2026-12-31T09:30:00` |
| `cron` | string | cron 必填 | Spring 6 位 cron 表达式 |
| `timezone` | string | 否 | IANA 时区，缺省 `Asia/Shanghai` |
| `instruction` | string | 是 | 与 `POST /task` 同语义 |
| `outputSchema` / `skills` / `model` / `metadata` / `callbackUrl` | — | 否 | 与 `POST /task` 同语义，到点原样提交 |
| `description` | string | 否 | 给操作人看的一句话说明，≤ 256 字符。**纯元数据**：只落在 `agent_schedule.description`，不进任务快照、不出现在 `agent_task` 上 |

响应 `data` 是定时任务视图（`requestJson` 不回显，调用方自己持有）：

```json
{
  "code": 0,
  "data": {
    "scheduleId": "daily-0830",
    "status": "active",
    "triggerType": "cron",
    "description": "每天早上 8:30 生成昨日日报",
    "cron": "0 30 8 * * *",
    "timezone": "Asia/Shanghai",
    "nextFireAt": "2026-12-15T08:30:00",
    "fireCount": 0,
    "createdAt": "2026-12-14T14:05:00"
  }
}
```

### 编辑：PUT /api/v1/agent/schedule/{id}

**整条替换**可变部分：`description`、`triggerType`、`fireAt`/`cron`、`timezone` 与任务内容（`instruction` / `outputSchema` / `skills` / `model` / `metadata` / `callbackUrl`）。请求体与创建同构，`scheduleId` 从路径取、不可改（它是幂等键，派生 taskId 靠它）。

```bash
curl -X PUT http://localhost:8080/api/v1/agent/schedule/daily-0830 \
  -H 'Content-Type: application/json; charset=utf-8' \
  -d '{
    "description": "每天 09:00 生成日报并推给运营群",
    "triggerType": "cron",
    "cron": "0 0 9 * * *",
    "timezone": "Asia/Shanghai",
    "instruction": "生成昨日日报"
  }'
```

- **除 `firing` 外全部可编辑**：保存后可变列整条替换，并把该行 `status` 置回 `active`（清空 `error_message`）、按新规则重算 `next_fire_at`——已触发 / 已跳过 / 已结束 / 已取消的任务改完就重新按新规则触发，`fire_count` / `last_task_id` / 触发历史保留。`firing` 返回 `2005`：那一轮用的是扫描器认领前读到的快照，此刻改完本轮仍跑旧内容，直接拒绝比静默生效诚实。
- `once` 且 `fireAt` 已是过去时刻时，保存后该行会被扫描器立刻认领并按「错过窗口」标 `skipped`（`agent.schedule.miss-grace-seconds`，默认 60 秒）；要将来触发就把 `fireAt` 改成未来时刻。
- 校验与创建完全一致（cron 合法性、instruction 非空、schema 等），`next_fire_at` 按新规则**重算**并覆盖，`fire_count` / `last_task_id` / 触发历史**保留不动**。
- 编辑**不会**补跑：新算出的 `next_fire_at` 若已早于当前时间超过宽限期（`AGENT_SCHEDULE_GRACE`），按正常的「错过不补跑」处理（once 标 `skipped`，cron 直接滚到下一次）。
- 想让 once 改到新时刻：`fireAt` 必须填未来时间，填过去时间等于让它马上触发。

响应 `data` 是编辑后重读的定时任务视图。

### 状态机

| status | 含义 | 终态 |
|---|---|---|
| `active` | 等待到点（含 cron 两次触发之间） | 否 |
| `firing` | 某实例已认领，正在提交 | 否 |
| `fired` | once 已成功提交一次 | 是 |
| `skipped` | once 到点时已过宽限期（停机错过）或快照无效 | 是 |
| `ended` | cron 表达式已无后续触发时刻 | 是 |
| `cancelled` | 被 `DELETE` 取消 | 是 |

任务触发成功后，用 `data.lastTaskId` 调 `GET /task/{taskId}` 拿执行结果与调用链；配了 `callbackUrl` 的任务照 §3A 回调。

### 关键行为

- **不补跑**：服务停机期间错过的触发点（比当前时间早超过 `AGENT_SCHEDULE_GRACE`，默认 60 秒）不会补跑——once 标 `skipped`，cron 直接算下一次。调大 grace 可容忍开机时晚到几秒的触发。
- **多实例安全**：`active → firing` 条件更新保证同一时刻只有一个实例提交；派生的 taskId = `scheduleId + "-" + 触发时刻epochMilli` 是确定性的，重启重提交会被 `POST /task` 的幂等挡住，不会重复执行。
- **无同步等待**：定时任务强制 `options.sync=false`，提交瞬间返回；结果靠轮询或回调。
- **崩溃残留**：扫描器死在 `firing` 状态的行，超过 `AGENT_SCHEDULE_STALE_SECONDS`（默认 300）后被回退 `active` 重新提交（幂等保证不重跑）。
- **队列满**：到点时普通任务队列已满（`code=3001`），本轮推迟、下个扫描周期重试，不丢弃。

### 触发历史

每次**计划触发**留一行，落在 `agent_schedule_fire`。它和定义表上的 `lastTaskId` / `fireCount`（只保留最后一次）不同——这里能追溯每一次触发，**包括没成功的那些**。

```bash
curl 'http://localhost:8080/api/v1/agent/schedule/daily-0830/history?limit=20'
curl 'http://localhost:8080/api/v1/agent/schedule/history?limit=50'
```

`data` 是数组，按计划时刻倒序（跨任务视图按最后结论时刻倒序）：

```json
{
  "code": 0,
  "data": [
    {
      "scheduleId": "daily-0830",
      "dueAt": "2026-12-15T08:30:00",
      "taskId": "daily-0830-1765758600000",
      "outcome": "fired",
      "attempts": 1,
      "createdAt": "2026-12-15T08:30:01",
      "updatedAt": "2026-12-15T08:30:01",
      "taskStatus": "completed",
      "taskCompletedAt": "2026-12-15T08:31:12",
      "taskDurationMs": 71000
    }
  ]
}
```

| 字段 | 说明 |
|---|---|
| `dueAt` | 计划触发时刻（墙钟）；派生 taskId 的时间基准 |
| `outcome` | `fired` 成功提交 / `skipped` 停机错过或快照无效 / `ended` cron 无后续时刻 / `deferred` 队列满待重试 / `failed` 扫描异常 |
| `attempts` | 同一计划时刻被尝试的次数；队列满重试会累计 |
| `reason` | 跳过/延迟/失败原因；幂等重提交也会标注 |
| `taskId` | 实际提交出的任务 id；未提交时为 null |
| `taskStatus` / `taskCompletedAt` / `taskDurationMs` / `taskErrorMessage` | 实时 JOIN `agent_task` 带出的执行结果，未提交时为 null，不必再单独查 `/task/{taskId}` |
| `createdAt` / `updatedAt` | 首次尝试 / 最后一次结论时刻 |

`outcome=deferred` 的行会在后续扫描周期被覆盖成 `fired` 或 `skipped`，`attempts` 同步累加——历史保留的是**最终结论**，不是中间每次尝试的独立流水。

配置见 `AGENT_SCHEDULE_ENABLED` / `AGENT_SCHEDULE_SCAN_MS` / `AGENT_SCHEDULE_GRACE` / `AGENT_SCHEDULE_TIMEZONE` / `AGENT_SCHEDULE_STALE_SECONDS` / `AGENT_SCHEDULE_BATCH`。老库升级需依次执行 `db/migration-009-agent-schedule.sql`（定义表）、`db/migration-010-agent-schedule-fire.sql`（触发历史）与 `db/migration-011-agent-schedule-description.sql`（描述列），新装由 `schema.sql` 带上。

---

## 6. 已注册工具

`GET /tools`

返回**本项目自定义的工具**（不含框架内置的 shell / 读写文件 / 列目录 / todo），反映 `agent.tools.*` 的实时开关。运维用它确认自定义能力（系统时间 + 文档理解与抽取 + 印章/发票识别）是否开启。

默认开关全开时，返回 5 个自定义工具：

```json
{
  "code": 0,
  "data": [
    { "name": "extract_document_fields", "description": "文档结构化字段抽取（图片/PDF/TXT）……" },
    { "name": "get_system_time", "description": "获取服务器当前日期和时间……" },
    { "name": "understand_document", "description": "文档自由理解/问答（图片/PDF/TXT）……" }
  ]
}
```

说明：

- `name` 是模型调用时用的工具名，`description` 是用途说明——两者都取自**真正装配出来的工具 schema**，与运行时完全一致，不是另写的一份清单。
- 只列自定义工具：`get_system_time`、`understand_document`、`extract_document_fields`。印章 / 发票不在这里——它们是**技能**（`seal-recognition` / `invoice-recognition`，见 §7），靠镜像里的 `ips` CLI 完成，见 §6.2。框架内置的 `execute_shell_command`/`view_text_file`/`write_text_file`/`insert_text_file`/`list_directory`/`todo_write` **不在此列**。
- 列表随 `agent.tools.*` 开关变化：关掉某个开关（如 `AGENT_TOOL_DOCUMENT_EXTRACT=false`），对应自定义工具就不再出现；全部关掉时返回空数组。

### 6.1 `extract_document_fields` 的返回口径

工具结果是一个 JSON 字符串，形状固定：

```json
{"status":"complete","total_units":2,
 "results":[{"field":"签订日期","value":"2026年3月18日","units":[1]},
            {"field":"甲方","value":"中交二航局第一工程有限公司","units":[1],
             "alternates":[{"value":"中交二航局第一工程有限公司（盖章）","units":[2]}]}],
 "failed_units":[]}
```

- **每个请求的字段都恰好出现一条**；文档里确实没有时 `value` 是 JSON `null`、`units` 是空数组。这是服务端写死的口径，不是模型措辞——下游按 `value === null` 判缺失，不要匹配「未提及」这类文案。
- 有 `value=null` 且没有失败单元时，返回值额外带 `null_note`：全文已遍历、已按语义匹配过别名，**null 就是终局结论**。服务端同时拦住重复抽取——同一来源在一次任务里最多抽 3 次，超过直接拒绝、不重跑（实测模型会为一个 null 字段换 8 个字段名把同一来源抽 14 遍，2 页扫描件白跑 188s）。抽取类任务调一次即结束，**不得**用 `understand_document` 补 null 字段。
- `units` 含义：单个来源时＝文本块序号（按字符切块，不是页码）；多个来源时＝来源序号（按 `source` 里的顺序，从 1 起）。
- 同一字段抽到多个不同值时**不会**摊成多条互斥结果：`value` 是权威值（非占位符优先 → 出现次数多优先 → 首次出现更早优先），其余候选放进 `alternates`，各带自己的 `units`。这样下游不必再猜哪条算数、也不必换工具自查。
- 抽取器自己补出来的、未被请求的字段进 `extra`，不与 `results` 混在一起。
- `status`：`complete`＝所有单元都成功；`partial`＝有单元失败，失败单元在 `failed_units`。**OCR 缺页也算 partial**（此时另有 `partial_note` 说明缺了哪些来源，且不再带 `null_note`）。
- **图片的 null 字段会自动做一次图像视觉复核**：文本通道（OCR → 分块 → 文本模型）没取到值、且本次来源里有图片时，工具内部把**原始图像**送一次视觉模型，**只填空槽**——空槽＝`value=null` **以及「未提及」这类占位文案**（线上指令普遍写「未提及填未提及」，只认 null 的话补漏永远不触发），绝不覆盖文本通道已取到的真实值（视觉模型读长数字串不可靠，实测把 18 位统一社会信用代码读丢一位）。补出的值带 `"from":"vision"`、`units` 为空（证据在图像上，不在文本块里）；与文本通道不一致的视觉候选只进该字段的 `alternates`。返回值加 `vision_note` 写明这次补漏跑没跑、补出几个字段。补漏在**工具内部**完成，模型侧「调一次即终局、不得用 `understand_document` 补 null」的契约不变。视觉自己答「未提及」不算补到；`status=partial` 不补（OCR 缺页时对着整份图像补会出假阳性）；**PDF 与 TXT 不补**。图片按 `agent.vision.max-images` 分批，只在真有 null 时多花一次视觉调用，全字段命中的任务零额外开销。
- 抽取的主通道只有一条：图片/PDF 先 OCR 成文本（PDF 逐页识别、按页追加到 `.ocr/` 下的同名 `.txt`，每页前有 `--- 第 N 页 ---`），再按字符切块抽取。没有页型探测；上面那次视觉复核**只补空、不推翻**，不是视觉/OCR 双通道回退。
- OCR 原文只出现在任务目录的 `.ocr/` 子目录里：工具返回值不含该路径，全文也不常驻内存（按块读）。它在**整次任务内保留**，任务跑完由服务端删掉整个 `.ocr/`，原文不留盘。
- 一次任务内同一份内容只 OCR 一次：txt 文件名带内容的 SHA-256 前缀，文件已存在就直接复用（**仅限完整产物**，见下一条）（模型先抽 5 个字段再补抽 1 个时不会把 72 页重新识别一遍）。按来源字符串去重做不到这点——模型自己 `curl -o` 出来的本地副本和原 URL 是两个 key。**没有内存缓存**：工具实例不保存全文或结果副本，几十 MB 的扫描件文本不压在堆上。
- OCR 有页失败时不算「全文已遍历」：txt 里留一行 `--- 第 N 页 OCR 失败（该页内容缺失）---`，
  产物改名带 `-partial`（不参与复用，下次调用重跑），返回值改为 `status=partial` + `partial_note`、
  去掉 `null_note`。一页瞬时故障不能被宣告成「文档里没有这个字段」。
- 所有远程抓取（任务启动前的指令文件预处理、OCR 转文本、PDF 理解）都过同一个
  `agent.pdfs.ssrf-allowlist` 主机白名单（后缀匹配，留空=不限制）。
- **工具幂等**：`extract_document_fields` / `understand_document` 每次调用先查
  任务目录里的 `.ocr/calls.json`——同一工具 + 同一组参数（来源列表、字段列表都排序归一，「A B」与「B A」同一个 key）
  第二次调用**直接返回第一次的返回**，不重 OCR、不重跑模型、不再打接口。台账只存工具自己的结构化结论
  （超过 32000 字符就不存）。**计数与存结果是两件事**：以 `Error:` 开头的返回、以及所有来源都失败的
  返回（`status=error`）不存结果（接口抖动可以重试），但仍然计数，否则模型对着一个一直失败的来源会无限重试；
  OCR 全文、图片字节都不进台账也不进内存，
  任务目录删掉台账就没了，跨任务也不复用——它是重复调用闸，不是内容缓存。
  `understand_document` 另有硬闸：一次任务最多**真跑** 4 次，超了直接返回拒绝文案；
  `extract_document_fields` 用的是上面那条「同一来源最多抽 3 次」的闸。`get_system_time` 不参与幂等。
  印章/发票/身份证/营业执照走的是 §6.2 的 CLI，幂等靠 CLI 自己的结果缓存，不在这条台账里。

- 藏进子目录本身拦不住模型（`list_directory` 不过滤点开头目录，`view_text_file` 也不校验后缀），所以隔离靠不注册读文件的工具，见下一条。
- 想彻底断掉「模型换工具自查」，就把内置文件工具关掉：`AGENT_TOOL_READ=false`（同时去掉 `view_text_file` 和 `list_directory`）、必要时 `AGENT_TOOL_SHELL=false`。框架的权限规则只能按工具名 deny，做不到按路径，所以路径级隔离只能靠不注册工具。
- **不需要 §6.2 那几项识别时，shell 直接关（`AGENT_TOOL_SHELL=false`）**：框架的 shell 工具不截断输出，模型把一个大文件打到 stdout 会整篇灌进主模型上下文（实测 30MB PDF ≈ 13.7 万字符二进制），任务随即空转到 max-iters 无结果。
- **要保留 §6.2 的识别能力时，用逐段白名单收紧而不是关掉**：`AGENT_SHELL_ALLOWED=ips`。校验按 `; | & 换行` 拆段（引号内与反斜杠转义的分隔符**不算**分隔符，所以 `python3 -c "import requests; print(…)"` 只有一段、可执行文件是 `python3`），每段首个可执行文件都必须在白名单里，所以管道仍可用（`ips seal src/x.jpg | head -c 500` 会因为 `head` 不在名单而被拒，不是因为含管道）。这样 `cat`/`grep`/`head`/`python` 全都跑不了，shell 读不到本地文件内容——身份证/营业执照/发票三个技能要用 §6.2 那三条 `python3` 模板，就得写 `AGENT_SHELL_ALLOWED=ips,python3`；只写 `ips` 时技能正文自带退化跑法（去掉管道裸跑 `ips`、直接读 `ocr_text`，白名单只有 `ips` 也出正确字段，只是多两次被拒的调用）。黑名单 `AGENT_SHELL_DENIED` 同样逐段判，条目可以是裸名（`curl`，命中 `/usr/bin/curl`）或路径后缀（`native/ips`，命中绝对路径直调未包装的二进制），默认已含 `curl,wget,/opt/agent-cli/native/ips`。
- 白名单只掐 shell，且只看每段的**可执行文件**、不看参数——`ips seal src/x.jpg > /tmp/o.txt` 的重定向目标不在管控内。
- 白名单也管不到文件工具：`view_text_file`/`list_directory` 仍能读本任务目录内的文件（含 `.ocr/` 下的 OCR 全文），要一并断掉就设 `AGENT_TOOL_READ=false`。框架的权限规则只能按工具名 deny，做不到按路径。
- OCR 文本通道**只用于字段抽取**。`understand_document` 对 PDF 始终走视觉，因为 OCR 文本会丢掉版面与图形信息。
- **看图开关**：`agent.tools.document-understand-vision`（env `AGENT_TOOL_DOCUMENT_UNDERSTAND_VISION`，默认 `true`）。置 `false` 后 `understand_document` 不看图：图片/PDF 先 OCR 成文本（`.ocr/` 下同名 txt，与抽取共用同一份缓存），再交给 `agent.text-model` 问答，回答里逐来源标注「以下为 OCR 文本，看图功能未开启」。代价是丢掉版面与图形信息，「描述这张图」这类问题只能答图上印的字。`extract_document_fields` 的主通道（OCR 文本）不受本开关影响；它唯一的看图动作是图片 `value=null` 字段的视觉复核补漏，那一步受本开关控制（`false` = 不补漏）。视觉端点没有开关（原 `agent.vision.enabled` 已删：端点不可达时工具直接返回 Error）。
- `understand_document` **不暴露页范围**：PDF 按 `min(agent.pdfs.pages-per-call, agent.vision.max-images)` 页一批，服务端遍历全部页、每批问同一个问题，再用 `agent.text-model` 把各批归并成**一段**回答（批与批并发，`agent.pdfs.understand-parallelism` 默认 2，归并仍严格按批序）；图片来源超过 `max-images` 同样自动分批。TXT 超过一个文本块也一样分批归并。失败批次会在回答末尾列出，不会静默丢页——早先"超过单次上限就返回一段文案让模型自己用 `page_range` 分批"的做法已删掉，它把遍历全文的责任推给了模型，实测模型会为一个问题连开 5 次不同页范围。全批失败时返回串里带**真实根因**（栅格化只产出 n/m 页、pdftoppm 的异常、视觉端点报错原文），不再是一句「栅格化或视觉模型失败」的猜测——调用方拿到的就是可判定的原因。
- **文档类指令必须真的读文件**：指令里点名了文档文件（`http(s)` URL 带 pdf/jpg/png/txt/… 后缀）、但整趟运行一个工具都没调时，服务端会带「必须先调工具」的硬约束重试一次；仍不调工具就 `status=failed` + `error.code=NO_RESULT`，绝不把模型凭记忆编出来的字段值当结果返回。要退回「只告警不拦截」，设 `AGENT_FORCE_DOCUMENT_TOOL=false`。

### 6.2 印章 / 发票 / 身份证 / 营业执照：技能 + 镜像内置 `ips` CLI

这四项**不是内置工具**，而是随 jar 内置的技能 `seal-recognition` / `invoice-recognition` /
`idcard-recognition` / `bizlic-recognition`，由模型用 `execute_shell_command` 调镜像里的
`ips seal` / `ips invoice` / `ips idcard` / `ips bizlic`（打包与白名单见 DESIGN §12）。
因此它们只在 `AGENT_TOOL_SHELL=true` 时可用；调用方要强制生效就在请求里带 `"skills":["seal-recognition"]`。

命令形态（来源只能是任务目录内的本地路径，文件已在 `src/` 下）：

```
ips seal src/1-seal_1.jpg
ips invoice src/2-invoice.png
ips idcard src/3-idcard.jpg
ips bizlic src/4-bizlic.jpg
```

**哪些接口吃 PDF**：`seal` / `invoice` / `ocr` 支持图片和 PDF；`idcard` / `bizlic` **只收图片**
（v3 路由里只有前三个做了 PDF 分支），传 PDF 会报错，技能正文里已让模型改走 `extract_document_fields`。

`ips seal` → stdout 是 JSON 数组，一个印章一个对象：`{confidence, ocr_result, seal_type, seal_image_base64}`。
`ocr_result` 就是印章上的公司名称，`seal_type` 1=圆形红章、2=圆形灰章，`seal_image_base64` 恒为空串。
空数组 `[]` 表示未检出印章，是权威结论而非错误。

`ips invoice` → stdout 是**最多 1 个元素**的数组：`{confidence, invoice_type, ocr_text, source_text, corp_image_base64}`。
**`ocr_text` 本身是个 JSON 字符串**，要再解析一层（技能正文的模板已替你解开，见下面那段）；key 就是接口口径名（`发票号码`/`发票代码`/`开票日期`/
`购货方公司名称`/`销售方公司名称`/`发票金额`/`发票总金额`/…），不要改名。

`ips idcard` / `ips bizlic` → stdout 是**恰好 1 个元素**的数组：`{confidence, idcard_type|bizlic_type,
ocr_text, corp_image_base64}`。`ocr_text` 同样是 JSON 字符串，要再解析一层（技能正文的模板已替你解开，见下面那段）；key 就是接口口径名——
身份证：`姓名`/`性别`/`民族`/`出生`/`住址`/`公民身份号码`/`签发机关`/`有效期限`；
营业执照：`社会统一信用代码`/`企业名称`/`类型`/`法定代表人`/`注册资本`/`成立日期`/`营业期限`/`住所`/`经营范围`。
`idcard_type` 与 `bizlic_type` 都恒为 1（检测模型不区分正反面/版本，只是证件类别）；`corp_image_base64` 恒为 null
（CLI 固定 `return_corp_image=false`）。这两个接口没检出时不返回空数组，而是抛 400（见下面「不是发票」那条，
文案分别是「未检测到有效身份证.」「未检测到有效营业执照.」），同样是终局结论。

`idcard-recognition` / `bizlic-recognition` / `invoice-recognition` 的技能正文各给了一条**固定模板**，模型只填文件路径、不自己写解析（把子命令换成 `bizlic` / `invoice` 就是那两条的同形命令）：

```
ips idcard src/3-idcard.jpg | python3 -c "print(__import__('json').loads(__import__('sys').stdin.read().strip() or '[{}]')[0].get('ocr_text') or 'not_detected')"
```

第二段 `python3` 解开 `ocr_text` 那层 JSON 字符串，stdout 直接是一行字段对象；未检出时打印 `not_detected`（发票那条用列表推导，`[]` 也归到 `not_detected`，`ocr_text` 为空串打印 `no_result`）。
为什么固定：模型自己写解析就得把上一条命令的 JSON 原文粘进源码，4 层转义（bash 双引号 / 字符串字面量 / JSON / 接口原文）实测会炸，长住址与 18 位号码还会漏抄，那几百字符也全算进生成量。
按 §6.1 的逐段白名单，这条要求 `AGENT_SHELL_ALLOWED` 含 `python3`；只写 `ips` 时模型收到 `SecurityError`，技能正文里已写好退化跑法：去掉管道裸跑 `ips idcard src/...`，直接读 `ocr_text` 字符串，不再为解析起 shell。

超时：CLI `1.0.5` 起自带 `--timeout` 默认 **180s**，多页 PDF 的印章/发票检测够用。包装脚本只在运维显式设了
`IPS_TIMEOUT_SECONDS` 时才追加 `--timeout`（`scripts/docker-run.sh` 按 shell > `.env` 同名键 > 默认解析，
`.env` 里没写 `IPS_TIMEOUT_SECONDS` 时退回 `AGENT_IPS_TIMEOUT`，让两边超时同源）；没设就用 CLI 自带默认，
调用方显式写了 `--timeout` 一律优先。

退出码：`0` 成功；`1` 运行或接口错误（stderr 是中文原因）；`2` 参数错误；`3` 子命令未开放
（`IPS_ALLOWED_SUBCOMMANDS` 没放行）。

**「不是发票」也是结论**：stdout 空 + 退出码 `1` + stderr `错误: API 错误: HTTP 400 未检测到有效发票`
表示这份文件不是中国增值税发票（英文商业 invoice、形式发票、收据都会这样），不是格式错误。

幂等靠 CLI 自己的结果缓存（`IPS_CACHE_DIR`，按「接口+来源」做 key，命中 ~0.1s），不走 §6.1 的调用台账。
升级 CLI 时要清这个缓存目录，否则旧版本写入的 seal 条目（`ocr_result` 为空串）会被继续命中。

## 7. 技能清单

`GET /skills`

返回当前系统加载的技能名称数组。

```json
{ "code": 0, "data": ["legal-terms", "report-format"] }
```

没有安装任何技能时返回空数组（空数组不会被省略）：

```json
{ "code": 0, "data": [] }
```

说明：

- 技能有两个来源，结构都是 `<技能名>/SKILL.md`：jar 内置（`agent.skills.classpath-location`，默认 `skills`，
  含 `seal-recognition` / `invoice-recognition` / `idcard-recognition` / `bizlic-recognition`）与运维目录
  （默认 `./agent-skills`）。同名时**运维目录覆盖内置**，
  所以可以不重打镜像改技能措辞。
- **新增或修改技能不需要重启**，下一个任务即生效，本接口立刻反映变化。
- 请求里 `skills` 填的就是这里的名字，**大小写敏感**，写错返回 `code=1001`。
- 故意不放进 `/health`：技能列表随运维操作变化，与健康无关，而 health 调用频率高得多。

---

## 8. 健康检查

`GET /health`

```json
{
  "code": 0,
  "data": {
    "active": 0,
    "queued": 0,
    "queuedSync": 0,
    "syncActive": 0,
    "asyncConcurrency": 1,
    "syncConcurrency": 1,
    "maxQueuedTasks": 1000,
    "workerId": "JTZJ-PC-29336-be6b7e27",
    "model": "qwen",
    "permissionMode": "BYPASS",
    "structuredMaxTokens": 131072,
    "scheduleEnabled": true,
    "scheduledActive": 3
  }
}
```

| 字段 | 说明 |
|---|---|
| `active` | 本实例正在执行的任务数（异步 + 同步两条通道合计） |
| `queued` | 全库排队中的任务数（跨实例汇总，读自 MySQL） |
| `queuedSync` | 全库排队中的同步任务数（`sync_requested = 1`） |
| `syncActive` | 本实例同步通道正在执行的任务数 |
| `asyncConcurrency` | 本实例异步通道线程数 = 异步并发上限（旧名 `maxConcurrent`） |
| `syncConcurrency` | 本实例同步通道线程数；`0` = 同步通道关闭 |
| `workerId` | 实例标识（主机-PID-随机串），用于定位是哪个进程领取了任务 |
| `scheduleEnabled` | 定时扫描器是否开启（`AGENT_SCHEDULE_ENABLED`） |
| `scheduledActive` | 全库等待触发的定时任务数（`status=active`，跨实例汇总） |

没有 `status` 字段：`code=0` 且能返回就是健康。该端点不查依赖、不做探活判断。

---

## 9. 完整调用示例（提交 + 轮询）

```bash
BASE=http://localhost:8080/api/v1/agent

# 1) 提交（异步：不传 options.timeoutSeconds，服务端忽略它，预算＝AGENT_MAX_TIMEOUT）
RESP=$(curl -s -X POST $BASE/task \
  -H 'Content-Type: application/json; charset=utf-8' \
  -d '{"instruction":"统计当前目录 .txt 文件数量，只回答数字"}')

CODE=$(echo "$RESP" | grep -oE '"code":[0-9]+' | head -1 | cut -d: -f2)
[ "$CODE" != "0" ] && { echo "提交失败: $RESP"; exit 1; }
TASK_ID=$(echo "$RESP" | grep -oE '"taskId":"[^"]+"' | head -1 | cut -d'"' -f4)
echo "task=$TASK_ID"

# 2) 轮询到终态；注意 code 恒为 0，终态与否看 status
while :; do
  RESP=$(curl -s $BASE/task/$TASK_ID)
  STATUS=$(echo "$RESP" | grep -oE '"status":"[a-z]+"' | head -1 | sed 's/.*:"//;s/"//')
  echo "status=$STATUS"
  case "$STATUS" in
    completed)  echo "成功: $RESP"; break ;;
    failed|cancelled) echo "终止: $RESP"; break ;;
  esac
  sleep 2
done
```

## 10. 限制与默认值

| 项 | 默认 | 环境变量 |
|---|---|---|
| 指令最大长度 | 32768 字符 | `AGENT_LIMIT_INSTRUCTION` |

> **大 outputSchema 的容量算术**（`structured-output-mode=two_phase`，flash 与 pro 同一算法）：
> `schema token + 结果文本 token + structured-max-tokens` 必须小于端点 n_ctx（实测 flash :8007=**4096**、pro :8009=**204800**）。
> 中文字段约 55 token/字段输入、20 token/字段输出。输出预算不足时 flash 拿到半截 JSON、pro 端点直接 502，
> 两者都表现为任务失败 `NO_RESULT`，细节看日志 `structured convert HTTP ...`。第二阶段的超时取任务剩余墙钟（地板 60 秒）。
| outputSchema 最大 | 8192 字符 | `AGENT_LIMIT_SCHEMA` |
| two_phase 第二阶段输出预算 | flash 8192 / pro 131072 | `AGENT_FLASH_STRUCTURED_MAX_TOKENS` / `AGENT_PRO_STRUCTURED_MAX_TOKENS` |
| metadata 最大 | 8192 字符 | `AGENT_LIMIT_METADATA` |
| 同步默认超时 | 120 秒 | `AGENT_DEFAULT_TIMEOUT` |
| 异步执行预算 / 同步超时的上限 | 900 秒 | `AGENT_MAX_TIMEOUT`（**异步任务的过期只看这一个数**） |
| 并发上限（异步 / 同步） | 1 / 1 | `AGENT_ASYNC_CONCURRENCY` / `AGENT_SYNC_CONCURRENCY` |
| 队列积压上限（超过返 3001） | 1000 | `AGENT_MAX_QUEUED_TASKS` |
| 任务领取租约 | 90 秒 | `AGENT_LEASE_SECONDS` |
| 单任务最多领取次数 | 2 | `AGENT_MAX_ATTEMPTS` |
| 单任务最多指定技能数 | 8 | `AGENT_SKILLS_MAX_REQUESTED` |
| 注入技能正文总量上限 | 12000 字符 | `AGENT_SKILLS_MAX_INLINE_CHARS` |
| 技能开关 / 目录 | true / `./agent-skills` | `AGENT_SKILLS_ENABLED` / `AGENT_SKILLS_DIR` |
| 工具调用链采集开关 | true | `AGENT_TRACE_TOOLS` |
| 一趟任务最多写多少行调用链（超出的不入库） | 200 | `AGENT_TRACE_MAX_ENTRIES` |
| 工具链单次参数截断 | 400 字符 | `AGENT_TRACE_MAX_ARGS_CHARS` |
| 调用链行保留天数（0=不清理，每天 03:30 删一次） | 30 | `AGENT_TRACE_RETENTION_DAYS` |

---

## 11. 使用注意

1. **判断任务成败只看 `data.status`**，`code` 只表示这次调用本身成功与否。
2. **超时不含排队**：`timeoutSeconds`（同步）从 worker 领取任务时开始计时；异步任务的预算＝`AGENT_MAX_TIMEOUT`，请求里的 `timeoutSeconds` 被忽略（异步提交立刻返回，那个值只是同步语义下调用方愿意等的时长，让调用方给长任务判死没道理）。排队时长看 `startedAt - createdAt`，`durationMs` 是纯执行耗时。高积压下任务总耗时可能远超 `timeoutSeconds`；`sync=true` 的等待从提交时刻算，会把排队也算进去。因此 `sync=true` 的任务在队列里会被**优先认领**，不会被前面的大批量任务压住；但它前面若已有任务在跑，仍要等该任务结束（单 worker 时尤其明显）。
3. **重试提交是安全的**：同一 `taskId` 重发不会重复执行，而是返回该任务的当前状态或已有结果，`code` 仍为 0。
4. **`error.retryable=true` 才值得重试任务**（例如 `AGENT_TIMEOUT`、`AGENT_INTERRUPTED`），用同一个 `taskId` 重发即可。
5. **进程重启不丢任务**：排队中的任务会被重新领取；执行中的任务在租约过期（默认 90 秒）后自动重跑，最多 `max-attempts` 次，超过则置 `failed` + `AGENT_LEASE_EXPIRED`。副作用：有外部写操作的任务可能被执行多次。
6. **每任务独立工作目录** `<working-dir>/<taskId>`：shell 与文件工具都被限制在该目录内，跨任务读取被拒绝。要让 agent 处理文件，先把文件放进去。
   `AGENT_DELETE_WORKSPACE_ON_FINISH=true` 时该目录在任务终态后整个删除（磁盘不再累积扫描件产物，代价是事后没法进目录查产物做归因）；默认 `false` 保留目录做审计，只删里面的 OCR 中间文本 `<taskDir>/.ocr`——原文不允许留盘，也不允许跨任务被读到。
7. **无鉴权**：见文首警告。
