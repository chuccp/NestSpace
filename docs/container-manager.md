# NestSpace 容器目标架构与统一管理设计

- 状态：目标架构设计
- 设计方式：从容器能力重新设计，不以现有代码结构、类名或入口为约束
- 实现方式：一次性整体调整，不保留旧目录、旧入口或兼容双结构
- 统一代码根目录：`app/src/main/java/com/coke/nestspace/container`
- 统一外部入口：`ContainerManager`
- 外部契约目录：`container/sdk`
- 外部模型目录：`container/model`
- 默认实现目录：`container/host`

文档导航：

1. 设计目标与功能范围；
2. 架构原则、模块划分和依赖方向；
3. 目标代码目录；
4. 统一入口 `ContainerManager` 和公开模型；
5. 应用、APK、运行时、进程、UI、Mirror 和预览设计；
6. 插件协作、能力、作用域和运行时 Hook；
7. 并发、操作事件和一致性；
8. 一次性整体调整与合入条件；
9. 测试矩阵和最终架构结果。

## 1. 设计目标

NestSpace 容器需要形成一个清晰、可维护、可测试的整体，而不是在当前类上继续增加
转发层或兼容入口。

目标：

1. 所有纯容器实现统一位于 `com.coke.nestspace.container`；
2. UI、Agent、MCP、诊断页和插件 Host 适配器统一通过 `ContainerManager` 使用容器；
3. 容器内部按业务能力划分模块，模块职责单一，不允许循环依赖；
4. APK 资产、应用记录、运行时、进程、屏幕控制、Mirror、系统服务和诊断边界清晰；
5. 容器代码只能依赖容器下层接口、通用核心能力和 Android 平台 API；
6. 全部容器外部调用使用类型化请求、结果、错误和事件；
7. 一次性完成整体目录调整，不接受新旧结构并存；
8. 调整完成后，现有用户能力不能减少。

`ContainerManager` 是唯一外部门面，但不是所有逻辑的实现者。它只负责：

- 接收外部请求；
- 参数和状态校验；
- 获取并发锁；
- 编排内部模块调用顺序；
- 将内部结果转换为公开模型；
- 发布操作状态。

APK 复制和校验、应用记录、进程分配、View 树操作、Mirror 生命周期、权限存储和自检
必须由独立内部模块完成。

## 2. 功能范围

目标架构必须覆盖以下用户能力。

### 2.1 应用与 APK

- 导入单个 APK；
- 导入 base APK + split APK；
- 从宿主已安装应用导入 APK；
- 检测重复安装；
- 新装、更新、拒绝不合法安装；
- 保留实例和数据完成 APK 更新；
- 拒绝签名不一致、低 `minSdk`、不兼容安全环境和缺少 base 的安装；
- 查询 APK 版本、签名、ABI、大小和 split 信息；
- 卸载应用并清理 APK、实例、数据和相关运行时状态。

### 2.2 实例

- 默认实例；
- 创建新实例；
- 启动指定实例；
- 删除单个实例；
- 清空单个实例数据；
- 实例数据目录、权限、快捷方式和缓存相互隔离。

### 2.3 启动与进程

- 可见启动；
- 无头启动；
- 后台启动；
- 指定目标 Activity；
- 启动静态和动态快捷方式；
- 多开；
- 停止应用；
- 查看和管理运行进程；
- 进程槽位数量、内存策略和前后台切换。

### 2.4 屏幕与宿主展示

- 读取容器 View 树；
- 按节点或文本点击；
- 坐标点击；
- 输入文本；
- 返回键；
- 等待文本；
- 高亮节点；
- 截图；
- 无头 Mirror；
- Mirror 前后台和返回键转发；
- Agent 实时预览。

### 2.5 目标应用系统能力

- PackageManager；
- 权限；
- Activity；
- Service；
- Provider；
- BroadcastReceiver；
- JobScheduler；
- 通知；
- 快捷方式；
- 账户；
- 位置；
- GMS；
- ClassLoader、资源和 native 库加载；
- 目标 Application 生命周期。

### 2.6 诊断和恢复

- 容器自检；
- 运行环境诊断；
- 崩溃标记；
- APK 完整性检查；
- 安装事务恢复；
- APK 和实例存储统计；
- 中断事务和孤立目录清理。

### 2.7 插件协作

- 插件通过 `plugin-api` 使用容器，不直接依赖 `ContainerManager`；
- 插件按 Manifest 能力和容器作用域访问空间、应用、APK、UI 和诊断；
- Agent 工具插件可以间接使用容器；
- 运行时代理插件可以在启动前选择容器、宿主回退或阻止；
- `RUNTIME_HOOKS` 插件可以在目标 Application/Activity 中注册版本化 Hook；
- 插件操作使用 Java `CompletableFuture` 和可取消 Operation；
- 插件停用、卸载或宿主退出时释放其操作、订阅和 Hook；
- 插件异常、超时和权限拒绝不能破坏主容器状态。

## 3. 架构原则

### 3.1 能力优先

模块按业务能力划分，不按现有文件名或旧包名划分。旧实现只用于确认功能范围，
不要求任何旧类继续存在。

### 3.2 单一外部入口

所有容器外部调用只通过 `ContainerManager`。内部模块之间可以调用各自公开的内部
接口，但不能把内部对象暴露给 UI、Agent、MCP 或插件。

### 3.3 状态所有权唯一

每类状态只能有一个所有者：

| 状态 | 所有者 |
| --- | --- |
| 已安装应用和实例 | 应用记录模块 |
| APK 文件和安装事务 | APK 模块 |
| 运行进程和槽位 | 进程模块 |
| 容器 Session 和运行环境 | 运行时模块 |
| View 树和截图结果 | 容器控制模块 |
| Mirror 窗口和 VirtualDisplay | Mirror 模块 |
| 权限覆盖 | 系统服务/权限模块 |
| 崩溃和自检结果 | 诊断模块 |
| 容器和浏览器共用的预览展示 | Agent 预览模块 |

任何模块都不能复制其他模块的状态所有权。

### 3.4 平台层在外围

Android Activity、Service、Provider、Receiver 和 Binder 实现属于平台层。
平台层可以调用内部用例，但内部业务模块不能反向依赖平台层。

### 3.5 不使用双结构

整体调整完成后：

- 不存在旧目录和新目录并存；
- 不存在旧入口和新入口并存；
- 不存在旧模型和新模型同时对外；
- 不存在旧包名 re-export；
- 不存在为了兼容旧调用而保留的公共 Adapter。

### 3.6 一次性整体调整

所有容器目录、包名、import、Manifest、AIDL、反射引用、统一入口和调用方必须在
同一次代码整体调整中切换完成。允许在本地分步骤准备，但最终代码状态必须一次到位。

## 4. 模块划分

### 4.1 模块总表

| 模块 | 目标包 | 职责 | 可见性 |
| --- | --- | --- | --- |
| SDK | `container/sdk` | 外部入口、请求、结果、事件、操作和跨模块端口 | 对外 |
| Model | `container/model` | 容器业务模型 | 对外 |
| Host | `container/host` | `ContainerManager` 实现、Adapter、事务编排和并发策略 | 内部 |
| App | `container/app` | 应用记录、实例记录、应用查询和卸载协调 | 内部 |
| APK | `container/apk` | APK 输入、解析、校验、摘要、事务安装、完整性和清理 | 内部 |
| APK API | `container/apk/api` | APK descriptor、组件信息和只读 APK 元数据契约 | 内部契约 |
| Storage | `container/storage` | 状态文件、索引、迁移和持久化 | 内部 |
| Runtime API | `container/runtime/api` | 运行时环境、Session 和宿主 Hook 端口 | 内部契约 |
| Process API | `container/process/api` | 进程键、进程查询和 Session 标识端口 | 内部契约 |
| IPC API | `container/ipc/api` | Binder 和跨进程交互端口 | 内部契约 |
| Launch Port | `container/app/launch` | 应用模块启动 Android 容器的抽象端口 | 内部契约 |
| Runtime | `container/runtime` | Context、ClassLoader、Application、Activity、资源和 Hook | 内部 |
| Process | `container/process` | Slot 分配、进程状态、内存、关闭和进程键 | 内部 |
| IPC | `container/ipc` | AIDL、Broker、Remote Client 和跨进程调用 | 内部 |
| Control | `container/control` | View 树、点击、输入、等待和截图 | 内部 |
| Mirror | `container/mirror` | VirtualDisplay、Mirror Window 和返回键桥接 | 内部 |
| Services | `container/services` | PackageManager、权限、通知、Job、位置、账户、快捷方式、GMS | 内部 |
| Diagnostics | `container/diagnostics` | 自检、崩溃记录、环境诊断和存储审计 | 内部 |
| Settings | `container/settings` | 容器槽位、指示器和其他全局设置 | 内部 |
| Platform | `container/platform` | Activity、Service、Provider、Receiver、Factory 和 Binder 实现 | Manifest 可见 |
| Agent Preview | `features/agent/preview` | 容器和浏览器共用的助手预览展示 | App 功能层 |
| Plugin API | `plugin-api` | 纯 Java 11 的容器 DTO、异步 API、事件和运行时扩展契约 | 对外 SDK |
| Plugin Bridge | `plugins/host/container` | 将插件 API 适配到 `ContainerManager` 和运行时端口 | 内部适配层 |

