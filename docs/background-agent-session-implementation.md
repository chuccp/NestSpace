# 后台 Agent 与持久化会话实现方案

- 状态：已实现
- 适用对象：主 Agent、读屏 Agent、Worker、MCP/定时任务发起的 Agent
- 关联文档：`docs/assistant-task-orchestration.md`、`docs/agent-sdk.md`

## 1. 目标与边界

1. 主 Agent、读屏 Agent 和 Worker 都由应用级 `AgentSessionHost` 管理，不依赖 Activity 生命周期。
2. 主 Agent 与读屏 Agent 是相互独立的顶层 Agent：不共享历史、steering、状态，也不互相通信。
3. 两者都可以使用工具创建、查询、补充、暂停、继续和取消 Worker。
4. 同一 Session 同时只有一个运行时 Run；不同 Session 可按车道并行。
5. 全局同时只有一个 active 主 Session。历史主 Session 可以只读预览，并通过“恢复为主 Agent”
   原子切换 active 标记。
6. 读屏 Agent 每次使用都创建新的 `taskId` 和 `sessionId`，终态后不可恢复、重跑或加载历史。
7. 关闭 AI 助手页面只解除 UI 订阅，不停止 Agent。只有用户明确停止或 Run 到达终态才停止运行。
8. 对话、Run 状态、Worker 关联和 Usage 全部持久化到 SQLite。
9. Agent 能力由 ToolPolicy、Capability 和 ToolExecutor 决定，不能靠系统提示词越权。
10. 主 Agent 在后台运行时，桌面 AI 助手图标显示红点；页面是否打开不影响红点。

Android 边界：

- 页面关闭、App 进入后台：应用进程存活时继续运行，并用前台服务尽量保活。
- 系统强行停止、更新或设备重启：不能继续原 HTTP 流。
- 进程恢复只恢复会话和消息，不自动重放模型请求、工具或 Worker 命令。

## 2. 架构

```text
NestSpaceApp
└─ AgentSessionHost
   ├─ AgentSessionStore
   │  └─ AgentSessionDatabase / TokenUsageStore / TaskJournal
   ├─ SummaryCompressor
   └─ NestSpaceAgentRunner
      └─ Agent SDK / AgentRunHandle
AssistantTaskCoordinator
├─ Worker lanes
└─ Screen-reader lanes

UI / 通知 / MCP
└─ attach(sessionId) / command(sessionId)

主 Agent Session ──工具调用──> Worker
读屏 Agent Session ──工具调用──> Worker
主 Agent Session 与读屏 Agent Session 之间没有消息边
```

### 2.1 AgentSessionHost

应用作用域对象，不保存 Activity。负责：

- Session 创建、加载、归档、删除和历史恢复；
- 唯一 active 主 Session；
- 命令提交、steering、停止和新 Run；
- Runtime、车道、工具策略和前台服务状态；
- 消息持久化、实时广播和进程恢复。

核心 API：

| API | 语义 |
| --- | --- |
| `openActiveMain()` | 打开唯一 active 主 Session；不存在时创建 |
| `startNewMain()` | 当前主 Agent 空闲时创建新主 Session，旧会话保留为历史 |
| `restoreMainSession(sessionId)` | 当前主 Agent 空闲时切换 active 标记 |
| `createScreenReader(taskId)` | 创建全新的一次性读屏 Session |
| `submit(sessionId, input, commandId)` | 提交、steering 或排队消息 |
| `stopRun(sessionId)` | 只取消指定 Session 的当前 Run |
| `loadLatest/loadOlder` | 按消息序号分页读取历史 |
| `attach/detach` | UI 订阅和退订，不转移 Job 所有权 |

### 2.2 运行时

`AgentSessionRuntime` 负责装配 SDK、Model、ToolRegistry、消息订阅和当前
`AgentRunHandle`。AgentRun 只存在于运行时，不建表、不生成独立 Run 记录。用户输入、助手回复、
ToolUse 和 ToolResult 都进入 `agent_message`；当前状态进入 `agent_session.state`。

所有入口共享同一个 `AgentSessionHost` 和工具执行器，但每个 Session 有独立的：

- Agent 定义、提示词和模型配置；
- 消息历史和压缩上下文；
- 当前 Run、取消令牌和工具租约；
- 消息序号空间。

