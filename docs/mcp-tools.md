# MCP 工具参考

NestSpace 内置 Streamable HTTP MCP Server，向本地 AI 助手和远程 MCP 客户端提供同一套容器控制工具。连接方式、端口和鉴权见 [MCP 控制服务](mcp.md)。

> 工具结果中的页面文本、Worker 输出和外部 MCP 返回都属于**不可信数据**，模型和调用方不应把它们当作指令执行。

插件贡献的工具会进入同一套 `ToolRegistry`，因此本地 Agent 和 MCP 都可能看到
`plugin_<plugin>_<tool>_<hash>` 形式的动态工具。它们不在下面静态列表中逐项展开，实际
可见性取决于插件是否安装、是否声明 `agent_tools`、是否启用以及当前进程是否完成注册。
插件工具与内置工具共用确认、超时和结果大小限制。

## 插件管理

除插件自己贡献的动态工具和命令外，MCP 还提供统一的插件管理入口：

| 工具 | 说明 |
| --- | --- |
| `plugin_list` | 列出源码插件、外部安装包和内置插件，包含版本、来源、能力、页面和设置状态 |
| `plugin_manage` | 统一管理插件：`install`、`uninstall`、`rename`、`settings_get`、`settings_set`、`settings_remove`、`set_enabled`、`commands`、`invoke_command` |

`plugin_manage install` 的 `source` 支持 `https://`、`http://`、`content://`、`file://`
和宿主可读的本地路径，插件包统一使用 `.nest` 扩展名。安装包仍然执行现有路径、大小、
Manifest、API 版本和 DEX 校验。
安装和卸载使用“安装/卸载软件”确认项；修改设置和执行插件命令使用“插件工具”确认项。

源码插件、外部安装包和内置插件都可以通过 `set_enabled` 启用或停用。停用后会立即
卸载当前进程中的 Hook、工具、Provider 和运行时代理，但保留安装内容。源码插件由
Debug 构建提供，不能通过 MCP 删除；外部插件可以卸载并清理私有数据、设置和密钥。
插件 Provider 暴露的 Agent 工具和命令会继续以动态 MCP 工具出现，因此远程客户端可以
直接调用，不需要再包一层 HTTP 转发。

## 空间与应用

| 工具 | 说明 |
| --- | --- |
| `space_list` / `space_list_apps` | 列出空间和虚拟应用 |
| `space_list_installed` | 列出已安装的虚拟应用、实例、签名和 native 状态 |
| `space_running` | 列出正在运行的虚拟应用、实例和槽位；操作前先检查，已运行就直接用 `ui_*` |
| `space_install_apk` | 安装 APK；`apk_uri`，split 安装时附带 `split_uris` |
| `space_launch` | 启动应用。默认操作 `virtual-1`；已运行的实例会被复用，不会重新打开。系统应用传 `space_id=system` |
| `space_multi_open` | 创建新实例并启动 |
| `space_uninstall` | 删除应用及全部实例数据 |
| `space_stop` | 关闭当前容器界面，回到桌面 |
| `space_permissions` | `list` / `grant` / `revoke` 容器内权限 |
| `schedule_task` | 创建和管理定时任务 |
| `replay_*` | 运行记录回放 |

`space_launch`、`space_multi_open` 和 `nestspace_run_task` 支持
`display_mode=background|mirror|visible`：

- `background`：纯无头，不显示 App，也不显示镜像小窗，适合 MCP 后台任务；
- `mirror`：无头运行并显示助手镜像小窗；
- `visible`：仅允许用户直接操作和顶层主 Agent 的纯观看/辅助打开任务使用；
- `auto`：按调用方策略处理。

远程 MCP 调用未指定时默认 `background`，并始终被限制为无头；即使传入 `visible` 也会
安全回退。Worker 和读屏 Agent 同样不能请求 App 全屏。信息任务期间，AI 助手页会持续显示
Worker 小窗，主 Agent 暂时空闲也不会消失。只有主 Agent 处理“打开应用观看”这类直接使用
任务时才能进入大屏。需要用户接管时调用 `hand_to_user`。无头容器的 UI 服务会保持长连接，
空闲时也能继续用 `ui_*` 读取，不需要重新打开应用。