### 4.2 模块职责边界

| 功能 | 应有模块 | 不应放入 |
| --- | --- | --- |
| APK 复制、split 校验、签名和摘要 | APK | Activity、进程池 |
| 已安装应用、实例和数据目录 | App/Storage | UI、Mirror |
| 目标 Activity 创建和 Application 生命周期 | Runtime | Host、UI |
| Slot 分配、进程存活和关闭 | Process | App、APK |
| View 树解析、点击和截图 | Control | Process、APK |
| VirtualDisplay 和 Mirror Window | Mirror | Control、APK |
| 权限授予和撤销 | Services/Permission | Mirror、UI |
| 自检和崩溃记录 | Diagnostics | APK 写事务 |
| 容器与浏览器实时预览 | Agent Preview | Container Manager |
| AndroidManifest 组件 | Platform | 业务模块 |
| 插件容器 API 和权限检查 | Plugin Bridge | Container 核心、Plugin 页面 |
| 运行时代理/Hook 注册 | Runtime API + Plugin Bridge | Agent、UI |

### 4.3 依赖方向

依赖图必须保持无环：

```text
features/agent/preview
        |
        v
      sdk  -----> model
        ^
        |
      host
        |
        +-------> app ------> storage
        |          |  \
        |          |   +--> apk ------> storage
        |          |            |
        |          |            +------> apk/api
        |          |
        |          +--> runtime/api
        |          +--> process/api
        |          +--> launch port
        |
        +-------> runtime ----> model + apk/api + services
        |          \----------> runtime/api + process/api + ipc/api
        |
        +-------> process ----> process/api
        +-------> ipc --------> ipc/api
        +-------> services ---> model + apk/api + runtime/api + ipc/api + process/api
        +-------> control ----> process/api + ipc/api
        +-------> mirror -----> process/api
        +-------> diagnostics -> app + apk + runtime
        +-------> settings ----> model + storage

platform ----> app/launch + runtime + process + ipc + control + services + settings

plugin-api
    ^
    |
plugins/host/container ----> sdk + model
        |
        +-------------------> runtime/api
        +-------------------> app/launch policy port
```

允许依赖表：

| 模块 | 允许依赖 |
| --- | --- |
| `model` | 无业务依赖 |
| `apk/api` | `model` |
| `runtime/api` | `model` |
| `process/api` | `model` |
| `ipc/api` | `model` |
| `sdk` | `model`、Android 边界类型 |
| `storage` | `model` |
| `apk` | `model`、`apk/api`、`storage` |
| `app` | `model`、`storage`、`apk`、`runtime/api`、`process/api`、Launch Port |
| `runtime` | `model`、`apk/api`、`services`、`runtime/api`、`process/api`、`ipc/api` |
| `process` | `model`、`process/api`、`ipc/api` |
| `ipc` | `model`、`runtime/api`、`process/api`、`ipc/api` |
| `services` | `model`、`apk/api`、`runtime/api`、`ipc/api`、`process/api` |
| `control` | `model`、`process/api`、`ipc/api`、`control/model` |
| `mirror` | `model`、`process/api`、Android Window API |
| `diagnostics` | `model`、`app`、`apk`、`runtime` |
| `settings` | `model`、`storage` |
| `host` | `sdk`、`model` 和全部内部模块 |
| `platform` | `model`、Launch Port、`runtime`、`process`、`ipc`、`control`、`services`、`settings` |
| `plugin-api` | 无容器实现依赖，只含纯 Java 公共类型 |
| `plugins/host/container` | `plugin-api`、`sdk`、`model`、`runtime/api`、Launch Policy Port |

规则：

1. `model` 不依赖任何实现模块；
2. `sdk` 只依赖 `model` 和必要的 Android 边界类型；
3. `host` 可以依赖所有内部模块，但只实现编排，不实现领域算法；
4. `apk/api`、`runtime/api`、`process/api`、`ipc/api` 和 Launch Port 属于下层契约，
   不得依赖 APK、Runtime、Process、IPC 或 Platform 的具体实现；
5. 内部模块通过 API 端口通信，不能跨层引用具体实现；
6. `platform` 位于最外层，任何内部模块都不能依赖 `platform`；
7. `features/agent/preview` 只依赖 SDK 的 PreviewSink 和 model；
8. `ContainerManager` 不直接依赖 `platform`，通过 Launch Port 注入 Android 启动实现。
9. `services` 不依赖 Runtime core；Runtime 可以使用 Services，反向只允许依赖
   `runtime/api`。
10. 容器核心不依赖 `plugin-api` 或 Plugin Bridge；插件能力由端口和 Host 注入。
11. Plugin Bridge 不直接访问容器内部存储、进程池、UI 控制器或平台组件。

### 4.4 跨模块端口

为了避免循环依赖，明确以下端口：

| 端口 | 定义位置 | 实现位置 | 使用方 |
| --- | --- | --- | --- |
| `ContainerLaunchPort` | `container/app/launch` | `container/platform` | App/Host |
| `RuntimeEnvironmentPort` | `container/runtime/api` | Runtime | Process/IPC/Services |
| `ProcessLookupPort` | `container/process/api` | Process | App/Control/IPC |
| `ContainerIpcPort` | `container/ipc/api` | IPC | Control/Process/Services |
| `ContainerPreviewSink` | `container/sdk/presentation` | Agent Preview | Host/Runtime |
| `PermissionPort` | `container/services/permission/api` | Services | Host/Runtime |

端口只传业务参数和值对象，不暴露 Activity、Service、进程池或文件对象。

## 5. 目标目录

