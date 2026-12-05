# hotupdate —— 可复用的 Kotlin 热更新模块

整包更新 + 远程配置（`com.taotao.music.update` 包）与 DEX 热修运行时（`com.taotao.music.hotfix` 包），
已从 androidApp 拆成独立 Android library 模块，**任何 Kotlin 客户端都可以直接接入**。

## 30 秒接入（其他 Kotlin 客户端）

### 1. 依赖模块

```kotlin
// settings.gradle.kts
include(":hotupdate")

// app 的 build.gradle.kts
dependencies {
    implementation(project(":hotupdate"))
}
```

### 2. 配置安装权限与 FileProvider

模块不自动声明安装权限，宿主必须在 `app/src/main/AndroidManifest.xml` 中配置：

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <application>
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.fileprovider"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
    </application>
</manifest>
```

创建 `app/src/main/res/xml/file_paths.xml`：

```xml
<?xml version="1.0" encoding="utf-8"?>
<paths xmlns:android="http://schemas.android.com/apk/res/android">
    <files-path name="hotupdate" path="update/" />
</paths>
```

已有 FileProvider 时，将这个 `files-path` 合并到已有 paths 文件，并确保 authority 为
`${applicationId}.fileprovider`。Android 8+ 首次安装会打开“安装未知应用”授权页，返回应用后再点安装。
生产环境的检查和下载地址均使用 HTTPS；Cloudflare 部署后的服务域名直接用作 `endpoint`，
下载域名配置见 [server 部署指南](../server/DEPLOY.md)。

### 3. 实现宿主契约

```kotlin
class MyUpdateHost(context: Context) : UpdateHost {
    override val endpoint = "https://updates.example.workers.dev" // 共用的热更新服务器
    override val appId = "taotao-music"                           // 服务端登记的应用 ID
    override val userAgent = "MyApp/1.0"
    override val config: UpdateConfigStore = MyConfigStore(context) // 远程配置缓存（可先用内存实现）
    override fun currentToken(): String? = null                   // Workers 使用稳定设备号分桶
    override fun deviceId(): String = myDeviceId                  // 首次生成后必须稳定
    override fun dismissedVersionCode(): Long = myPrefs.dismissedVersion
    override fun commitDismissed(versionCode: Long) { myPrefs.dismissedVersion = versionCode }
}
```

多个应用共用一套 Cloudflare Workers 服务时，`endpoint` 相同，每个应用使用自己独立的 `appId`：

| Android 应用 | `appId` 示例 | 检查接口 |
| --- | --- | --- |
| 桃桃音乐 | `taotao-music` | `/api/v1/apps/taotao-music/bootstrap` |
| 另一个应用 | `my-other-app` | `/api/v1/apps/my-other-app/bootstrap` |

`appId` 必须先在服务器登记；服务端注册应用时会随机生成符合 `[a-z0-9][a-z0-9._-]{0,63}` 的应用 ID，也是发布整包、补丁和远程配置时使用的应用 ID。
**一个 Android 应用固定使用一个 `appId`，不能在不同应用之间混用，也不要在运行中切换。**
本地补丁、下载文件和配置由 Android 应用的数据目录及宿主缓存隔离；补丁另有宿主 `versionCode` 校验，
但 `versionCode` 和 SHA-256 都不能替代服务端的应用隔离，发补丁时仍须选对应用及其基线 APK。
生产环境的检查和补丁下载地址都必须使用 HTTPS。
补丁文件会在启动恢复或新补丁处理后按持久化状态做孤儿回收；当前补丁、待重启候选和仍可回滚的补丁会保留，避免历史版本长期占用应用存储。

接入本仓库 Workers 服务必须设置已登记的 `appId`。接口默认 `null` 仅用于上游旧单应用协议兼容，
本服务不提供该旧路由。
指定空串、非法 ID 会在发请求前失败；应用不存在时会报告服务端错误，均不会自动回退到其他应用。
Workers 部署及网页应用登记见 [server 部署指南](../server/DEPLOY.md)，后台功能见 [server 说明](../server/README.md)。

`UpdateConfigStore` 最小实现（生产建议落盘，参考 androidApp 的 `RemoteConfigStore`）：

```kotlin
class MemoryConfigStore : UpdateConfigStore {
    @Volatile private var values: Map<String, String> = emptyMap()
    override fun save(values: Map<String, String>, version: Long) { this.values = values }
    override fun text(key: String, default: String) = values[key] ?: default
    override fun boolean(key: String, default: Boolean) = values[key]?.toBooleanStrictOrNull() ?: default
    override fun int(key: String, default: Int) = values[key]?.toIntOrNull() ?: default
    override fun clear() { values = emptyMap() }
}
```

### 4. Application.attachBaseContext 里启用

```kotlin
class MyApp : Application() {
    lateinit var hotUpdate: HotUpdateSession
        private set
    var activePatchVersion: Int = 0
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // 必须尽早修改宿主 ClassLoader；已加载的类无法被替换。
        activePatchVersion = HotUpdate.installPatches(this)
    }

    override fun onCreate() {
        super.onCreate()
        // 创建更新管理器；initialPatchVersion 必须传启动加载的返回值
        hotUpdate = HotUpdate.create(this, MyUpdateHost(this), initialPatchVersion = activePatchVersion)
        // 启动后检查一次（静默失败不打扰用户）
        hotUpdate.launchCheck()
    }
}
```

### 5. 平稳运行后确认补丁可用

```kotlin
// 应用正常跑起来之后（例如启动 5 秒后）调用，不要在 onCreate 里立刻调：
myApp.hotUpdate.updateManager.confirmPatch(myApp.activePatchVersion)
```

即使启动时补丁版本为 `0` 也要调用，表示宿主已经稳定启动。在这之后才下载完成、或会话中途
安装的每个新补丁，管理器都会独立等待 5 秒再按补丁版本确认。旧版本的延迟确认不会提前确认新补丁。
传入的作用域应覆盖应用进程生命周期；取消作用域会停止检查和待执行的确认。

### 6. 界面读状态（可选）

`UpdateManager` 的 `status` / `manualResult` / `activePatchVersion` 是 Compose 状态，
Compose 客户端直接观察即可；强制更新门禁 UI 参考桃桃主 App 的 `ui/update/UpdateGate.kt`
（该 UI 属于宿主，模块不绑定任何界面实现）。

## 快速调用速查

| 想做什么 | 调用 |
| --- | --- |
| 启动期装补丁 | `HotUpdate.installPatches(context): Int` |
| 创建管理器 | `HotUpdate.create(context, host, initialPatchVersion)` |
| 检查更新（后台静默） | `updateManager.check()` 或 `session.launchCheck()` |
| 手动检查（结果可见） | `updateManager.check(manual = true)` |
| 下载 | `updateManager.download()` |
| 安装整包 | `updateManager.install()` |
| 响应头提示触发重查 | `updateManager.onLatestVersionHint(latestVersionCode)` |
| 补丁提示触发重查 | `updateManager.onLatestPatchHint(latestPatchVersion)` |
| 确认补丁可用（自愈） | `updateManager.confirmPatch(activeVersion)` |
| 忽略本次可选更新 | `updateManager.dismiss()` |
| 失败重试 | `updateManager.retry()` |
| 读远程配置 | `updateManager.remoteConfig.text/boolean/int(key, default)` |
| 非 Compose 订阅状态 | `updateManager.statusFlow`（StateFlow）与 `updateManager.events`（SharedFlow） |
| 订阅补丁版本 | `updateManager.activePatchVersionFlow`（StateFlow） |
| 订阅待重启补丁 | `updateManager.pendingPatchVersionFlow`（StateFlow，0 表示没有） |

## 非 Compose 客户端接入（StateFlow）

界面不是 Compose（普通 View、桌面桥接、后台 Service）时，不用引 Compose 也能拿到同样的状态：

```kotlin
val manager = hotUpdate.updateManager