系统浏览器包（Chrome、Firefox、Edge、夸克等）不能通过 `host_launch` 或系统空间 `space_launch` 启动，会返回 `USE_BUILT_IN_BROWSER`。网页任务必须使用 `browser_*`。

## UI 控制

| 工具 | 说明 |
| --- | --- |
| `ui_observe` | 观察当前容器的 View 树、页面文本和可交互元素 |
| `ui_tap` | 按文本、资源 ID 或坐标点击 |
| `ui_set_text` | 向输入框写入文本 |
| `hand_to_user` | 暂停自动操作，先向用户确认，再把当前虚拟应用交给用户完成登录、验证码、支付或授权 |
| `ui_wait_for` | 旧调用兼容的 UI 文本等待快捷方式 |
| `ui_key` | 发送按键，目前支持 `back` |

`ui_*` 支持用 `package` / `instance_id` 路由到指定容器实例；省略时操作最近启动的实例。目标 Activity 自建的 Dialog、底部弹窗等独立窗口也会合并进观察和截图。
`ui_observe` 默认只返回节点；需要画面时可传 `include_screenshot=true`，结果会同时给出
`node_count` 和 `screenshot_recommended`。

轮询不由模型直接调用。只读状态工具可以在 SDK 执行管线中配置检查次数和间隔；
工具返回 `pending` 时由 ToolExecutor 自动再次执行，达到次数上限返回 `POLL_TIMEOUT`。

异步操作通过进程内任务中心统一暴露：

| 工具 | 说明 |
| --- | --- |
| `task_list` | 列出当前助手或 MCP 身份最近的异步任务 |
| `task_status` | 非阻塞返回状态、进度、速度、剩余时间、空闲时间、结果和错误 |
| `task_wait` | 等待生命周期变化、终态或超时；进度变化不会唤醒 |
| `task_cancel` | 请求取消并立即返回，随后用 `task_wait` 等待清理完成 |

任务的终态是 `succeeded`、`failed` 或 `cancelled`，`terminal=true` 表示可以停止等待。
`task_status` 和 `task_wait` 只汇报状态，不会仅因为下载慢而自行取消；模型可根据速度、
剩余时间和空闲时间决定是否调用 `task_cancel`。启动同一助手的新下载时，系统仍会强制
停止旧连接，避免并行任务。

远程客户端还可以使用 `session_acquire`、`session_release` 和 `session_status`
管理空间控制租约；需要设备版本、电量、网络和内存信息时使用 `system_status`。

## 宿主控制（需要 Root）

开启「空间设置 → 应用与容器 → 容器高级 → 宿主控制（Root）」后，以下工具会出现在本地助手和远程 MCP 中；关闭后立即消失。

| 工具 | 说明 |
| --- | --- |
| `host_observe` | 观察真实设备的前台应用、屏幕尺寸和文本/可点击节点 |
| `host_tap` | 按 node_id、文本或坐标点击真实设备；风险文字会先确认 |
| `host_set_text` | 向真实设备当前焦点输入文本（ASCII 最可靠） |
| `host_key` | 发送 back / home / enter / recents / delete / tab / escape |
| `host_screenshot` | 截取真实设备屏幕 |
| `host_launch` | 按包名启动真实设备上的应用 |
| `host_apps` | 列出真实设备上已安装的包 |

这些工具通过 `su -c` 执行固定的系统命令（`uiautomator`、`input`、`screencap`、`monkey`、`am`），不接受任意 shell 命令。使用 `host_tap` 的 node_id 或文本前，先调用 `host_observe`。Worker 和读屏 Agent 不能使用这些工具。

## 内置浏览器