```text
app/src/main/java/com/coke/nestspace/
  container/
    sdk/
      ContainerManager.kt
      request/
        AppRequests.kt
        ApkRequests.kt
        LaunchRequests.kt
        RuntimeRequests.kt
        ControlRequests.kt
      result/
        ContainerResult.kt
        ContainerError.kt
      event/
        ContainerEvent.kt
        ContainerEventRecord.kt
      operation/
        ContainerOperation.kt
        ContainerOperationRegistry.kt
      presentation/
        ContainerPreviewSink.kt

    model/
      ContainerApp.kt
      ContainerInstance.kt
      ContainerLaunch.kt
      ContainerShortcut.kt
      ContainerProcess.kt
      ContainerSettings.kt
      ContainerPermission.kt
      ContainerDiagnostics.kt
      ContainerScreen.kt
      ApkModels.kt

    host/
      DefaultContainerManager.kt
      adapter/
        AppManagerAdapter.kt
        ApkManagerAdapter.kt
        RuntimeManagerAdapter.kt
        ProcessManagerAdapter.kt
        ControlManagerAdapter.kt
        MirrorManagerAdapter.kt
        PermissionManagerAdapter.kt
        DiagnosticsManagerAdapter.kt
        PreviewManagerAdapter.kt
      policy/
        InstallPolicy.kt
        LaunchPolicy.kt
        ConcurrencyPolicy.kt
        ConfirmationPolicy.kt

    app/
      InstalledAppRepository.kt
      InstalledAppProjector.kt
      InstalledAppResolver.kt
      AppLaunchCoordinator.kt
      InstanceRepository.kt
      InstanceDataManager.kt
      launch/
        ContainerLaunchPort.kt
        ContainerLaunchRequest.kt

    apk/
      api/
        ApkDescriptor.kt
        ApkComponentInfo.kt
        ApkSplitInfo.kt
      ApkInstaller.kt
      ApkInputStager.kt
      ApkInspector.kt
      ApkValidator.kt
      ApkPayloadStore.kt
      ApkTransactionJournal.kt
      ApkVerifier.kt
      ApkReconciler.kt

    storage/
      ContainerStateStore.kt
      ContainerStateModels.kt
      ContainerStateMigration.kt
      ContainerStorageLayout.kt

    runtime/
      api/
        RuntimeEnvironmentPort.kt
        RuntimeSessionInfo.kt
        RuntimeHostHooks.kt
        RuntimePolicyPort.kt
        RuntimeHookPort.kt
      core/
        RuntimeEnvironment.kt
        RuntimeEnvironmentRegistry.kt
        RuntimeDiagnostics.kt
      loader/
        ContainerClassLoader.kt
        NativeLibraryLoader.kt
        SharedLibraryResolver.kt
      session/
        ContainerSession.kt
        ContainerSessionFactory.kt
        TargetApplicationHost.kt
        TargetActivityHost.kt
        TargetLifecycle.kt
      context/
        ContainerContext.kt
        ContainerContextStorage.kt
        ContainerResources.kt
      application/
        TargetApplicationFactory.kt
        ApplicationBootstrap.kt
      hook/
        SystemServiceIdentity.kt
        WebViewIdentityHook.kt
        FragmentPagerHook.kt
        CrashGuard.kt
      compat/
        HiddenApiCompat.kt
        AndroidVersionCompat.kt

    process/
      api/
        ProcessLookupPort.kt
        ProcessKey.kt
        ProcessSnapshot.kt
      ContainerProcessPool.kt
      ContainerSlotState.kt
      ContainerProcessRouter.kt
      SlotMemoryPolicy.kt
      SlotProcessProbe.kt

    ipc/
      api/
        ContainerBroker.kt
        ContainerRemoteService.kt
        ContainerUiIpc.kt
      ContainerProcessBroker.kt
      ContainerRemoteServiceClient.kt
      ContainerRemoteProviderClient.kt
      ContainerRemoteBroadcastClient.kt
      ContainerRemoteContentObserverClient.kt

    control/
      ContainerUiClient.kt
      ContainerUiController.kt
      ContainerUiKeepAlive.kt
      ContainerScreenReader.kt
      ContainerScreenshotter.kt
      model/
        ContainerBounds.kt
        ContainerUiNode.kt
        ContainerUiSnapshot.kt

    mirror/
      ContainerMirrorHost.kt
      ContainerMirrorWindow.kt
      ContainerMirrorScale.kt

    services/
      package/
        ContainerPackageManager.kt
        VirtualPackageRegistry.kt
      permission/
        PermissionPort.kt
        ContainerPermissionStore.kt
        ContainerPermissions.kt
      identity/
        ContainerIdentity.kt
        HostIdentity.kt
        ProcessIdentity.kt
        SystemServiceIdentity.kt
      intent/
        ContainerIntentResolver.kt
        ContainerIntentFilter.kt
      broadcast/
        ContainerBroadcastManager.kt
        ContainerBroadcastRouter.kt
      provider/
        ContainerProviderManager.kt
        ContainerContentResolver.kt
        VirtualContentResolver.kt
        ProviderRegistry.kt
      notification/
        ContainerNotificationBridge.kt
      job/
        ContainerJobScheduler.kt
      account/
        VirtualAccountManager.kt
      location/
        ContainerLocationManager.kt
      shortcut/
        ContainerShortcutManager.kt
        ContainerShortcutStore.kt
        ContainerShortcutRecord.kt
      gms/
        GmsBridge.kt

    diagnostics/
      ContainerSelfCheck.kt
      ContainerSelfCheckReport.kt
      ContainerCrashStore.kt
      RuntimeDiagnosticsWriter.kt
      ContainerStorageAuditor.kt

    settings/
      ContainerSettingsRepository.kt
      ContainerSlotSettings.kt
      ContainerIndicatorSettings.kt

    platform/
      activity/
        ContainerLaunchProxyActivity.kt
        ContainerHostActivity.kt
        SlotHostActivity.kt
        SlotIsolatedHostActivity.kt
        AndroidContainerLaunchPort.kt
      service/
        ContainerUiService.kt
        ContainerSlotUiService1.kt
        ...
        ContainerSlotUiService16.kt
        ContainerRemoteService.kt
        ContainerSlotRemoteService1.kt
        ...
        ContainerSlotRemoteService16.kt
        ContainerProcessBrokerService.kt
      provider/
        ContainerProviderRegistry.kt
      receiver/
        ContainerReceiver.kt
      factory/
        ContainerAppComponentFactory.kt
        ContainerAppWidgetManager.kt

  features/
    agent/
      preview/
        AssistantPreview.kt
        AssistantPreviewFrame.kt
        ContainerPreviewSinkAdapter.kt

  plugins/
    host/
      container/
        ContainerPluginHost.kt
        ContainerPluginApiImpl.kt
        ContainerPluginPolicy.kt
        ContainerPluginEventBridge.kt
        ContainerRuntimePolicyAdapter.kt
        ContainerRuntimeHookAdapter.kt
```

AIDL 单独位于：

```text
app/src/main/aidl/com/coke/nestspace/container/ipc/api/
  IContainerBroker.aidl
  IContainerRemoteService.aidl
  IContainerUi.aidl
```

Manifest 和 AIDL 使用最终包名；生成类和实现类路径必须同步更新。

插件 SDK 位于独立 Gradle 模块：

```text
plugin-api/src/main/java/com/coke/nestspace/plugin/
  PluginHostApi.java
  PluginCapability.java
  PluginContainerApi.java
  PluginContainerAppsApi.java
  PluginContainerApkApi.java
  PluginContainerRuntimeApi.java
  PluginContainerScreenApi.java
  PluginContainerDiagnosticsApi.java
  PluginContainerOperation.java
  PluginContainerResult.java
  PluginContainerException.java
  PluginContainerApp.java
  PluginContainerInstance.java
  PluginContainerProcess.java
  PluginContainerApkInfo.java
  PluginContainerLaunchRequest.java
  PluginContainerLaunchResult.java
  PluginContainerApkInspectRequest.java
  PluginContainerApkInspectResult.java
  PluginContainerApkInstallRequest.java
  PluginContainerScreenshot.java
  PluginContainerIcon.java
  PluginContainerEventListener.java
```

插件 SDK 只使用 Java 11、普通接口、枚举、final class、List/Set 和
`CompletableFuture`，不暴露 Kotlin、Compose、Activity、ClassLoader 或 Binder 对象。

目录规则：

1. `sdk` 不引用任何内部实现；
2. `model` 不包含 Compose、Activity、Bitmap 或 ImageBitmap；
3. `host` 不出现 APK 文件操作、View 遍历、进程杀灭和权限文件读写；
4. `platform` 只放 Android 系统组件和适配器；
5. `control/model` 只放屏幕控制 DTO；
6. `features/agent/preview` 不属于容器包；
7. `plugins/host/container` 是插件到容器的适配层，不属于容器核心；
8. 根目录不保留实现类。

## 6. 统一入口

### 6.1 创建方式

```kotlin
object AppGraph {
    fun container(context: Context): ContainerManager
}
```

业务调用：

```kotlin
val container = AppGraph.container(context)
```

`ContainerManager` 是进程级单例，由 `AppGraph` 持有。UI、Agent 和 MCP 共享同一个
实例和同一份应用状态。这里的“进程级”指宿主主进程；`:c1..:c16` 容器进程不创建
Manager，而是直接使用 Runtime、Process API 和 IPC 端口。

`operations` 只在当前宿主主进程内有效。需要跨进程重启恢复的 Agent/MCP 任务由外层
任务系统持久化，不能把 Manager 的内存操作列表当作持久任务数据库。

### 6.2 接口