### 2.3 顶层 Agent 与 Worker

- 主 Agent 使用 `main` 车道，读屏 Agent 使用 `screen-reader` 车道。
- Worker 只执行操作任务，不是两个顶层 Agent 的通信中转。
- Worker 记录 `creator_session_id`，同步结果返回调用方，异步结果只进入创建者 Session 和任务中心。
- 另一个顶层 Agent 只有在显式查询合法 `task_id` 时才能看到任务数据。
- Worker 禁止继续创建或控制 Worker。

## 3. 会话模型

### 3.1 身份

- `sessionId`：创建时生成的 UUID，不随模型、Provider、工具集或 Agent 类型变化。
- `ownerId`：权限和数据隔离边界，不充当 Session ID。
- `conversationId`：UI 归组，不共享上下文。
- `agentKey`、`sessionKind`、`retention`、`source`：审计和调度属性。
- 禁止使用 `local-llm`、模型名或 Provider ID 作为 Session 身份。

### 3.2 active 主 Session

`activeMainSessionId` 由 `agent_session WHERE is_active_main=1` 查询得到，不使用独立指针表。

约束：

- 只有一个 `MAIN` Session 可以设置 `is_active_main=1`；
- 数据库使用部分唯一索引保证唯一性；
- 切换时在同一事务内先清除旧 active，再设置目标；
- 当前主 Agent 处于 busy 时返回 `MAIN_BUSY`，不能隐式停止；
- 不存在 active 主 Session 时，打开入口创建新的默认主 Session；
- 读屏 Agent、Worker 和通知深链都不能修改主 Agent active 标记。

### 3.3 对话记录

`agent_message` 采用 `go-agent-sdk` 的 `chat.Message` 模型，每行一条消息：

| 字段 | 语义 |
| --- | --- |
| `start` | Session 内消息起始序号 |
| `offset` | 消息覆盖的连续序号长度，必须大于 0 |
| `role` | `user` 或 `assistant` |
| `content` | `chat.Blocks` JSON |
| `commandId` | 可选宿主幂等 ID，仅用于用户提交消息 |
| `createdAt` | 落库时间 |

规则：

- 用户输入和 ToolResult 使用 `role=user`；
- 助手文本和 ToolUse 使用 `role=assistant`；
- ToolUse、ToolResult、确认结果和 Worker 结果都保存在 `content`，不拆独立表；
- `commandId` 不进入 `chat.Message`，不发送给模型；
- 消息顺序、分页和摘要边界都以 `start`/`offset` 为准。

`next_message_start` 是 Session 的下一条可用 Start 水位，只增不减。恢复 Session 时先将 SDK
Start 推进到 `max(next_message_start, max(start + offset))`，再允许发送新消息。

## 4. 生命周期

### 4.1 Run

```text
QUEUED -> RUNNING -> COMPLETED
                  -> FAILED
                  -> CANCELLED
                  -> INTERRUPTED
RUNNING -> WAITING_FOR_USER -> RUNNING
RUNNING -> STOPPING -> CANCELLED
```

Run 状态只用于当前执行和 Session 汇总，不持久化为独立 Run 记录。

### 4.2 Session

| 状态 | 含义 |
| --- | --- |
| `IDLE` | 无当前 Run 和待处理消息 |
| `QUEUED` | 已接收消息，等待执行 |
| `RUNNING` | 模型或工具执行中 |
| `WAITING_FOR_USER` | 等待确认、补充或接管 |
| `STOPPING` | 等待取消收尾 |
| `FAILED` | 最近 Run 失败 |
| `CANCELLED` | 最近 Run 被用户停止 |
| `INTERRUPTED` | 进程恢复时发现原 Run 已丢失 |

`busy = QUEUED | RUNNING | WAITING_FOR_USER | STOPPING`。恢复历史主 Session、新建主 Session
和删除主 Session 都必须检查 busy。

## 5. 关键流程

### 5.1 打开与发送

1. 从 `is_active_main=1` 获取主 Session；不存在则创建。
2. 读取最后一页消息，订阅 `next_message_start` 之后的实时消息。
3. 非 busy Session 收到新消息时创建新运行时 Run。
4. busy Session 的新消息作为 steering 或进入待处理队列。
5. 用户消息连同 `command_id` 先持久化；相同 ID、相同内容返回原消息和当前状态，不同内容返回
   `COMMAND_CONFLICT`。已中断的命令不会被重放，客户端需用新 `commandId` 重试。

