# NestSpace 容器 Slot、进程与跨进程 Service 设计研究

- 状态：研究与设计参考
- 日期：2026-12-02
- 范围：容器 Slot、Android 多进程、UI Binder Service、Service 预声明和替代方案
- 结论：当前架构下必须预声明 Slot Service；推荐自动生成，不建议直接删除

## 1. 先看结论

当前 NestSpace 使用 `:c1..:c16` 十六个独立容器进程。每个容器进程都有自己的
Activity、View 树和 UI 线程。主进程中的 Agent、MCP 和 UI 工具需要读取或操作这些
目标 View，因此必须通过 Binder 进入对应容器进程。

当前方案是：

```text
ContainerUiService1 -> :c1
ContainerUiService2 -> :c2
...
ContainerUiService16 -> :c16
```

如果完全删除这些 Service，并且没有实现其他跨进程入口，那么主进程无法访问目标
View 树，以下能力会失效：

- View 树读取；
- 节点、文本和坐标点击；
- 文本输入；
- 返回键；
- 等待文本；
- 节点高亮；
- 容器截图；
- Agent UI 自动化和读屏；
- 实时预览的容器截图来源；
- 容器自检中的 View 检查和截图；
- 与无头容器保持 Binder 连接。

如果替换成另一种 Binder 通道，例如动态广播握手或 LocalSocket，功能原则上可以保留，
但复杂度和可靠性风险会上升。

推荐的生产方案不是删除 Service，而是：

1. 保留每个 Slot 一个 UI Service 的结构；
2. 通过 Gradle/KSP 自动生成空 Service 类和 Manifest 条目；
3. 通过生成注册表消除手写数组和 Slot 映射；
4. 动态广播 Binder 握手作为独立 POC 研究，不直接进入生产。

## 2. 理解 Android 多进程

### 2.1 进程之间不共享普通对象

Android 应用即使使用同一个包名、同一个 UID，只要运行在不同进程中，Java/Kotlin
对象也不共享。

例如：

```kotlin
object ContainerUiController
```

它在主进程里有一份实例，在 `:c1` 里有另一份实例，在 `:c2` 里还有一份实例。

主进程中调用：

```kotlin
ContainerUiController.isAvailable()
```

只是在问主进程里的那份对象有没有目标 Activity。它看不到 `:c1` 或 `:c2` 中保存的
目标 View。

主进程不能直接读取：

- 其他进程中的 `View`；
- 其他进程中的静态变量；
- 其他进程中的 Activity 对象；
- 其他进程中的 View 树；
- 其他进程中的 Bitmap。

必须使用 Binder、Socket、文件、共享内存或其他 IPC。

### 2.2 `android:process` 是组件属性

Manifest 中的：

```xml
<service
    android:name=".container.ContainerUiService3"
    android:exported="false"
    android:process=":c3" />
```

表示：

- `ContainerUiService3` 是安装包中的一个 Service 组件；
- 系统启动它时，运行在 `:c3` 进程；
- 主进程绑定它时，Binder 服务端位于 `:c3`。

这个属性是 Manifest 的静态声明。普通 App 不能在运行时把 `android:process` 改成
`:c7`、`:c8` 或其他值。

### 2.3 Service 声明不等于 Service 已启动

Manifest 声明 Service 只表示：

```text
PackageManager 知道这个组件存在
```

它不会在安装 APK 或打开应用时自动创建进程或运行 Service。

只有调用以下方法时，Service 才可能启动：

- `startService()`；
- `startForegroundService()`；
- `bindService()`。

当前 UI 控制使用 `bindService(..., BIND_AUTO_CREATE)`。只有主进程真正绑定某个
Slot 时，对应 Service 和容器进程才按需创建。

因此预声明 16 个 Service：

- 不会常驻 16 个进程；
- 不会常驻 16 个 Binder；
- 不会额外创建 16 个线程池；
- 只增加 APK Manifest 条目和少量空类。