```kotlin
interface ContainerManager {
    val apps: StateFlow<List<ContainerApp>>
    val operations: StateFlow<List<ContainerOperationInfo>>

    // 应用
    suspend fun refreshApps(
        spaceId: String
    ): ContainerResult<List<ContainerApp>>

    suspend fun app(
        spaceId: String,
        packageName: String
    ): ContainerResult<ContainerApp>

    suspend fun appIcon(
        spaceId: String,
        packageName: String,
        sizePx: Int = 96
    ): ContainerResult<ContainerIcon>

    suspend fun uninstall(
        spaceId: String,
        packageName: String
    ): ContainerResult<Unit>

    // APK
    suspend fun inspectApk(
        request: ApkInspectRequest
    ): ContainerResult<ApkInspection>

    fun startInstall(
        request: ApkInstallRequest
    ): ContainerOperation<ApkInstallResult>

    suspend fun verifyApk(
        spaceId: String,
        packageName: String
    ): ContainerResult<ApkVerification>

    suspend fun reconcile(
        spaceId: String
    ): ContainerResult<ReconcileReport>

    // 实例和启动
    suspend fun createInstance(
        spaceId: String,
        packageName: String
    ): ContainerResult<ContainerInstance>

    suspend fun deleteInstance(
        spaceId: String,
        packageName: String,
        instanceId: String
    ): ContainerResult<Unit>

    suspend fun clearInstanceData(
        spaceId: String,
        packageName: String,
        instanceId: String
    ): ContainerResult<Unit>

    suspend fun launch(
        request: ContainerLaunchRequest
    ): ContainerResult<ContainerLaunch>

    suspend fun launchShortcut(
        request: ContainerShortcutLaunchRequest
    ): ContainerResult<ContainerLaunch>

    suspend fun stop(
        spaceId: String,
        packageName: String
    ): ContainerResult<Unit>

    suspend fun shortcuts(
        spaceId: String,
        packageName: String
    ): ContainerResult<List<ContainerShortcut>>

    suspend fun shortcutIcon(
        spaceId: String,
        packageName: String,
        shortcutId: String,
        sizePx: Int = 64
    ): ContainerResult<ContainerIcon>

    // 进程
    suspend fun runningProcesses(): ContainerResult<List<ContainerProcess>>

    fun findRunning(
        packageName: String,
        instanceId: String? = null
    ): ContainerProcess?

    fun resolveProcessSlot(
        packageName: String,
        targetProcess: String
    ): Int?

    suspend fun bringToFront(slot: Int): ContainerResult<Unit>
    suspend fun closeProcess(slot: Int): ContainerResult<Unit>

    suspend fun closeInstanceProcesses(
        packageName: String,
        instanceId: String
    ): ContainerResult<List<Int>>

    suspend fun closePackageProcesses(
        packageName: String
    ): ContainerResult<Int>

    // 设置
    suspend fun slotSettings(): ContainerResult<ContainerSlotSettings>
    suspend fun updateSlotLimit(limit: Int): ContainerResult<ContainerSlotSettings>

    suspend fun appearanceSettings(): ContainerResult<ContainerAppearanceSettings>

    suspend fun updateAppearanceSettings(
        settings: ContainerAppearanceSettings
    ): ContainerResult<ContainerAppearanceSettings>

    // 屏幕控制
    suspend fun observeScreen(slot: Int? = null): ContainerResult<ContainerScreenObservation>

    suspend fun screenshot(
        request: ContainerScreenshotRequest
    ): ContainerResult<ContainerScreenshot>

    suspend fun tapNode(slot: Int?, nodeId: String): ContainerResult<Unit>
    suspend fun tapText(slot: Int?, text: String): ContainerResult<Unit>
    suspend fun tapPoint(slot: Int?, x: Int, y: Int): ContainerResult<Unit>
    suspend fun setText(slot: Int?, nodeId: String, text: String): ContainerResult<Unit>
    suspend fun pressBack(slot: Int?): ContainerResult<Unit>
    suspend fun waitForText(slot: Int?, text: String, timeoutMs: Long): ContainerResult<Unit>

    suspend fun highlightNodes(
        slot: Int?,
        nodeIds: List<String>,
        durationMs: Long
    ): ContainerResult<Unit>

    // Mirror
    fun bindHost(activity: Activity)
    fun unbindHost(activity: Activity)
    fun onHostResumed(activity: Activity)
    fun onHostPaused(activity: Activity)
    fun setAssistantVisible(visible: Boolean)
    fun activeMirrorSlot(): Int
    fun isMirrorBackEnabled(): Boolean
    fun addMirrorBackListener(listener: (Boolean) -> Unit)
    fun removeMirrorBackListener(listener: (Boolean) -> Unit)
    suspend fun prepareMirror(showPanel: Boolean = true): ContainerResult<ContainerMirrorState>
    suspend fun promoteMirror(slot: Int): ContainerResult<Unit>
    fun hideMirror()

    // 权限、诊断和预览
    suspend fun permissions(
        request: ContainerPermissionRequest
    ): ContainerResult<ContainerPermissionState>

    suspend fun selfCheck(): ContainerResult<ContainerSelfCheckReport>
    suspend fun diagnostics(): ContainerDiagnostics

    suspend fun capturePreview(
        slot: Int?,
        label: String = "",
        maxWidth: Int = 640,
        quality: Int = 58
    ): ContainerResult<ContainerPreview>
}
```

### 6.3 状态来源

- `apps` 是已安装应用和实例状态的唯一响应式来源；
- `operations` 是当前进程内容器操作状态的唯一来源；
- `refreshApps()` 强制重新读取持久化状态并返回结果，不创建第二个状态流；
- 运行进程通过 `runningProcesses()` 获取快照，不属于应用持久化状态；
- UI 不再自行合并容器数据。

### 6.4 错误语义

```kotlin
@JvmInline
value class ContainerErrorCode(val value: String)

data class ContainerError(
    val code: ContainerErrorCode,
    val message: String,
    val retryable: Boolean = false,
    val details: Map<String, String> = emptyMap()
)

sealed interface ContainerResult<out T> {
    data class Success<T>(val value: T) : ContainerResult<T>
    data class Failure(val error: ContainerError) : ContainerResult<Nothing>
}
```

语义规则：

- 成功使用 `Success`；
- 业务失败使用 `Failure`；
- 快照查询允许“未找到”返回 `null`，但状态变更操作不能把失败编码成 `false`；
- 对外 JSON 使用 `code.value`，内部使用类型化常量；
- 不能把异常文本直接暴露成稳定错误码。

核心错误码包括：

```text
INVALID_ARGUMENT
APP_NOT_FOUND
INSTANCE_NOT_FOUND
APP_BUSY
LAUNCH_BLOCKED
BASE_APK_REQUIRED
MULTIPLE_BASE_APK
MULTI_PACKAGE
SIGNATURE_MISMATCH
SIGNATURE_INVALID
MIN_SDK_TOO_HIGH
SECURE_ENV_REQUIRED
ABI_MISMATCH
STORAGE_INSUFFICIENT
INSTALL_PLAN_CHANGED
INSTALL_FAILED
UNINSTALL_FAILED
OPERATION_CANCELLED
APK_CORRUPT
PERMISSION_DENIED
UI_UNAVAILABLE
MIRROR_UNAVAILABLE
SELF_CHECK_FAILED
```

## 7. 公开模型

公开模型位于 `container/model`，只表达跨模块语义。