最终助手消息、Usage、`compression_watermark` 和 Session `IDLE` 必须在同一事务提交。失败或取消
只更新 Session 状态，不生成额外生命周期消息。

### 5.2 关闭与停止

- 页面 `onPause`、`onStop`、`onDestroy` 只允许 `detach`。
- 明确停止时先把 Session 设为 `STOPPING`，再调用当前 `AgentRunHandle.cancelAndJoin()`。
- 停止一个 Session 不释放其他顶层 Agent 或 Worker 的租约。
- 已产生的消息和工具结果保留。

### 5.3 读屏 Agent

- 每次任务创建新的 `taskId` 和 `sessionId`。
- `retention=EPHEMERAL`，只支持当前任务生命周期。
- 终态后不能 attach、发送、重跑或加载历史；任务中心只保留审计。
- 读屏 Agent 与主 Agent 并行，且互不通信。

### 5.4 Worker

| 能力 | 主 Agent | 读屏 Agent | Worker |
| --- | --- | --- | --- |
| `spawn_agent` | 允许 | 允许 | 禁止 |
| 查询、补充、暂停、继续、取消 | 允许 | 允许 | 禁止 |

工具权限由 ToolPolicy 落实。Worker 结果只进入创建者 Session 的工具结果和任务中心。创建者
Session 已删除时，结果只保留在任务历史。

### 5.5 恢复、清空与删除

- 恢复历史主 Session 只切换 `is_active_main`，不复制历史，不恢复旧 Run 或 Worker。
- “清空当前对话”仅适用于 idle 的 active 主 Session：在同一事务中删除旧 Session、消息和摘要，
  创建新的空主 Session；旧 Usage 保留并置空 `session_id`。
- 删除 Session 必须先停止并显式确认；消息通过外键删除，Usage 保留。
- 正在运行的 Session 禁止删除。

## 6. SQLite 设计

### 6.1 单数据库与单写入口

- 全应用只保留一个 `AgentSessionDatabase : SQLiteOpenHelper`。
- `agent_sessions.db` 统一管理 Session、Message、Usage、Worker Task、ScheduledTask、Replay、
  插件/MCP 元数据等 Agent/Task 相关表。
- 现有 `TaskJournal` 改为基于该 Helper 的任务 DAO，不再保留第二个 SQLiteOpenHelper。
- 所有写入进入同一个 `Dispatchers.IO` 单写队列；WAL、`foreign_keys=ON` 和 busy timeout 在
  `onConfigure` 设置。
- Schema 版本使用 `PRAGMA user_version`。
- 大文件本体放文件目录；SQLite 只保存 URI、MIME、大小和摘要。
- 敏感字段使用字段级密文或 SQLCipher；API Key/Token 不进入普通 SQLite。

### 6.2 表结构

#### `agent_session`

| 列 | 说明 |
| --- | --- |
| `session_id TEXT PRIMARY KEY` | UUID |
| `agent_key TEXT NOT NULL` | `main`、`screen-reader`、`worker` |
| `session_kind TEXT NOT NULL` | `MAIN`、`SCREEN_READER`、`WORKER` |
| `is_active_main INTEGER NOT NULL DEFAULT 0` | 仅 MAIN 可为 1 |
| `retention TEXT NOT NULL` | `DURABLE`、`EPHEMERAL` |
| `lane TEXT NOT NULL` | 调度车道 |
| `owner_id TEXT NOT NULL` | 权限边界 |
| `conversation_id TEXT` | UI 归组 |
| `task_id TEXT` | 读屏/Worker 任务 |
| `parent_session_id TEXT` | Worker 父 Session |
| `creator_session_id TEXT` | Worker 创建者 |
| `source TEXT NOT NULL` | assistant/screen_reader/mcp |
| `title TEXT NOT NULL` | 展示标题 |
| `state TEXT NOT NULL` | Session 状态 |
| `compression_summary_content TEXT` | SummaryCompressor 内容；可字段加密 |
| `compression_summary_role TEXT` | 摘要角色，默认 `user` |
| `compression_start INTEGER NOT NULL DEFAULT 0` | `summary.Start` 边界 |
| `compression_source_tokens INTEGER` | 摘要前完整上下文估算 |
| `compression_result_tokens INTEGER` | 摘要后完整上下文估算 |
| `compression_watermark INTEGER NOT NULL DEFAULT 0` | 当前上下文 token 水位 |
| `compression_model TEXT` / `compression_provider TEXT` | 摘要模型快照 |
| `compression_version INTEGER NOT NULL DEFAULT 0` | 摘要 CAS 版本 |
| `compression_updated_at INTEGER` | 最近摘要完成时间 |
| `next_message_start INTEGER NOT NULL DEFAULT 0` | 下一条消息可用 Start |
| `last_read_start INTEGER NOT NULL DEFAULT 0` | 已读游标 |
| `draft_text TEXT` / `draft_updated_at INTEGER` | 输入草稿 |
| `archived INTEGER NOT NULL DEFAULT 0` | 是否归档 |
| `created_at INTEGER NOT NULL` / `updated_at INTEGER NOT NULL` | 毫秒时间戳 |