### 2.4 动态 Receiver 不等于动态 Service

Android 支持在运行时注册 BroadcastReceiver：

```kotlin
context.registerReceiver(receiver, filter)
```

但不支持普通应用在运行时向 PackageManager 动态增加一个新的 Service 组件。

所以“动态”通常只能做到：

- 动态注册 Receiver；
- Receiver 所在进程仍须已经存在；
- Receiver 再通过其他方式把 Binder 交给主进程。

不能做到：

```text
运行到 :c3 时，动态创建一个只有 :c3 才有的 Service 组件
```

## 3. 当前 Slot 架构

### 3.1 进程布局

```text
主进程
  Agent
  MCP Server
  应用管理
  容器管理
  UI 控制客户端
      |
      +---- bind + Binder ----> :c1
      |                         ContainerUiService1
      |                         StageA Slot 1 Activity
      |                         目标 App 1
      |
      +---- bind + Binder ----> :c2
      |                         ContainerUiService2
      |                         StageA Slot 2 Activity
      |                         目标 App 2
      |
      ...
      |
      +---- bind + Binder ----> :c16
                                ContainerUiService16
                                StageA Slot 16 Activity
                                目标 App 16
```

每个 `:cN` 都是真实 Android 进程。

### 3.2 当前相关组件

| 组件 | 所在进程 | 作用 |
| --- | --- | --- |
| `ContainerUiService1..16` | `:c1..:c16` | 主进程访问 Slot 内 View 的 Binder 入口 |
| `ContainerUiController` | `:c1..:c16` | 真正读取 View、点击、输入和截图 |
| `ContainerUiClient` | 主进程 | 绑定 Slot Service 并调用 Binder |
| `StageA Slot Activity` | `:c1..:c16` | 承载目标 Activity 和 View |
| `ContainerRemoteService1..16` | `:c1..:c16` | 目标进程 Service/Provider/Broadcast 等远程能力 |
| `ContainerProcessBrokerService` | 主进程 | 跨进程 Broker 入口 |

相关代码：

- [AndroidManifest.xml](../app/src/main/AndroidManifest.xml)
- [ContainerUiService.kt](../app/src/main/java/com/coke/nestspace/container/ContainerUiService.kt)
- [ContainerUiClient.kt](../app/src/main/java/com/coke/nestspace/container/control/ContainerUiClient.kt)
- [ContainerUiController.kt](../app/src/main/java/com/coke/nestspace/container/control/ContainerUiController.kt)
- [IContainerUi.aidl](../app/src/main/aidl/com/coke/nestspace/container/IContainerUi.aidl)

### 3.3 为什么目标 View 只能被 Slot 进程访问

目标 Activity 的 `decorView` 创建在 Slot 进程：

```text
主进程                              :c3
                                    StageA Activity
                                      |
                                      +-- 目标 Activity
                                      +-- 目标 decorView
                                      +-- 目标 View 树

ContainerUiController                ContainerUiController
没有目标 View                         持有真实目标 View 引用
```

`View` 不是跨进程对象，不能通过序列化发送给主进程。

主进程只能读取由 Slot 进程序列化后的数据：

- UI JSON；
- 截图 JPEG 字节；
- 点击结果；
- 文本输入结果。

真正访问 View 的代码必须运行在 Slot 进程中，并且 UI 操作通常要切回该进程的
主线程。

## 4. `ContainerUiService` 承载了什么

当前一个 Service 使用同一个 `IContainerUi` Binder 暴露多组能力。

| Binder 方法 | 用户能力 |
| --- | --- |
| `isAvailable()` | 判断目标 View 是否可控制 |
| `observeJson()` | 读取 View 树 |
| `screenshotJpeg()` | 截图和实时预览 |
| `tapNode()` | 按节点点击 |
| `tapText()` | 按文本点击 |
| `tapAt()` | 按坐标点击 |
| `setText()` | 输入文本 |
| `waitForText()` | 等待文本出现 |
| `pressBack()` | 容器内返回 |
| `bringToFront()` | 容器切到前台 |
| `isMirrorMode()` | 判断是否处于 Mirror |
| `highlightNodes()` | 节点高亮 |