```kotlin
data class ContainerApp(
    val spaceId: String,
    val packageName: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    val launcherActivity: String,
    val signatureSha256: String,
    val nativeAbis: Set<String>,
    val installedAt: Long,
    val updatedAt: Long,
    val state: ContainerAppState,
    val instances: List<ContainerInstance>,
    val apk: InstalledApkInfo
)

enum class ContainerAppState {
    READY,
    INSTALLING,
    UPDATING,
    UNINSTALLING,
    CORRUPT
}

data class ContainerInstance(
    val id: String,
    val createdAt: Long,
    val lastLaunchedAt: Long,
    val environmentVersion: Int,
    val lastProbeResult: String?
)

data class InstalledApkInfo(
    val bundleSha256: String,
    val totalBytes: Long,
    val parts: List<InstalledApkPart>,
    val splitNames: Set<String>
)

data class ApkPart(
    val fileName: String,
    val kind: ApkPartKind,
    val splitName: String?,
    val sizeBytes: Long,
    val sha256: String
)

data class InstalledApkPart(
    val kind: ApkPartKind,
    val splitName: String?,
    val sizeBytes: Long,
    val sha256: String
)

enum class ApkPartKind {
    BASE,
    SPLIT
}

data class ContainerLaunch(
    val spaceId: String,
    val packageName: String,
    val instanceId: String,
    val activity: String,
    val targetProcess: String?,
    val slot: Int?,
    val hostFallback: Boolean,
    val fallbackReason: String?,
    val restartedAfterCrash: Boolean
)

data class ContainerProcess(
    val packageName: String,
    val instanceId: String,
    val slot: Int,
    val targetProcess: String,
    val active: Boolean,
    val memoryKb: Long
)

data class ContainerShortcut(
    val id: String,
    val label: String,
    val targetActivity: String,
    val action: String?,
    val data: String?,
    val mimeType: String?,
    val categories: List<String>,
    val intentUri: String?
)

data class ContainerLaunchRequest(
    val spaceId: String,
    val packageName: String,
    val instanceId: String?,
    val headless: Boolean,
    val backgroundOnly: Boolean,
    val requestedActivity: String?
)

data class ContainerShortcutLaunchRequest(
    val spaceId: String,
    val packageName: String,
    val instanceId: String?,
    val shortcutId: String,
    val headless: Boolean,
    val backgroundOnly: Boolean
)

data class ContainerScreenshotRequest(
    val slot: Int?,
    val maxWidth: Int,
    val quality: Int,
    val rejectBlank: Boolean
)

data class ContainerIcon(
    val pngBytes: ByteArray,
    val width: Int,
    val height: Int
)

data class ContainerSlotSettings(
    val mode: Int,
    val limit: Int,
    val maximum: Int
)

data class ContainerAppearanceSettings(
    val indicatorEnabled: Boolean,
    val colorMode: ContainerIndicatorColorMode,
    val fixedColor: Long
)

enum class ContainerIndicatorColorMode {
    AUTO,
    FIXED
}

data class ContainerOperationInfo(
    val id: String,
    val kind: ContainerOperationKind,
    val state: ContainerOperationState,
    val progress: Double?,
    val message: String?
)

enum class ContainerOperationKind {
    INSTALL_APK,
    UNINSTALL_APP,
    DELETE_INSTANCE,
    CLEAR_DATA,
    RECONCILE
}

enum class ContainerOperationState {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class ContainerScreenObservation(
    val slot: Int,
    val payloadJson: String
)

data class ContainerScreenshot(
    val jpegBytes: ByteArray,
    val slot: Int,
    val width: Int,
    val height: Int
)

data class ContainerMirrorState(
    val visible: Boolean,
    val slot: Int?,
    val displayId: Int?
)

data class ContainerPreview(
    val jpegBytes: ByteArray,
    val slot: Int,
    val label: String,
    val capturedAt: Long
)

data class ContainerPermissionRequest(
    val spaceId: String,
    val packageName: String,
    val instanceId: String,
    val permission: String,
    val action: ContainerPermissionAction
)

enum class ContainerPermissionAction {
    QUERY,
    GRANT,
    REVOKE
}

data class ContainerPermissionState(
    val permission: String,
    val granted: Boolean
)

data class ContainerSelfCheckReport(
    val passed: Boolean,
    val checks: List<ContainerCheckResult>,
    val completedAt: Long
)

data class ContainerCheckResult(
    val id: String,
    val status: ContainerCheckStatus,
    val detail: String,
    val durationMs: Long
)

enum class ContainerCheckStatus {
    PASS,
    WARN,
    FAIL,
    SKIPPED
}

data class ContainerDiagnostics(
    val generatedAt: Long,
    val entries: Map<String, String>
)
```

模型规则：

- 不暴露 APK 路径、数据目录、文件句柄或内部类名；
- 不包含 `ImageBitmap`、Compose Modifier 或页面状态；
- 图标通过 `appIcon()` 返回 PNG 字节，由 UI 解码；
- `ContainerUiNode`、`ContainerUiSnapshot` 和 `ContainerBounds` 只属于
  `container/control/model`，不进入通用业务模型；
- 容器和浏览器共用的预览模型属于 `features/agent/preview`。

快捷方式对 UI 暴露稳定 `id` 和展示字段；多余的 Android `Bundle`、图标和内部 Intent
由快捷方式模块保存，`launchShortcut()` 只接收 `shortcutId`，不要求外部重建 Bundle。

## 8. 应用与实例

### 8.1 应用记录

`InstalledAppRepository` 管理：

- 已安装应用；
- 版本和签名；
- 启动 Activity；
- APK 文件摘要；
- 实例列表；
- 最近启动时间；
- 应用状态。

它不执行 APK 复制，也不直接启动 Activity。

### 8.2 启动协调

`AppLaunchCoordinator`：

1. 校验空间、包名和实例；
2. 读取 APK descriptor；
3. 校验 ABI；
4. 确定目标 Activity 和目标进程；
5. 请求 Process 分配 Slot；
6. 通过 `ContainerLaunchPort` 启动平台 Activity；
7. 更新最近启动时间；
8. 返回 `ContainerLaunch`。

`ContainerLaunchPort` 是 `app` 定义的接口，由 `platform` 实现。App 模块不引用
Android 容器 Activity。

### 8.3 实例

实例数据由 `InstanceDataManager` 管理：

- `files`
- `cache`
- `code_cache`
- `databases`
- SharedPreferences 命名空间
- native 库目录
- 外部存储实例目录
- 快捷方式
- 权限
- 崩溃标记

删除实例时停止该实例全部进程；清空数据时保留实例记录和已安装 APK。

## 9. APK 管理

### 9.1 输入

```kotlin
sealed interface ApkInput {
    data class ContentUri(val value: String) : ApkInput
    data class LocalFile(val path: String) : ApkInput
}

data class ApkInstallRequest(
    val spaceId: String,
    val inputs: List<ApkInput>,
    val mode: ApkInstallMode = ApkInstallMode.AUTO,
    val expectedPackageName: String? = null,
    val expectedVersionCode: Long? = null,
    val expectedBundleSha256: String? = null,
    val allowDowngrade: Boolean = false
)

enum class ApkInstallMode {
    AUTO,
    INSTALL_NEW,
    UPDATE
}
```

### 9.2 检查与计划

```kotlin
data class ApkInspection(
    val packageName: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    val signatureSha256: String,
    val nativeAbis: Set<String>,
    val parts: List<ApkPart>,
    val totalBytes: Long,
    val plan: ApkInstallPlan,
    val existingApp: ContainerApp?,
    val issues: List<ContainerIssue>
)

enum class ApkInstallPlan {
    NEW,
    UPDATE,
    UNCHANGED,
    REJECTED
}

data class ApkInstallResult(
    val plan: ApkInstallPlan,
    val app: ContainerApp,
    val installedBytes: Long,
    val warnings: List<ContainerIssue>
)

data class ApkVerification(
    val state: ApkVerificationState,
    val bundleSha256: String?,
    val issues: List<ContainerIssue>
)

enum class ApkVerificationState {
    VALID,
    MISSING_FILES,
    DIGEST_MISMATCH,
    INDEX_STALE,
    UNKNOWN
}

data class ReconcileReport(
    val repairedRecords: Int,
    val corruptedRecords: Int,
    val removedStagingDirectories: Int,
    val orphanedPayloads: Int,
    val reclaimedBytes: Long,
    val issues: List<ContainerIssue>
)

data class ContainerIssue(
    val code: String,
    val message: String,
    val severity: ContainerIssueSeverity
)

enum class ContainerIssueSeverity {
    INFO,
    WARNING,
    ERROR
}
```

判断规则：

`bundleSha256` 不是单个文件摘要，而是对全部 base/split 文件 SHA-256 排序后再次计算
的 bundle 摘要。这样文件选择顺序变化不会影响重复安装判断。