// 状态流：与 Compose status 属性同源，StateFlow 去重相同值
scope.launch {
    manager.statusFlow.collect { status ->
        when (status.stage) {
            UpdateStage.AVAILABLE -> showUpdateDialog(status.release)
            UpdateStage.DOWNLOADING -> updateProgress(status.progressPercent)
            UpdateStage.FAILED -> showToast(status.error)
            else -> Unit
        }
    }
}

// 事件流：手动检查结果（与 manualResult 同源），新订阅者重放最近 1 条
scope.launch {
    manager.events.collect { event ->
        if (event is HotUpdateEvent.ManualResult) {
            showToast(event.message)
            manager.consumeManualResult()
        }
    }
}
```

宿主经 `HotUpdate.create(..., scope = 自己的作用域)` 传入作用域可统一生命周期。

## 开启业务代码热修

在实际声明业务类的每个 Android 模块应用 `com.taotao.hotfix` 插件，并将 `includedPackages`
设为自己的业务包（斜杠形式）。插件会为这些包生成 R8 keep 规则，库模块还会将规则随 AAR 传递给宿主。
生成补丁时的 `--allow` 必须与该范围一致；R8 保留规则必须从基线 APK 构建时就启用，不能事后补加。
只接整包更新和远程配置时无需给宿主业务模块插桩。

## 服务端接口

多应用 Cloudflare Workers 接口由 `UpdateHost.appId` 选择，响应仍包含更新、补丁、远程配置：

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/api/v1/apps/:appId/bootstrap` | 指定应用的更新 + 补丁 + 远程配置 |