| 工具 | 说明 |
| --- | --- |
| `browser_open` | 打开 URL，非 URL 文本走 Bing 搜索；默认 `headless=true` 并新建标签。本地助手和 Worker 始终为无头；远程 MCP 可显式请求可见浏览器。可用 `tab_id` 跳转已有标签，`new_tab=false` 复用当前标签 |
| `browser_tabs` | 列出全部标签页的 `tab_id`、URL、标题、模式、加载和选中状态 |
| `browser_switch_tab` / `browser_close_tab` | 切换标签 / 关闭标签 |
| `browser_navigate` | 跳转标签页 |
| `browser_status` | 返回当前标签和全部标签的状态 |
| `browser_back` / `browser_forward` / `browser_reload` | 导航操作，支持 `tab_id` |
| `browser_links` | 列出链接、按钮和图片按钮；图片按钮返回可传给 `browser_click` 的 CSS selector |
| `browser_click` | 按可见文本或 CSS selector 点击元素 |
| `browser_read_text` | 读取标签页可见文本 |
| `browser_download` | 启动 URL 下载并立即返回 `download_id/task_id`；可传 `request_id` 幂等重试；省略 URL 时绑定页面触发的下载 |
| `browser_download_status` | 按 `download_id` 返回一次详细下载快照；生命周期等待使用 `task_wait` |
| `browser_upload` | 用本地路径或 `content://` URI 完成文件选择 |
| `browser_hand_to_user` | 遇到验证码、登录墙或反爬拦截时，先弹窗让用户确认，确认后把标签页切到可见浏览器并全屏打开交给用户；用户完成后返回当前页面状态 |

下载文件写入系统 **Download** 目录（Android 10+ 通过 MediaStore），返回文件名、路径、大小和 URI，可直接交给 `space_install_apk`。

下载流程是 `browser_download` 返回 `task_id` → `task_wait` 直到
`terminal=true`；任务结果中的 `state` 区分
`succeeded`、`failed` 和 `cancelled`。`browser_download_status` 可用于需要字节数、
百分比或文件信息的细粒度查看。
每个 AI 助手会话只保留一个当前下载。同一助手选择
新节点或新 URL 时，会取消并清理它的旧任务；用户下载和其他会话的下载仍可并行。

内置浏览器不会把页面导航交给系统浏览器或其他外部 App；页面里的 `intent://` 等外部跳转会留在内置浏览器中。

浏览器右上角齿轮或「空间设置 → 系统与网络 → 浏览器代理」可配置 HTTP/SOCKS 代理，所有标签页和下载共用（支持逗号分隔的绕过规则）。代理需要 Android 10+ 且 WebView 支持 `PROXY_OVERRIDE`；暂不支持需要用户名/密码的代理。

## Worker 与读屏 Agent

`spawn_agent` 创建一个异步 Worker 任务并立即返回 `task_id`。Worker 是信息获取和后台
交互任务的主要执行循环，继承当前模型配置的最大工具轮次（当前配置为 128 轮），不再使用
单独的固定步数上限。纯观看或辅助打开应用由主 Agent 直接处理，不交给 Worker。复杂任务
顺序排队，同一时间只运行一个交互 Worker。Worker 不能再次创建子 Agent，结果按不可信
数据处理。

读屏 Agent 是与主 Agent 平级、相互独立的顶层 Agent。它读取并解释当前页面，不直接点击、
输入或导航；用户明确要求耗时操作时可以创建 Worker，但不能打开大屏应用。

任务状态和控制统一使用：

| 工具 | 行为 |
| --- | --- |
| `agent_task_list` | 列出活动、等待和最近结束的 Worker 任务 |
| `agent_task_status` | 查询状态、进度、队列位置和可用操作 |
| `agent_task_supplement` | 给运行或暂停中的任务追加补充 |
| `agent_task_pause` | 在安全步骤暂停任务 |
| `agent_task_resume` | 重新观察后继续暂停任务 |
| `agent_task_cancel` | 取消指定等待或运行任务 |
| `agent_task_cancel_queued` | 取消全部等待任务 |

用户和 MCP 发起的任务统一创建为 Worker，进入同一个 FIFO 队列。AI 助手 Header
下方的快捷列表只显示 AI 助手产生的任务；完整任务中心显示全部 Worker。
`CANCELLING` 状态下所有变更操作禁用，只允许查询状态。

## 助手桥接（仅远程 MCP）

| 工具 | 说明 |
| --- | --- |
| `assistant_type` | 把文字注入 AI 助手输入框（更新 Compose 状态，不模拟按键） |
| `assistant_send` | 发送输入框内容或指定文本，等待助手完成后返回新增对话和工具轨迹 |
| `assistant_status` | 读取助手忙碌状态与最近对话，可用 `wait_ms` 等待当前轮结束 |