| 条件 | 计划 |
| --- | --- |
| 没有已安装应用 | `NEW` |
| 包名、版本和 payload 摘要一致 | `UNCHANGED` |
| 包名和签名一致，版本或 payload 不同 | `UPDATE` |
| 同包名但签名不同 | `REJECTED` |
| 低版本且未允许降级 | `REJECTED` |
| 多包、缺少 base、多个 base | `REJECTED` |

`NEW` 和 `UPDATE` 默认需要调用方确认；`UNCHANGED` 不写文件、不重启进程。

调用方确认后，`startInstall()` 会重新检查真实输入。若包名、版本或 payload 与
`expectedPackageName`、`expectedVersionCode`、`expectedBundleSha256` 不一致，安装失败并
返回 `INSTALL_PLAN_CHANGED`，避免确认内容与实际安装内容不同。

### 9.3 安装事务

1. 检查输入；
2. 检查大小和剩余空间；
3. 暂存 APK 并计算 SHA-256；
4. 解析 APK descriptor；
5. 校验包名、base/split、签名、`minSdk`、安全环境和 ABI 信息；
6. 生成安装计划；
7. 更新时停止目标的旧进程；
8. 在独立目录建立完整 APK bundle；
9. 再次校验移动后的摘要和签名；
10. 原子提交应用记录；
11. 发布应用状态；
12. 清理旧版本、staging 和事务日志。

### 9.4 存储布局

```text
filesDir/vspace/
  state/
    apps.json
    version
  apps/
    <package>/<install-id>/
      base.apk
      split-0.apk
      ...
  data/
    <package>/<instance-id>/
  staging/
    <operation-id>/
  transactions/
    <operation-id>.json
  cache/
    apk/
```

APK 文件不可变，安装完成后设为只读。实例数据与 APK 版本目录分离，因此更新 APK
不会删除实例数据。

### 9.5 完整性和恢复

`ApkVerifier` 校验：

- 文件存在；
- 文件大小；
- SHA-256；
- descriptor 索引；
- 包名、版本和签名是否与记录一致。

`ApkReconciler` 处理：

- 未提交 staging；
- 中断的事务；
- 状态已提交但旧 APK 未删除；
- 已无应用记录的孤立 APK；
- 损坏 APK；
- 过期缓存。

## 10. 运行时与进程

### 10.1 运行时

Runtime 负责：

- 目标 ClassLoader；
- APK 资源和 AssetManager；
- 目标 Application；
- 目标 Activity 生命周期；
- 目标 Context；
- native 库加载；
- 系统服务代理；
- WebView、Fragment 和 GMS Hook；
- Session 运行环境。

Runtime 不决定安装哪个 APK，不管理 UI 和外观设置。

### 10.2 进程

Process 负责：

- 16 个容器 Slot；
- 普通和隔离 Activity 映射；
- Slot 所有权；
- 进程存活检测；
- PSS 内存统计；
- 前后台切换；
- 槽位回收；
- 进程键和 Session 键。

Process 不修改 APK 记录，也不决定应用业务状态。

### 10.3 启动流程

```text
ContainerManager.launch()
  -> AppLaunchCoordinator
  -> Apk descriptor / ABI validation
  -> Process.acquireSlot()
  -> ContainerLaunchPort.start()
  -> Platform Host Activity
  -> Runtime Session
  -> Target Application / Activity
```

无头或后台启动前必须检查宿主后台 Activity 启动能力。缺少必要权限或宿主窗口条件时
返回 `LAUNCH_BLOCKED`，不能伪装成普通启动成功。

## 11. 屏幕、Mirror 和预览

### 11.1 Control

Control 只负责目标 UI 的读取和操作：

- View 树采集；
- 节点和文本匹配；
- 点击；
- 输入；
- 返回；
- 等待；
- 高亮；
- JPEG 截图。

Control 不启动进程，不修改应用状态。

### 11.2 Mirror

Mirror 负责宿主显示：

- VirtualDisplay；
- Surface 和缩放；
- Mirror Window；
- 前后台生命周期；
- 返回键转发；
- 自动关闭。

Mirror 不解析目标 View 树。

### 11.3 Agent Preview

Agent Preview 同时展示浏览器和容器预览，因此位于：

```text
features/agent/preview
```

容器通过 `ContainerPreviewSink` 输出：

```kotlin
interface ContainerPreviewSink {
    fun publish(frame: ContainerPreview)
    fun suppressTemporarily(suppressed: Boolean)
    fun clearContainer()
}
```

容器不持有浏览器预览状态，也不依赖 Agent 页面。

## 12. 系统服务、权限和诊断

### 12.1 Services

`container/services` 按系统能力拆分：

- `package`：PackageManager 和虚拟包索引；
- `permission`：权限查询、授予、拒绝；
- `identity`：包名、UID、进程和系统服务身份；
- `intent`：Intent 和组件解析；
- `broadcast`：广播；
- `provider`：Provider 和 ContentResolver；
- `notification`：通知；
- `job`：JobScheduler；
- `account`：账户；
- `location`：位置；
- `shortcut`：快捷方式；
- `gms`：GMS Binder。

### 12.2 Diagnostics

Diagnostics 负责：

- 容器自检；
- 设备能力；
- Slot 状态；
- APK 状态；
- View 树；
- 截图；
- 进程；
- WebView；
- MCP；
- 崩溃标记；
- 存储审计。

Diagnostics 只读业务状态；写操作由对应 Owner 执行。

## 13. 插件协作设计

### 13.1 边界

插件是独立的 Java 扩展，不属于容器内部代码。依赖方向固定：

```text
plugin-api         纯 Java 对外契约
    ^
    |
plugins/host/container
    |
    v
ContainerManager + Runtime API
```

规则：

1. 插件只依赖 `plugin-api`；
2. 插件不能引用 `container/*`、App 的 Kotlin 类型、Activity、ClassLoader 或 Binder；
3. `plugins/host/container` 负责权限检查、模型转换和异步桥接；
4. 所有容器读写最终仍经过 `ContainerManager`；
5. Runtime Hook 通过运行时端口接入，不绕过 Manager 获取容器文件或对象；
6. 插件异常、超时、卸载不能破坏容器状态。

### 13.2 新增插件能力

在现有 `PluginCapability` 上增加：

| Capability | 允许的操作 |
| --- | --- |
| `CONTAINER_READ` | 查询应用、实例、快捷方式、进程和只读设置 |
| `CONTAINER_APP_CONTROL` | 启动、停止、创建/删除实例、清空实例数据 |
| `CONTAINER_APK_INSPECT` | 检查 APK、验证已安装 APK |
| `CONTAINER_APK_WRITE` | 安装、更新、事务恢复和修复 |
| `CONTAINER_UNINSTALL` | 卸载应用 |
| `CONTAINER_UI_READ` | View 树、截图和预览 |
| `CONTAINER_UI_CONTROL` | 点击、输入、返回、等待和高亮 |
| `CONTAINER_PERMISSIONS` | 查询、授予和撤销虚拟权限 |
| `CONTAINER_SETTINGS` | 查询和更新容器槽位与容器级设置 |
| `CONTAINER_DIAGNOSTICS` | 自检和诊断 |

运行时继续使用现有：

- `RUNTIME_LAUNCH_POLICY`：启动前决定容器、宿主回退或阻止；
- `RUNTIME_HOOKS`：注册目标 Application/Activity 版本化 Hook。

能力必须同时满足 Manifest 声明和宿主授权。

### 13.3 容器作用域

插件 Manifest 增加可选作用域：

```json
{
  "container_scope": {
    "spaces": ["virtual-1"],
    "packages": [
      "com.example.app",
      "com.example.plugin_target.*"
    ],
    "max_apk_bytes": 268435456
  }
}
```

规则：

- `spaces` 必须显式列出，不支持隐式全空间；
- `packages` 支持精确包名和明确的前缀通配；
- 空 `packages` 只允许查询状态，不允许操作应用；
- APK 安装必须能在检查后匹配 `packages`；
- `max_apk_bytes` 由宿主再与全局上限取较小值；
- 超出作用域统一返回 `PERMISSION_DENIED`。

### 13.4 Java 插件 API

`PluginHostApi` 新增：

```java
default PluginContainerApi container() {
    throw new UnsupportedOperationException(
        "Container host API is not available"
    );
}
```

根接口：