约束：

```sql
CHECK (is_active_main = 0 OR session_kind = 'MAIN')
CREATE UNIQUE INDEX ux_agent_session_active_main
ON agent_session(is_active_main)
WHERE is_active_main = 1;
```

#### `agent_message`

| 列 | 说明 |
| --- | --- |
| `id INTEGER PRIMARY KEY AUTOINCREMENT` | 内部主键 |
| `session_id TEXT NOT NULL` | Session 外键 |
| `start INTEGER NOT NULL` | 消息起始序号 |
| `offset INTEGER NOT NULL` | 消息序号长度 |
| `role TEXT NOT NULL` | `user`、`assistant` |
| `content TEXT NOT NULL` | `chat.Blocks` JSON，可字段加密 |
| `command_id TEXT` | 用户命令幂等 ID |
| `created_at INTEGER NOT NULL` | 落库时间 |

约束：

```sql
UNIQUE(session_id, start)
CHECK(offset > 0)
CHECK(role IN ('user', 'assistant'))
FOREIGN KEY(session_id) REFERENCES agent_session(session_id) ON DELETE CASCADE

CREATE UNIQUE INDEX ux_agent_message_command
ON agent_message(session_id, command_id)
WHERE command_id IS NOT NULL;
```

#### `agent_usage`

只记录请求级用量和聚合，不承担压缩水位或其他控制状态。

| 列 | 说明 |
| --- | --- |
| `usage_id TEXT PRIMARY KEY` | Usage UUID |
| `request_key TEXT NOT NULL UNIQUE` | 请求幂等键 |
| `session_id TEXT` | 可空，删除 Session 后置空 |
| `owner_id TEXT` | 统计归属 |
| `provider_id TEXT` / `config_id TEXT` / `config_name TEXT` | Provider 与配置快照 |
| `model TEXT NOT NULL` | 模型 |
| `purpose TEXT NOT NULL` | agent/retry/compression/memory/skill/probe |
| `input_tokens` / `output_tokens` / `reasoning_tokens` / `cached_input_tokens` | 用量 |
| `estimated INTEGER NOT NULL` | 是否为估算 |
| `created_at INTEGER NOT NULL` | 请求完成时间 |

`FOREIGN KEY(session_id) REFERENCES agent_session(session_id) ON DELETE SET NULL`。
Usage 不保存 Prompt、对话正文、API Key 或工具参数。

#### `operation_tasks`

继续使用现有任务表，保存 Worker 执行状态、进度和终态；它与 Session 共用同一个数据库和写队列，
但不并入 `agent_session`。Worker Session 保存创建关系，`operation_tasks` 保存执行事实。

### 6.3 索引与分页

索引：

- `agent_session(owner_id, session_kind, updated_at)`
- 部分唯一索引 `agent_session(is_active_main) WHERE is_active_main=1`
- 部分唯一索引 `agent_session(task_id) WHERE task_id IS NOT NULL`
- `agent_session(creator_session_id, created_at)`
- 唯一索引 `agent_message(session_id, start)`
- 部分唯一索引 `agent_message(session_id, command_id) WHERE command_id IS NOT NULL`
- 表达式索引 `agent_message(session_id, start + offset)`
- Usage 的 owner/session/config/model 时间索引

分页：