客户端下载 bootstrap 响应中的 `apkUrl` / `patch.url`，无需拼接文件下载路径。
管理、发布和存储配置见 [server 部署指南](../server/DEPLOY.md)。

管理员在服务根地址打开网页后台，使用 `ADMIN_TOKEN` 管理各应用的版本、补丁、渠道和配置。
Android 客户端不持有该令牌，公开更新接口始终按稳定设备号灰度分桶。

## 不可破坏的约定

1. **包名 `com.taotao.music.update` / `com.taotao.music.hotfix` 不能改**：
   插桩白名单（build-logic）、R8 keep（consumer-rules.pro）与补丁方法键（「类名#方法名#签名」）
   都以这两个包前缀绑定，改名即全体系失配。
2. **模块不依赖宿主任何类型**：令牌、设备号、远程配置与划掉记录全部经 `UpdateHost` 注入，
   依赖方向永远 app -> 模块。
3. **补丁与宿主版本严格绑定**：`AvailablePatch.targetVersionCode` 必须与本机 versionCode
   相等，补丁方法签名是按那一份代码生成的。
4. **管理令牌不进入客户端**：`ADMIN_TOKEN` 仅供网页 / 管理 API 使用，Workers 的公开更新接口
   使用稳定设备号分桶，`currentToken()` 可以返回 `null`，检查更新不能触发宿主登录续期。
5. **每个应用固定一个 `appId`**：服务端分别存放各应用的版本、补丁和远程配置；不要复用另一应用的 ID。

## 模块内文件

| 文件 | 职责 |
| --- | --- |
| `update/HotUpdate.kt` | 一站式门面：installPatches + create + 会话 |
| `update/UpdateHost.kt` | 宿主依赖契约 + 远程配置契约 |
| `update/UpdateManager.kt` | 检查/下载/安装编排，Compose 状态暴露 |
| `update/AppUpdateApi.kt` | 按 `appId` 构造 bootstrap 检查请求 |
| `update/UpdateDownloader.kt` | 分片下载 + sha256 校验 + 断点续传 |
| `update/UpdateInstaller.kt` | FileProvider 唤起系统安装器 |
| `update/UpdateModels.kt` | UpdateRelease / AvailablePatch / UpdateStatus 模型 |
| `hotfix/HotfixLoader.kt` | DexClassLoader 独立加载器 + 自愈回滚 |
| `hotfix/HotfixInstaller.kt` | 补丁下载落盘与安装 |
| `hotfix/HotfixStore.kt` | 补丁版本/尝试计数/备注的本地存储 |
| `hotfix/PatchDispatcher.kt` / `PatchEntry.kt` | 插桩分发的运行时半边 |
| `hotfix/HotfixDiagnostics.kt` | 补丁诊断信息 |