```java
public interface PluginContainerApi {
    PluginContainerAppsApi apps();
    PluginContainerApkApi apks();
    PluginContainerRuntimeApi runtime();
    PluginContainerScreenApi screen();
    PluginContainerDiagnosticsApi diagnostics();

    PluginSubscription subscribe(
        PluginContainerEventListener listener
    );
}
```

调用 `subscribe()` 同时需要 `CONTAINER_READ` 和现有 `EVENTS` 能力；订阅事件只能覆盖
插件 Manifest 允许的空间和包。

应用 API：

```java
public interface PluginContainerAppsApi {
    CompletableFuture<List<PluginContainerApp>> list(String spaceId);
    CompletableFuture<PluginContainerApp> get(String spaceId, String packageName);
    CompletableFuture<PluginContainerIcon> icon(
        String spaceId,
        String packageName,
        int sizePx
    );
    CompletableFuture<PluginContainerLaunchResult> launch(
        PluginContainerLaunchRequest request
    );
    CompletableFuture<Void> stop(String spaceId, String packageName);
    CompletableFuture<PluginContainerInstance> createInstance(
        String spaceId,
        String packageName
    );
    CompletableFuture<Void> deleteInstance(
        String spaceId,
        String packageName,
        String instanceId
    );
    CompletableFuture<Void> clearInstanceData(
        String spaceId,
        String packageName,
        String instanceId
    );
}
```

APK API：

```java
public interface PluginContainerApkApi {
    CompletableFuture<PluginContainerApkInspectResult> inspect(
        PluginContainerApkInspectRequest request
    );

    PluginContainerOperation<PluginContainerApkInstallResult> install(
        PluginContainerApkInstallRequest request
    );

    CompletableFuture<PluginContainerApkVerification> verify(
        String spaceId,
        String packageName
    );

    CompletableFuture<PluginContainerReconcileResult> reconcile(
        String spaceId
    );

    CompletableFuture<Void> uninstall(
        String spaceId,
        String packageName
    );
}
```

APK 安装输入只允许插件通过 `PluginPickedFile` 获取用户选择文件，不能传真实路径或任意
Content URI。调用者必须同时具备 `FILE_PICKER` 和 `CONTAINER_APK_WRITE`，且检查后的
包名必须命中 `container_scope.packages`：

```java
public final class PluginContainerApkInstallRequest {
    private final String spaceId;
    private final List<PluginPickedFile> files;
    private final String expectedPackageName;
    private final String expectedBundleSha256;

    // constructor and getters
}
```

运行时和屏幕 API：

```java
public interface PluginContainerRuntimeApi {
    CompletableFuture<List<PluginContainerProcess>> processes();
    CompletableFuture<PluginContainerSlotSettings> slotSettings();
    CompletableFuture<PluginContainerSlotSettings> updateSlotLimit(int limit);
}

public interface PluginContainerScreenApi {
    CompletableFuture<PluginContainerScreenSnapshot> observe(int slot);
    CompletableFuture<PluginContainerScreenshot> screenshot(
        PluginContainerScreenshotRequest request
    );
    CompletableFuture<Void> tapNode(int slot, String nodeId);
    CompletableFuture<Void> tapText(int slot, String text);
    CompletableFuture<Void> pressBack(int slot);
    CompletableFuture<Void> setText(int slot, String nodeId, String text);
}

public interface PluginContainerDiagnosticsApi {
    CompletableFuture<PluginContainerSelfCheckReport> selfCheck();
    CompletableFuture<PluginContainerDiagnostics> diagnostics();
}
```

插件 API 使用 Java `CompletableFuture`，不使用 Kotlin `suspend`。

### 13.5 操作、错误和事件

```java
public interface PluginContainerOperation<T> {
    String getId();
    boolean isDone();
    boolean isCancelled();
    int getProgressPercent();
    String getProgressMessage();
    boolean cancel();
    CompletableFuture<PluginContainerResult<T>> getResult();
    PluginSubscription subscribe(PluginContainerOperationListener listener);
}
```

```java
public final class PluginContainerResult<T> {
    public boolean isSuccess();
    public T getValue();
    public PluginContainerException getError();
}

public final class PluginContainerException extends Exception {
    public String getErrorCode();
    public boolean isRetryable();
}
```

规则：

- 安装返回 Operation；
- 插件关闭订阅不影响容器操作；
- 插件卸载时默认取消它发起的未提交操作；
- 插件不能取消其他插件或宿主发起的操作；
- `PluginContainerException` 包含稳定 `errorCode`、message 和 `retryable`；
- 事件至少包括安装计划、进度、完成、失败、取消和应用状态变化；
- 事件按插件作用域过滤，不向插件泄露其他空间的包名和数据。

### 13.6 确认策略

宿主适配层统一执行确认，插件不能自己决定跳过：

| 操作 | 默认策略 |
| --- | --- |
| 查询应用和进程 | 授权后直接执行 |
| 启动应用 | 按插件信任级别和宿主设置 |
| 创建、删除实例或清空数据 | 默认确认 |
| APK 安装和更新 | 必须确认 |
| 卸载应用 | 必须确认 |
| 权限授予/撤销 | 必须确认 |
| 修改槽位或容器设置 | 默认确认 |
| UI 点击和输入 | 默认确认或仅信任插件 |
| 截图和 View 树读取 | 需要 `CONTAINER_UI_READ` |
| 自检和诊断 | 低风险，按能力允许 |

Agent 工具插件调用容器时仍经过 Agent 的确认机制；插件通过 `PluginContainerApi`
直接调用时，由 Plugin Bridge 调用同一确认策略，禁止两个入口使用不同规则。

### 13.7 运行时代理和 Hook

运行时代理分两类：

1. **启动策略插件**
   - 能力：`RUNTIME_LAUNCH_POLICY`
   - 在主进程启动目标前执行；
   - 按目标包名和 `versionCode` 匹配；
   - 返回 `CONTAINER`、`HOST_FALLBACK` 或 `BLOCKED`；
   - 冲突由宿主策略拒绝，不按注册顺序静默覆盖。

2. **运行时 Hook 插件**
   - 能力：`RUNTIME_HOOKS`
   - 在目标进程内注册版本化 Profile；
   - 只能使用 `plugin-api` 暴露的 ClassLoader scope、反射和 runtime program；
   - 不能取得 Manager、容器文件路径或原始 Binder；
   - Session 结束、插件停用或目标更新时自动释放；
   - Hook 异常只影响对应 Hook，不能把容器状态标记为安装失败。

`AppLaunchCoordinator` 通过 `RuntimePolicyPort` 查询启动策略；
Runtime Session 通过 `RuntimeHookPort` 获取已授权且匹配的 Hook。容器核心不直接依赖
`plugin-api`。

### 13.8 生命周期和卸载

插件 attach 时：

1. 解析 Manifest 能力和容器作用域；
2. 检查宿主授权和插件信任级别；
3. 创建该插件专用的 `PluginContainerApi`；
4. 注册事件订阅、启动策略和 Runtime Hook。

插件 detach、禁用或卸载时：

1. 关闭全部 `PluginSubscription`；
2. 取消该插件拥有的未完成操作；
3. 注销启动策略和 Runtime Hook；
4. 清理插件容器事件队列；
5. 不删除插件作用域之外的容器数据。

`plugin-api` 的 Manifest Schema 和 `PluginDescriptor.API_VERSION` 保持现有兼容策略：
新增容器 API 必须是向后兼容的默认方法和新增类型；声明容器能力但宿主过旧时，由
`min_host_version` 拒绝安装，而不是让插件加载后运行到一半失败。

### 13.9 插件验收

- 无容器能力的插件不能取得 `PluginContainerApi`；
- 有 `CONTAINER_READ` 但无控制能力的插件不能启动、安装或卸载；
- 包名或空间越界返回 `PERMISSION_DENIED`；
- 插件安装 APK 与宿主 UI 安装得到相同的计划和校验结果；
- 插件卸载应用与宿主 UI 使用同一卸载事务；
- Runtime Hook 插件只能匹配声明范围内的包和版本；
- 插件崩溃、超时或卸载不会破坏应用记录、APK 文件或运行进程；
- 插件停用后订阅、Operation 和 Runtime Hook 全部释放。

## 14. 并发和一致性

### 14.1 锁