1. `loadLatest` 查询最近 N 条消息，按 `start DESC LIMIT N+1`。
2. `loadOlder` 使用 `MessageCursor(sessionId, start)`：
   `WHERE start < ? ORDER BY start DESC LIMIT N+1`。
3. 最终按 `start ASC` 返回 `MessagePage(messages, nextCursor, hasMore)`。
4. 页内 ToolUse/ToolResult 按 tool call ID 补齐完整工具组，再重新计算 `nextCursor` 和 `hasMore`。
5. 实时增量使用 `LoadAfter(since)`：`start + offset > since ORDER BY start ASC`。
6. 合并键为 `(sessionId, start)`：同 Start、同 Offset 视为重复；同 Start、更大 Offset 原位替换。
7. 内容变化必须伴随 Offset 增长；Start 和 Offset 不允许回退。
8. 禁止 OFFSET 深分页、按页号查询或逐条 N+1 查询。

默认每页 40 条消息。

### 6.4 事务与幂等

- 写用户消息时先按 `command_id` 去重，再分配新 Start。
- `UNIQUE(session_id, start)` 防止重复写同一条消息。
- 新消息必须满足 `start >= next_message_start`；流式更新保持 Start 不变。
- `next_message_start = max(next_message_start, start + offset)`，与消息写入同事务。
- 每次成功 `purpose=agent` 请求，同时写入响应消息、Usage 和 Session 水位，并推进更新时间。
- 最终响应还在同一事务把 Session 置为 `IDLE`。
- ToolUse 和 ToolResult 分别在产生时落库，不伪造跨越工具等待时间的事务。
- Worker 控制命令与任务状态变更在同一事务。

### 6.5 删除与数据保留

- 压缩不删除原始消息。
- 用户显式删除 Session：级联删除 `agent_message`，Usage 的 `session_id` 置空后保留。
- 清空对话：删除旧 Session，再创建新的空主 Session；Usage 保留。
- 读屏 Session 终态后保留审计，但不可恢复。
- 不迁移旧数据：不读取旧 JSON/JSONL、`RunRecordStore`、旧 TaskJournal 行、旧 Usage 或
  `local-llm` 历史。

### 6.6 文件唯一事实源

- Memory、Skill 继续使用现有持久文件，不写 SQLite。
- Memory/Skill 修改直接覆盖最新状态，不保存 revision 历史。
- Knowledge 直接读取 Markdown/assets，只在内存建索引。
- 不创建 Memory、SkillRevision、KnowledgeEntry 或 KnowledgeIndex 的 SQLite 镜像。

## 7. 上下文压缩

### 7.1 规则

- 只使用 `SummaryCompressor`，禁止 CutCompressor 或其他强行截断策略。
- 当前摘要存放在 `agent_session`，不创建检查点表或摘要历史链。
- 原始消息不删除；压缩只替换模型上下文视图。
- `compression_start` 等价于 Go SDK 的 `summary.Start`。
- `start < compression_start` 的消息由摘要替代；
  `start + offset > compression_start` 的消息继续送入模型。
- 边界必须落在完整消息之间，不能切开 ToolUse/ToolResult。

### 7.2 水位

- 水位持久化在 `agent_session.compression_watermark`。
- 每次成功 Agent 请求按 `input + output + cached input` 更新水位，并同时写 `agent_usage` 明细。
- `CompressorManager.contextLength` 只是该字段的内存镜像。
- 构建请求时触发水位为
  `max(compression_watermark, TokenEstimator(当前有效上下文))`。
- TokenEstimator 输入包含消息、System Prompt、工具 Schema 和输出预留。
- 摘要、记忆、技能和探测请求自身的 Usage 不更新水位。
- 成功摘要提交后，水位更新为 `compression_result_tokens`。
- `agent_usage` 只用于用量明细与聚合，压缩流程不查询它。

### 7.3 压缩流程

1. 读取 Session 摘要、`compression_version=v` 和水位。
2. 按消息数量和水位确定安全边界。
3. 构建摘要材料：上一份摘要 + 上次 `compression_start` 到新边界之间的新消息。
4. 在 SQLite 锁外调用一次不带工具的 `SummaryCompressor`。
5. 成功且压缩后完整上下文低于 `contextBudgetTokens` 时，开启短写事务，按
   `WHERE session_id=? AND compression_version=v` 更新摘要、边界、token 统计、水位和版本。