因此删除 Service 后一下失去很多能力，不是因为一个 Service 等于一个功能，而是因为
这些方法共享同一个跨进程入口。

如果保留 Other IPC，但删除 Service，调用链会变成：

```text
ContainerUiClient
    -> 其他 IPC
    -> :cN 中的 IContainerUi
    -> ContainerUiController
```

功能仍然可以存在。

如果既删除 Service，又没有替代 IPC：

```text
ContainerUiClient
    -> bindService(ContainerUiService3)
    -> ComponentNotFound
    -> 所有 UI 方法不可达
```

这时 `ContainerUiController` 代码仍然在 APK 里，但主进程无法调用 Slot 进程中的实例。

## 5. 为什么不能只声明一个 Service

假设只声明：

```xml
<service
    android:name=".container.ContainerUiService"
    android:process=":c1" />
```

那么它只能运行在 `:c1`。

主进程绑定它以后，可以访问 `:c1` 的 View，但不能访问：

- `:c2` 的 View；
- `:c3` 的 View；
- `:c16` 的 View。

一个 Binder Service 的代码运行在哪个进程由 Manifest 决定。Binder 对象不能因为调用
参数不同而切换到另一个进程。

### 5.1 为什么不能给一个类写 16 个不同 process

Android 组件身份以 `ComponentName` 区分。多个同名 Service 占位在 Manifest 中
不会形成可靠的 Slot 路由，容易产生合并、覆盖或歧义。

服务没有类似 Activity 的通用 `service-alias`。

稳定做法仍然是：

```text
一个 Slot 一个唯一 Service 类名
一个 Service 类名对应一个 android:process
```

### 5.2 为什么 16 个类几乎都是空类

真正逻辑只在基类：

```kotlin
open class ContainerUiService : Service() {
    // IContainerUi binder
}
```

Slot 子类只是为了让 PackageManager 能区分 16 个安装组件：

```kotlin
class ContainerUiService1 : ContainerUiService()
class ContainerUiService2 : ContainerUiService()
...
```

这是 Android 组件模型要求，不是业务代码需要 16 份逻辑。

## 6. 不预声明 Service 的损失

这里分三种情况。

### 6.1 删除 Service，没有替代通道

直接损失：

- Agent 无法观察容器；
- Agent 无法点击和输入；
- 读屏无法工作；
- 截图和实时预览无法工作；
- 自检的 UI 部分失败；
- Mirror 的部分交互和状态判断退化；
- Binder retained connection 消失。

不受直接影响：

- APK 检查、安装、更新和卸载；
- 应用记录；
- 可见容器启动；
- 多开；
- 进程列表；
- 进程关闭；
- 目标应用的 Provider、Service、Broadcast 等内部能力。

### 6.2 删除 Service，换成动态 Binder 握手

理论上功能不减少，但需要新增：

- 动态 Receiver；
- 目标进程 Binder 注册；
- 广播握手；
- Binder 缓存；
- Binder 死亡处理；
- 重连；
- 版本兼容；
- 安全校验；
- 后台可达性测试；
- 连接性能测试。

首次连接会更慢，后续直接调用 Binder 后性能可以接近现有方案。

### 6.3 所有容器合到一个进程

可以完全不需要 Slot UI Service，但会损失：

- 应用之间的进程隔离；
- native 库隔离；
- JNI 全局状态隔离；
- 崩溃隔离；
- 实例之间的独立进程；
- 当前最多 16 个容器的并行能力。

这与 NestSpace 容器当前设计目标冲突，不建议。

## 7. Service 预声明的真实成本

### 7.1 Manifest

每个 Slot 增加一项：