按 `(spaceId, packageName)` 获取应用锁。需要串行化的操作：

```text
install
update
uninstall
launch
stop
clear-data
delete-instance
```

APK 安装开始时包名可能未知：

1. 复制、摘要和解析允许在有限的全局安装并发内执行；
2. 解析出包名后获取 `(spaceId, packageName)` 锁；
3. 在锁内重新校验计划和持久化状态；
4. 不能在持有一个应用锁时再获取另一个应用锁；
5. 同一操作内按 `应用锁 -> Process -> APK commit` 的顺序执行。

可并行操作：

```text
list
inspect
icon
running-process snapshot
diagnostics snapshot
```

### 14.2 状态转换

```text
READY -> INSTALLING -> READY
READY -> UPDATING -> READY
READY -> UNINSTALLING -> removed
READY -> CORRUPT
CORRUPT -> UPDATING -> READY
```

`launch` 遇到 `UPDATING` 时：

1. 短暂等待；
2. 超时返回 `APP_BUSY`；
3. 禁止创建读取旧 APK 的新进程。

### 14.3 操作

安装使用 `ContainerOperation<T>`：

```kotlin
interface ContainerOperation<T> {
    val id: String
    fun events(afterSequence: Long = 0): Flow<ContainerEventRecord>
    suspend fun await(): ContainerResult<T>
    suspend fun cancel()
}
```

安装阶段：

```text
PREPARING
COPYING
INSPECTING
VALIDATING
STOPPING_RUNTIME
COMMITTING
CLEANING
```

事件：

```kotlin
sealed interface ContainerEvent {
    data class Started(val operationId: String) : ContainerEvent
    data class Progress(
        val operationId: String,
        val stage: String,
        val completed: Long,
        val total: Long
    ) : ContainerEvent
    data class Planned(
        val operationId: String,
        val plan: ApkInstallPlan
    ) : ContainerEvent
    data class Completed(
        val operationId: String,
        val result: ApkInstallResult
    ) : ContainerEvent
    data class Failed(
        val operationId: String,
        val error: ContainerError
    ) : ContainerEvent
    data class Cancelled(val operationId: String) : ContainerEvent
}

data class ContainerEventRecord(
    val sequence: Long,
    val event: ContainerEvent
)
```

事件序号从 1 开始单调递增。提交阶段进入不可取消区。

## 15. 一次性整体调整

### 15.1 调整方式

容器目录必须一次整体切换。严禁：

- 保留旧目录和新目录；
- 保留旧入口和新入口；
- 保留旧模型和别名；
- 先只迁移一部分模块；
- 先上线兼容层再删除旧结构；
- 以 re-export 维持旧 import。

### 15.2 执行顺序

1. 根据本设计确定最终目录和全部文件归属；
2. 一次性建立 `sdk/model/host` 和全部内部模块；
3. 一次性移动并重组所有纯容器代码；
4. 一次性移动全部 Android Activity、Service、Provider 和 Receiver；
5. 一次性更新所有 import、包名和同名引用；
6. 一次性更新 Manifest、AIDL、ProGuard/R8、反射和 `ComponentName`；
7. 一次性新增 `plugin-api` 容器能力、DTO、异步 API 和 Plugin Bridge；
8. 一次性切换 UI、Agent、MCP、诊断和插件 Host 适配器；
9. 一次性删除旧模型、旧入口、旧目录和兼容代码；
10. 执行完整编译、测试和功能回归；
11. 失败时在同一个整体调整中修复，不进入部分完成状态。

### 15.3 代码集成边界

容器整体调整只有一个代码集成结果：

- 所有容器代码位于目标目录；
- 所有外部依赖使用 `ContainerManager`；
- 所有插件容器调用使用 `plugin-api` 和 Plugin Bridge；
- 所有内部模块符合依赖图；
- 所有 Android 组件位于 platform；
- 所有 Manifest/AIDL/反射引用指向最终类；
- 旧结构完全删除。

### 15.4 合入条件

- 编译通过；
- 单元测试通过；
- Debug APK 构建通过；
- 主进程和 Slot 进程启动通过；
- APK 新装、split 安装、重复导入、更新和卸载通过；
- 启动、无头启动、多开和快捷方式通过；
- UI 控制、Mirror 和实时预览通过；
- Provider、Service、Broadcast、Job、通知和权限通过；
- 自检和存储完整性检查通过；
- 不存在旧包、旧入口和重复类。

## 16. 测试矩阵

### 16.1 模块测试

- model 不依赖实现模块；
- sdk 不依赖 Compose 和内部实现；
- app 不依赖 platform；
- apk 不依赖 Activity、Mirror 和 Process 具体实现；
- runtime 不依赖 UI、Agent 和插件；
- process 不依赖 APK 记录；
- control 不依赖 UI 页面；
- platform 不被任何内部模块依赖；
- `runtime/api`、`process/api`、`ipc/api`、`apk/api` 不依赖各自实现模块；
- Runtime core 和 IPC core 不互相引用具体实现；
- 除 `host` 外没有模块充当组合根；
- `plugin-api` 不依赖 `:app`、Kotlin 或容器内部类型；
- Plugin Bridge 不访问容器内部存储、进程池或平台组件；
- 容器核心不依赖 `plugin-api`；
- 外部业务代码不导入容器内部模块。

### 16.2 APK

- 单 base；
- base + split；
- 多包；
- 多 base；
- 缺 base；
- 包名不一致；
- split 签名不一致；
- 同签名更新；
- 不同签名更新；
- 低版本更新；
- `minSdk` 不满足；
- 安全环境要求；
- 同 payload 重复导入；
- 安装取消；
- 安装进程被杀；
- 磁盘不足；
- APK 被修改或删除；
- staging 和孤立目录恢复。

### 16.3 运行时

- 可见启动；
- 无头启动；
- 后台启动；
- 多开；
- 多进程目标应用；
- Application 初始化；
- Activity 生命周期；
- Service；
- Provider；
- Broadcast；
- Job；
- 通知；
- 权限；
- GMS；
- native 库；
- WebView。

### 16.4 UI、Mirror 和预览

- View 树读取；
- 节点点击；
- 文本点击；
- 坐标点击；
- 输入；
- 返回；
- 等待；
- 高亮；
- 截图；
- Mirror 显示和隐藏；
- 宿主返回键；
- 浏览器预览；
- 容器预览。

### 16.5 稳定性

- 16 个 Slot 并发；
- Slot 被杀；
- 目标 native crash；
- 主进程重启；
- 更新时应用正在运行；
- 卸载时应用正在运行；
- 清空实例数据；
- 删除实例；
- 重启后状态恢复；
- 中断事务恢复；
- 存储审计。

### 16.6 插件

- `plugin-api` 保持 Java 11 和现有 API 兼容；
- 无能力插件不能取得容器 API；
- 能力声明但宿主未授权时拒绝；
- 空间和包名作用域过滤；
- 跳过包名前缀作用域；
- 插件 APK 检查、安装、更新、卸载；
- 插件启动和停止容器；
- 插件创建、删除实例和清空数据；
- 插件 UI 读取、点击、输入和截图；
- 插件权限授予和撤销；
- 插件发起操作后停用或卸载；
- 插件操作取消和超时；
- `RUNTIME_LAUNCH_POLICY` 冲突；
- `RUNTIME_HOOKS` 目标版本不匹配；
- Runtime Hook 异常隔离；
- 插件事件不泄露其他空间和包；
- 插件 Host 与 Agent 工具得到相同的安装和卸载结果。

## 17. 最终架构结果

整体调整完成后，NestSpace 容器应具备以下结构：

1. 一个统一入口：`ContainerManager`；
2. 一组稳定业务模型：`container/model`；
3. 一个统一编排层：`container/host`；
4. 一组职责清晰的内部模块；
5. 一个独立 Android 平台层；
6. 一个独立 Agent 预览层；
7. 一套类型化结果、错误和事件；
8. 完整 APK 事务、完整性和恢复能力；
9. 独立的 Java 插件 SDK 和能力受控的 Plugin Bridge；
10. 插件、Agent、MCP 和 UI 共享同一容器事务和状态；
11. 无循环依赖、无双结构、无旧入口；
12. 现有容器功能全部保留。