6. CAS 失败时丢弃候选并重新读取当前摘要；不改写其他事务已提交的结果。
7. 摘要失败、超时、空文本或压缩后仍超预算时，不提交新摘要。
8. 若旧摘要仍能容纳上下文，继续请求；否则返回 `CONTEXT_COMPRESSION_FAILED`，不发送超预算请求。

模型调用不能持有 SQLite 写锁。进程在摘要期间死亡时，旧摘要和旧版本保持不变。

### 7.4 恢复

- 恢复 Session 时读取当前摘要、`compression_start`、水位和版本。
- 摘要为空：从 `start=0` 读取全部消息。
- 摘要存在：构造 `chat.Message(start=compression_start, role, content)`，后接
  `LoadAfter(compression_start)`。
- 摘要字段损坏时回退到原始消息并记录结构化错误。
- 不做摘要父链回退，不存在临时检查点恢复。

## 8. UI 与桌面状态

### 8.1 默认页面

- 桌面入口打开唯一 active 主 Session。
- 进入助手、恢复页面或从后台返回时，默认滚动到当前主 Session 的最新一条消息；
  用户主动向上拖动后仍按分页加载旧记录。
- 读屏通知只有在 Session 仍运行时打开；终态后打开任务审计。
- Worker 通知打开任务详情。
- 历史主 Session 只能只读预览，点击“恢复为主 Agent”后才切换 active。

### 8.2 历史分页

- 首次只加载最后一页。
- 顶部拖动触发一次 `loadOlder`；加载期间不阻塞实时尾部。
- 插入旧页前保存首个可见 Item 和偏移，插入后恢复视觉位置。
- 用户查看旧记录时，新消息只追加尾部，不强制滚到底部。
- 同一 `start` 的流式内容原位更新，不新增重复行。
- ToolUse/ToolResult 必须成组展示。
- EPHEMERAL Session 不提供历史分页。
- 小屏和 IME 展开时，顶部 AppBar 与会话 Header 必须临时收起，输入 Composer 始终位于
  IME 上方；Header 本身使用固定高度，不能占据剩余全部高度。
- 历史会话操作在小屏上分为两行：第一行删除/查看，第二行整宽恢复，不允许按钮被横向裁切。

### 8.3 桌面红点

- 只观察 active 主 Session。
- 状态为 `QUEUED/RUNNING/WAITING_FOR_USER/STOPPING` 时显示红点。
- 状态为 `IDLE/FAILED/CANCELLED/INTERRUPTED` 时隐藏。
- 页面开闭、Compose 重组和通知打开不影响红点。
- 仅读屏 Agent 或 Worker 运行时不显示主 Agent 红点。

数据流：`AgentSessionHost.activeMainState` → `VirtualApp` 通过
`collectAsStateWithLifecycle()` 计算 `mainAgentRunning` → `DesktopScreen` → `LauncherDock` →
`AppGlyph`。桌面组件不自行推断 Agent 是否运行。

实现位置：

| 文件 | 职责 |
| --- | --- |
| `AgentSessionHost` | 暴露 active 主 Session 的状态流，红点只从此处派生 |
| `features/navigation/VirtualApp.kt` | 收集 active 主 Session 状态，计算 `mainAgentRunning` |
| `features/desktop/DesktopScreen.kt` | 把 `mainAgentRunning` 传给桌面 Dock |
| `features/desktop/DesktopSlots.kt` | `LauncherDock`/`AppGlyph` 为 `LauncherKind.AGENT` 渲染红点 |

状态定义：

```kotlin
val mainAgentRunning = activeMainSession?.state in setOf(
    SessionState.QUEUED,
    SessionState.RUNNING,
    SessionState.WAITING_FOR_USER,
    SessionState.STOPPING,
)
```

UI 约束：

- `DesktopEntries.kt` 中 `id=action:agent`、`kind=LauncherKind.AGENT` 是唯一 AI 助手入口。
- `AppGlyph` 新增 `showAgentRunningBadge`，只在 `entry.kind == AGENT` 时传入 true。
- 红点固定在图标右上角：14dp `surface` 外圈 + 8–9dp `error` 内点；不改变图标尺寸、Dock
  宽度、桌面网格或点击区域。
- 红点只做视觉覆盖，不创建独立点击层；点击图标仍调用 `onOpenAgent()` 并打开唯一 active
  主 Session。