```xml
<service
    android:name=".container.ContainerUiServiceN"
    android:exported="false"
    android:process=":cN" />
```

16 个条目不会明显影响 APK 体积或安装速度。

### 7.2 源码

16 个空子类本身很小，但手工维护存在风险：

- Slot 数量变更；
- 类名和进程号不一致；
- Manifest 漏写；
- Client 数组与 Manifest 不一致；
- 测试中没有覆盖某个 Slot；
- AIDL 改动后需要重复检查。

### 7.3 运行时

只有实际绑定 Slot 才创建对应进程。

因此预声明成本和运行内存不是同一个问题。

## 8. 方案一：自动生成 Service

### 8.1 目标

保留标准 Android Service 和 Binder，只消除手写样板。

### 8.2 生成内容

通过 KSP、Gradle task 或模板生成：

```text
ContainerUiService1..N
ContainerRemoteService1..N
Slot Service 注册表
Slot Activity 注册表
Manifest 中重复的 service 节点
```

### 8.3 推荐结构

```text
container/platform/generated/
  GeneratedSlotUiServices.kt
  GeneratedSlotRemoteServices.kt
  GeneratedSlotComponents.kt

container/platform/adapter/
  ContainerUiService.kt
  ContainerRemoteService.kt
```

业务代码不直接引用：

```kotlin
ContainerUiService1
ContainerUiService2
...
```

而是使用：

```kotlin
GeneratedSlotComponents.uiServiceClass(slot)
GeneratedSlotComponents.remoteServiceClass(slot)
```

### 8.4 Manifest 生成

可以通过单独 source set 生成 Manifest 片段，交给 Manifest merger。

最终 APK 仍包含静态组件，但开发者不需要手写 32 个 Service 条目。

### 8.5 优点

- 保留标准 Binder；
- 保留现有功能；
- 保留进程隔离；
- 不引入广播/Socket 失效点；
- Slot 数只维护一处；
- 可以编译期检查类名和进程映射。

### 8.6 缺点

- 需要增加构建生成步骤；
- IDE 中需要能看到生成源码；
- Manifest 生成需要正确处理 debug/release 和变体；
- 生成代码必须参与打包和混淆规则。

## 9. 方案二：动态广播握手 Binder

### 9.1 基本思路

目标容器进程启动后动态注册 Receiver，不对每个 Slot 预声明 UI Service。

```text
主进程
  sendOrderedBroadcast(UI_BRIDGE_ACTION + slot)
      |
      v
:cN 动态 Receiver
  找到当前进程的 IContainerUi Binder
      |
      v
  setResultExtras(Bundle.putBinder(binder))
      |
      v
主进程缓存 Binder
  后续直接调用 view/tap/screenshot
```

### 9.2 动态 Receiver 注册位置

可以在以下位置注册：

- Slot 进程启动时；
- `StageA Activity.onCreate()`；
- 容器 Session 初始化后；
- Application 初始化后确定当前 Slot 时。

Receiver 必须：

- 只接受本应用 UID 的广播；
- 使用 `RECEIVER_NOT_EXPORTED` 或签名权限；
- 按 Slot Action 精确注册；
- 校验 package、instance、process 和 session；
- 进程销毁时注销；
- 重复注册时幂等。

### 9.3 主进程握手

主进程流程：

1. 找到目标 Slot；
2. 如果没有缓存 Binder，发送有序广播；
3. 等待 result receiver；
4. 从 result extras 中读取 Binder；
5. 验证 Binder 类型和 Slot；
6. 缓存绑定；
7. 设置 DeathRecipient；
8. Binder 死亡后清除缓存并重新握手。

### 9.4 待验证问题

必须通过 POC 验证：