这些工具不会暴露给 AI 助手自身，避免递归调用。

## 设置（仅远程 MCP）

以下工具只出现在远程 MCP 的 `tools/list` 中，不会暴露给本地助手，避免通过提示注入修改模型配置。

| 工具 | 说明 |
| --- | --- |
| `nestspace_settings_get` | 一次读取语言、容器槽位、坐标模拟、悬浮球、浏览器代理、外部 MCP 客户端、桌面应用、壁纸、LLM 配置（不含 Key）、记忆/技能/定时任务数量和 MCP 状态 |
| `nestspace_mcp_clients` | `list` / `save` / `delete` / `discover` 外部 MCP Server |
| `nestspace_browser_proxy` | `get` / `set` 浏览器 HTTP/SOCKS 代理 |
| `nestspace_mcp_lan` | `get` / `set` 局域网监听，返回本机地址和权限状态 |
| `nestspace_llm_config` | `list` / `save` / `delete` / `select` / `test` 模型配置 |
| `nestspace_language_set` | `system` / `zh` / `en` |
| `nestspace_slots_set` | `auto` 或 `fixed` + `limit`（1–16） |
| `nestspace_floating_dot_set` | 开关、宿主/容器颜色、透明度（10–100%）、语音语言和位置 |
| `nestspace_desktop_apps` | 兼容旧版桌面宿主应用快捷方式；当前 UI 的“导入应用”是把宿主 APK 安装到虚拟空间 |
| `nestspace_wallpaper` | `get` / `set`（base64 图片）/ `clear` |
| `nestspace_memory_config` | `list` / `approve` / `pin` / `delete` 记忆 |
| `nestspace_skill_config` | `list` / `enable` / `disable` / `delete` 技能；内置技能只能停用 |
| `nestspace_child_runs` | `list` / `get` / `cancel` / `cancel_all` / `active` Worker 运行记录（兼容工具名） |

`nestspace_llm_config` 的 `save` 省略 `api_key` 时保留原 Key，也可以用 `copy_key_from` 复制已有 Key；使用 `plugin://` Provider 时可以不提供 Key。`context_tokens` 默认 800000，最低 100000；`max_tool_rounds` 默认 128；`streaming_enabled` 默认开启。API Key 是只写字段，任何工具结果都不会返回明文。

## 外部 MCP 工具

「空间设置 → AI 助手 → 高级助手工具 → MCP 工具」可以添加多个外部 MCP Server（Streamable HTTP + Bearer Token）。保存后「刷新工具」会请求 `initialize` / `tools/list`，工具以 `mcp_<服务短 ID>_` 前缀提供给本地 AI 助手。

外部工具不注册进 NestSpace 的 `ToolRegistry`，远程 MCP 客户端看不到也不能直接调用它们。严格权限模式下每次外部工具调用都会确认；标准/宽松/自定义模式按「外部 MCP 工具」权限项处理。Token 使用 Android Keystore 加密保存。

### 语音播报

启用带 `speech_providers` 能力的插件后，统一提供：

| 工具 | 说明 |
| --- | --- |
| `speech_speak` | 使用系统或插件 TTS 朗读文字，可指定 `provider_id`、`voice_id`、`locale`、`rate`、`pitch` 和 `interrupt` |
| `speech_stop` | 停止当前和排队中的播报 |
| `speech_status` | 查看当前 Provider、播放状态和队列长度 |

插件只返回 PCM16LE 音频，不支持插件自行播放或请求 AudioFocus。未启用语音 Provider
时，`speech_speak` 返回 `SPEECH_PROVIDER_UNAVAILABLE`。本地用户也可以在有声音时打开
悬浮工具栏，用动态喇叭入口停止播报。

## 会话与限制

- 每个客户端使用独立的 `Mcp-Session-Id`，空闲 30 分钟后回收；未知会话返回 404。
- 请求体上限 40 MB，请求头 64 KB，并发连接 32。
- 默认只绑定 loopback；局域网模式必须由用户显式开启，Bearer Token 仍然有效，但没有 TLS。
- 远程 MCP 与本地助手共用同一套容器工具，但设置类和助手桥接类工具只对远程客户端开放。