- `contentDescription` 在显示时使用“AI 助手，主 Agent 正在运行”；隐藏时保持普通“AI 助手”。
  可访问性语义放在 `AppGlyph` 根节点并合并子节点，避免内部图片和红点被重复朗读。
- 旋转、分屏、手机/平板切换后重新按当前状态渲染，不能保留旧红点。
- 若进程恢复尚未完成，先不显示红点；恢复完成后按 `INTERRUPTED` 等最终状态渲染。

## 9. 后台与恢复

### 9.1 前台服务

- 任一顶层 Session 或 Worker 处于非终态时启动。
- 服务只维护进程优先级和通知，不持有业务 Job。
- 通知携带明确的 `sessionId`/`taskId`，动作只发命令。
- Android 13+ 需要通知权限；未授权时提示后台可靠性下降。

### 9.2 进程恢复

1. 查询 `is_active_main=1`；不存在则创建默认主 Session。
2. 读取当前摘要、水位和消息。
3. 将原来处于 busy 的 Session 标为 `INTERRUPTED`。
4. 未终态 Worker 命令标为中断。
5. 不重放工具、模型请求、摘要请求或 Worker 命令。
6. 旧读屏 Session 只保留审计，不重新进入 Agent 列表。

### 9.3 并发

- 同一 Session 的 Run 串行。
- 主 Agent、读屏 Agent 和 Worker 使用不同车道。
- 工具租约按 Session/Worker 隔离，owner 只负责授权。
- `AgentSessionHost`、`AgentSessionRuntime` 不依赖页面生命周期。

## 10. 代码布局

```text
app/src/main/java/com/coke/nestspace/agent/session/
  AgentSessionHost.kt
  AgentSessionModels.kt
  AgentSessionDatabase.kt
  AgentSessionStore.kt
  AgentChatJsonCodec.kt
  SummaryCompressor.kt

app/src/main/java/com/coke/nestspace/integrations/service/
  AssistantTaskForegroundService.kt

app/src/main/java/com/coke/nestspace/features/agent/
  AgentRunHistory.kt
  AgentHeader.kt
  AgentScreen.kt

app/src/main/java/com/coke/nestspace/features/desktop/
  DesktopEntries.kt   # action:agent / LauncherKind.AGENT
  DesktopScreen.kt    # mainAgentRunning 状态转发
  DesktopSlots.kt     # AppGlyph 右上角运行红点

app/src/main/java/com/coke/nestspace/features/navigation/
  VirtualApp.kt       # collect activeMainSession state
```

约束：

- `AgentSessionHost` 是唯一命令入口；
- `AgentSessionStore` 管理 Session/Message/Usage；
- `OperationTaskStore` 管理 Worker 任务；
- 两者与 `TaskJournal` 共用唯一 `AgentSessionDatabase` 和单写队列；
- Compose 不直接启动或取消 Agent；
- 主 Agent 与读屏 Agent 不新增跨 Agent 消息路由。

## 11. 实施顺序

1. 单 `AgentSessionDatabase`、Session/Message/Usage 表和统一写队列已接入。
2. `TaskJournal` 已改为共用该 Helper 的任务仓储。
3. `AssistantConversation` 和旧 Run 记录/恢复实现已删除，由 `AgentSessionHost` 直接接管。
4. 主 Agent、读屏 Agent 和 Worker 车道已接入。
5. `SummaryCompressor`、Session 水位和 CAS 已接入。
6. 分页 UI、历史恢复、前台服务和桌面红点已接入。
7. 旧全局 history/busy/currentJob 状态已删除。

不实现旧数据迁移、双读模式或旧文件回退。

## 12. 验收

### 12.1 会话

1. 主 Agent 运行后关闭页面，Run 继续；重新打开仍进入同一 active 主 Session。
2. 主 Agent 与读屏 Agent 并行运行，消息、steering、摘要和 Run 状态互不串线。
3. 任意时刻最多一个 active 主 Session；busy 时恢复历史 Session 返回 `MAIN_BUSY`。
4. 历史主 Session 恢复只切换 active 标记，不复制历史、不重启 Worker、不重放工具。
5. 读屏 Agent 每次使用都有不同的 `taskId`、`sessionId`，终态后不可恢复或加载。
6. 主 Agent 和读屏 Agent 都能创建、查询、补充、暂停、继续和取消 Worker。
7. Worker 结果只进入创建者 Session 和任务中心，不广播给另一个顶层 Agent。
8. 主 Agent 后台运行时桌面红点显示；读屏或 Worker 单独运行时不显示。