- 有序广播 result extras 携带 Binder 在各目标 API 上是否稳定；
- Binder 能否在 result receiver 生命周期结束后长期使用；
- 动态 Receiver 是否能可靠命中指定 Slot；
- 无头/后台 Slot 是否能接收广播；
- 主进程和服务进程是否仍受后台限制；
- Android 13+ 动态 Receiver flags；
- API 24–37 行为差异；
- 进程被杀后的重连；
- Receiver 注册时机早于主进程请求时的竞态；
- 广播延迟是否可接受；
- 动态 Receiver 对进程优先级和保活的影响；
- 同 UID 多进程广播是否只被目标 Slot 响应；
- 广播是否可能被第三方伪造；
- result bundle 大小；
- Binder 跨进程泄漏和回收。

### 9.5 优点

- 不需要 16 个 UI Service 类；
- 不需要 16 个 UI Service Manifest 条目；
- 握手后仍使用直接 Binder；
- 可以复用现有 `IContainerUi` 方法。

### 9.6 缺点

- 首次访问多一次广播往返；
- 生命周期和重连复杂；
- 动态 Receiver 必须已注册；
- 进程刚启动时存在竞态；
- 后台广播可达性需要验证；
- 不是常见 Android 架构；
- 无头容器保活机制需要重新设计。

### 9.7 结论

值得 POC，不建议在没有完整测试前直接替换生产 Service。

## 10. 方案三：LocalSocket

### 10.1 基本思路

Slot 进程启动时创建 LocalSocket Server。主进程连接该 Socket，使用 JSON 或二进制协议
发送 UI 命令并接收截图。

```text
主进程 LocalSocket Client
        |
        v
:cN LocalSocket Server
        |
        v
ContainerUiController
```

### 10.2 优点

- 不需要预声明 Service；
- 支持二进制截图；
- 不受 Binder transaction 大小限制；
- 同 UID 进程间通信可控。

### 10.3 缺点

- 需要自己设计握手、鉴权、请求 ID、并发和超时；
- 需要自己处理进程死亡和 Socket 清理；
- 不存在标准 Binder DeathRecipient；
- LocalSocket 路径必须安全；
- 主进程重启后需要重建连接；
- Slot 进程重启后需要重新发现；
- 请求和 UI 主线程切换需要额外调度；
- 比 Binder 更难调试；
- OEM 对 LocalSocket 和后台行为可能有差异。

### 10.4 结论

可以实现，但除非明确要求完全移除静态 Service，否则不建议替代 Binder。

## 11. 方案四：ContentProvider

可以为每个 Slot 声明一个 ContentProvider，通过 `call()` 完成 RPC。

问题：

- 仍然需要每个进程一个静态 Provider；
- 仍然需要 16 个 Provider 类或生成类；
- Provider 可能在进程启动早期初始化；
- 权限、authority 和进程映射更复杂；
- 大截图和频繁 UI 调用不适合 ContentProvider 语义。

结论：

它没有减少预声明复杂度，反而增加 Provider 生命周期和安全配置，不推荐。

## 12. 方案五：AccessibilityService

AccessibilityService 可以观察和操作窗口，但：

- 需要用户到系统设置手动启用；
- 是全局能力，不是容器内部能力；
- 对目标 View 的识别和坐标与当前嵌入 Activity 不同；
- 截图、敏感窗口和后台行为受系统限制；
- 无法替代当前直接 View 与 Binder 的高精度控制；
- 可能引入隐私和权限风险。

结论：

它可以作为特殊场景兜底，不适合作为 Slot UI 控制主方案。

## 13. 方案对比

| 维度 | 静态 Service | 自动生成 Service | Broadcast + Binder | LocalSocket |
| --- | --- | --- | --- | --- |
| 功能完整 | 是 | 是 | POC 后可能完整 | 可实现 |
| 进程隔离 | 是 | 是 | 是 | 是 |
| 首次连接 | 中 | 中 | 较慢 | 中 |
| 后续调用 | Binder | Binder | Binder | 自定义协议 |
| 手动样板 | 高 | 低 | 中高 | 高 |
| 生命周期标准 | 是 | 是 | 否，需要自建 | 否，需要自建 |
| 进程死亡恢复 | ServiceConnection | ServiceConnection | 需 DeathRecipient + 握手 | 需心跳 + 重连 |
| 无头保活 | retained binding | retained binding | 需验证 | 需验证 |
| 生产风险 | 低 | 低 | 中高 | 高 |
| 推荐度 | 基线 | 最佳 | 研究 | 研究 |

## 14. 推荐路线

### 14.1 生产路线

保留：

```text
每个 Slot 一个 UI Service
每个 Slot 一个 Remote Service
```

增加：

```text
统一生成器
统一 Component Registry
统一 Manifest 生成
统一 Slot 数配置
```

目标是：

- 不再手写 16 个 Service 类；
- 不再手写 16 个 Manifest 条目；
- 不再手写 Slot 到 Class 的数组；
- 仍然使用 Android 标准 ServiceConnection 和 Binder。

### 14.2 研究路线

只针对一个 Slot 做无 UI Service 的 Broadcast-Binder POC：

1. 删除一个 Slot Service；
2. 在对应 Slot Activity 注册动态 Receiver；
3. 主进程 ordered broadcast 请求 Binder；
4. 获取 Binder 后执行 observe、tap、setText 和 screenshot；
5. 杀掉 Slot 进程并验证重新握手；
6. 测试主进程重启；
7. 测试无头模式；
8. 测试不同 Android API；
9. 测量首次连接和持续调用延迟；
10. 确认保活和后台行为。

### 14.3 评估指标

研究阶段至少记录：

- 首次连接成功率和 P50/P95 延迟；
- 后续 Binder 调用延迟；
- 后台和无头状态成功率；
- 进程死亡后恢复时间；
- 主进程重启后恢复时间；
- 不同 API 版本行为；
- 内存和电耗变化；
- 安全测试结果；
- 失败时能否明确返回错误。

只有全部指标不差于当前 Service 方案，才考虑替换。

## 15. 常见问题

### 15.1 Service 预声明会启动 16 个进程吗

不会。

只有 `startService` 或 `bindService` 命中对应组件时才创建进程。

### 15.2 一个 Service 能否根据参数切换进程

不能。

Binder 服务端所在进程由 Manifest 的 `android:process` 决定。

### 15.3 能否在运行时动态注册 Service

普通 App 不能向 PackageManager 动态增加 Service 组件。

### 15.4 能否用同一个 Service 服务多个 Slot

如果多个 Slot 位于同一个进程，可以。但当前每个 Slot 是独立进程，因此对应 Service
必须位于各自进程。

### 15.5 为什么不能只把 View 序列化到主进程

`View` 不是可跨进程传输对象，并且包含大量运行时资源、Context、线程和 native
引用。只能序列化观察结果、截图字节和操作结果。

### 15.6 为什么不能直接回调主进程方法

主进程和 Slot 进程不共享普通对象或静态变量。跨进程回调同样需要 Binder、Messenger
或其他 IPC。

### 15.7 去掉 Service 后 APK 会小很多吗

不会。16 个空子类和 Manifest 条目很小。真正的 APK 主要体积来自 UI、native、
资源和业务代码。

### 15.8 去掉 Service 会减少运行内存吗

不会。Service 进程只在绑定或启动时创建。预声明本身不创建进程。

## 16. 最终建议

1. 当前生产架构继续使用 Slot Service。
2. 用代码生成替代手写样板。
3. 把 Slot 数、Service 数、Activity 数和 Manifest 条目从一个配置生成。
4. 动态广播 Binder 握手只做单 Slot POC。
5. LocalSocket 作为备选研究，不作为首选。
6. ContentProvider 不适合承载高频 UI 控制。
7. 不建议为了减少组件声明而合并全部容器进程。
8. 功能完整性和进程隔离优先于减少 Manifest 条目。