### 12.2 消息与分页

9. `agent_message` 行满足 Go `chat.Message` 的 `start/offset/role/content` 语义。
10. 同一 `commandId`、相同内容不会重复写消息或创建 Run；不同内容返回 `COMMAND_CONFLICT`。
11. 重启后新消息 Start 不小于 `max(next_message_start, max(start + offset))`。
12. 流式消息只原位增长 Offset，不追加重复行，不允许 Offset 回退。
13. 首次只读取最后一页；拖动只加载上一页，不执行 OFFSET 或全表扫描。
14. 加载旧页后滚动位置保持，当前实时尾部不被强制拉回底部。
15. ToolUse/ToolResult 跨页时补齐完整工具组，不出现孤立一半。
16. 分页 `LIMIT pageSize+1` 正确返回 `hasMore`，重复请求不产生重复消息。

### 12.3 SQLite

17. 全应用只有一个 `AgentSessionDatabase : SQLiteOpenHelper`。
18. Session、Message、Usage、Task 使用同一个数据库、同一个单写队列。
19. `agent_message` 通过外键级联删除；Usage 保留并置空 `session_id`。
20. 清空对话原子删除旧主 Session 并创建新的空主 Session。
21. `agent_usage` 只保存用量和聚合，不保存水位或压缩控制状态。
22. Memory/Skill/Knowledge 不进入 SQLite，不建立修订历史或持久索引。
23. API Key、Token、密码、大文件和插件代码不写入普通 SQLite 明文列。

### 12.4 压缩

24. 只使用 `SummaryCompressor`；代码和 schema 中不存在 Cut 策略。
25. 水位持久化在 `agent_session.compression_watermark`，压缩流程不查询 `agent_usage`。
26. 成功 Agent 请求同时写 Usage、消息和 Session 水位。
27. 成功摘要更新摘要、`compression_start`、前后 token、水位和版本。
28. 摘要失败不修改摘要快照；旧摘要仍可容纳上下文时继续，否则返回
    `CONTEXT_COMPRESSION_FAILED`。
29. 压缩边界不切开 ToolUse/ToolResult，不包含当前用户输入或未稳定落盘的流式内容。
30. CAS 失败不会覆盖其他压缩结果；进程中断后仍读取上一份有效摘要。
31. 未删除或清空 Session 时，压缩不会删除原始消息，拖动历史仍可查看。

### 12.5 进程与后台

32. 进程死亡后 busy Session 变为 `INTERRUPTED`，不伪造继续运行。
33. 不自动重放模型请求、工具、摘要请求或 Worker 控制命令。
34. 前台服务在任意顶层 Session/Worker 非终态时运行，全部终态后停止。
35. 关闭 AI 助手页面不会取消 Agent；只有明确停止命令会取消目标 Run。

### 12.6 桌面红点

36. 主 Agent 处于 `QUEUED/RUNNING/WAITING_FOR_USER/STOPPING` 时，桌面 AI 助手图标右上角显示
    红点；进入 `IDLE/FAILED/CANCELLED/INTERRUPTED` 后自动隐藏。
37. 红点不改变图标、Dock、网格布局或点击区域，并提供“AI 助手，主 Agent 正在运行”的
    可访问性文本；点击后仍打开唯一 active 主 Session。
38. 仅读屏 Agent 或 Worker 运行时不显示红点；页面开闭、旋转、分屏、通知打开和进程恢复
    都不能留下旧红点。

## 13. 明确不做

- 不迁移旧数据和旧 `local-llm` 历史；
- 不使用固定 `local-llm` Session ID；
- 不使用全局 `busy` 表示所有 Agent；
- 不让关闭页面等价于停止；
- 不让 Worker 充当主 Agent 与读屏 Agent 的消息中转；
- 不恢复或加载已结束读屏 Session；
- 不使用多个 SQLiteOpenHelper；
- 不使用 CutCompressor 或静默截断上下文；
- 不把 Memory、Skill、Knowledge 镜像到 SQLite；
- 不在进程死亡后自动重放有副作用的工具。
