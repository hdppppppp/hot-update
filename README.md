# hot-update

Android 方法级热修复 + 整包更新 / 灰度发布 / 远程配置的完整可复用实现。

本仓库从 [taotaomusic/core](https://github.com/taotaomusic/core) 的热更新模块同步而来，
包含客户端运行时、补丁生成器，以及 Cloudflare Workers 多应用热更新服务器与网页管理后台。

## 目录

| 目录 | 内容 |
| --- | --- |
| [hotupdate/](hotupdate/README.md) | Kotlin/Android library：整包更新、远程配置、DEX 热修运行时，宿主经 `UpdateHost` 契约接入 |
| [server/](server/README.md) | Workers 服务与网页管理后台：D1 保存更新清单，R2 保存安装包与补丁，[部署指南](server/DEPLOY.md) |
| `autopatch/` | 补丁自动生成器（独立 JVM 工程）：对比 base→head 构建产物，判定可热修方法并生成补丁 DEX |
| `build-logic/` | Gradle 插桩插件 `com.taotao.hotfix`：编译期在可热修方法入口插入补丁分发判断 |
| `patch/` | 补丁模块示例：把补丁代码编译并打包成可下发的 `patch-<n>.apk` |
| `HOT_UPDATE.md` | 设计文档：为什么选方法级分发、灰度/强制更新规则、安全边界 |

## 快速开始（依赖接入）

### Android：只接整包更新 / 远程配置 / 补丁下发

JitPack 直接从本仓库的 tag 构建，无需发布到 Maven Central：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.github.hdppppppp.hot-update:hotupdate:v1.0.0")
}
```

```kotlin
class MyApp : Application() {
    lateinit var hotUpdate: HotUpdateSession
        private set
    var startupPatchVersion: Int = 0
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // 最早挂入宿主 ClassLoader；重启模式要求目标类尚未加载。
        startupPatchVersion = HotUpdate.installPatches(this)
    }

    override fun onCreate() {
        super.onCreate()
        // 创建管理器并检查更新
        hotUpdate = HotUpdate.create(this, MyUpdateHost(this), initialPatchVersion = startupPatchVersion)
        hotUpdate.launchCheck()
    }
}
```

`hotupdate` 依赖 Compose runtime 与 coroutines，宿主 `compileSdk` 需 37。
`UpdateHost`、FileProvider、权限与非 Compose 的 `StateFlow` 用法见
[`hotupdate/README.md`](hotupdate/README.md)。
首次接入必须完成其中的 Manifest / FileProvider 配置，并在应用平稳启动后调用
`myApp.hotUpdate.updateManager.confirmPatch(myApp.startupPatchVersion)`（即使启动版本是 0 也需调用）。
之后中途安装的新补丁由管理器分别等待稳定期后确认。

### Android：使用编译期插桩（热修宿主自己的代码）

插桩插件同样从 JitPack 解析。Gradle 的插件标记不在 JitPack 的默认坐标下，
用 `useModule` 指向插件 jar：

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.taotao.hotfix") {
                useModule("com.github.hdppppppp.hot-update:hotfix-gradle-plugin:v1.0.0")
            }
        }
    }
}
```

```kotlin
// 宿主 app/build.gradle.kts
plugins {
    id("com.android.application")
    id("com.taotao.hotfix")
}

hotfix {
    // 默认白名单是桃桃的包名，接入方必须换成自己的可热修包。
    includedPackages.set(listOf("com/example/app/data/"))
}
```

插件会按白名单自动生成 R8 keep 规则；业务代码位于其他 Android library 模块时，
也要在对应模块应用插件。规则必须随基线 APK 一起构建。

再按 `autopatch` 的流程生成补丁，或用 `patch/` 示例打包。
不需要插桩时，上面的插件与 `hotfix { }` 配置可以完全省略。

### 服务端与网页管理后台

`server` 使用 Cloudflare Workers + D1 / R2，React 19 + Ant Design 6 网页后台与 API 一起部署，前端由 Vite 8 构建。
本地启动：

```powershell
cd server
npm ci
Copy-Item .dev.vars.example .dev.vars
# 修改 .dev.vars 中的 ADMIN_TOKEN 为自己的本地管理令牌
npm run db:local
npm run dev
```

浏览器打开 `http://localhost:8787`，输入 `ADMIN_TOKEN` 登录。
后台可注册 / 改名应用、切换渠道、上传整包与补丁或登记外链、调整放量与启停、设置强更下限和远程配置。
令牌只保存在页面内存，刷新后需要重新登录。

开发工具需要 Node.js 22.12+，建议 24 LTS；线上运行在 Workers，无需维护 Node 服务进程。
本地完整验证无需 Cloudflare 凭据：

```powershell
npm run verify   # React 构建、两端类型检查、Workers 打包与本地 D1 / R2 集成测试
```

前端源码在 [server/web/](server/web/)，Vite 生成的 `public/` 不提交。开发时可另开终端执行 `npm run dev:web`，
通过 `http://127.0.0.1:5173` 使用热重载，API 代理到已运行的本地 Workers。
工程命令与功能见 [server/README.md](server/README.md)，Cloudflare 资源创建及前后端一次部署见 [部署指南](server/DEPLOY.md)。

### Cloudflare Workers：多个应用共用一套热更新服务器

部署一套 Workers，使用 D1 保存更新清单与远程配置，R2 保存 APK 和补丁。
每个应用登记独立的 `appId`（由服务端注册时随机生成），分别管理整包版本、补丁、灰度和配置；应用之间可以使用相同的版本号。

Android 宿主在 `UpdateHost` 中指定公共服务器和自己的应用 ID：

```kotlin
override val endpoint = "https://updates.example.workers.dev"
override val appId = "taotao-music"
```

客户端调用 `/api/v1/apps/taotao-music/bootstrap`；另一个应用使用自己的 `appId`，仍连接同一个服务器。
应用 ID 格式为 `[a-z0-9][a-z0-9._-]{0,63}`，须与管理端发布时选择的应用一致。
一个 Android 应用固定使用一个 ID，不可跨应用混用，补丁仍须针对该应用的基线 APK 生成。

D1 / R2 创建、管理员令牌、部署与发布操作见 [Workers 部署指南](server/DEPLOY.md)。
Android 必须配置网页后台登记的 `appId`，检查与下载接口均按应用隔离，客户端无需管理令牌。

### 源码接入（可选）

不想用 JitPack 时，把 `hotupdate/`（以及需要插桩时的 `build-logic/`）复制进项目，
`settings.gradle.kts` 里 `include(":hotupdate")` / `includeBuild("build-logic")` 即可。

### 构建本仓库

```powershell
# Android library
.\gradlew.bat :hotupdate:assembleRelease

# 发布到本地 Maven（用于联调）
.\gradlew.bat publishToMavenLocal
.\gradlew.bat -p build-logic publishToMavenLocal

# 示例补丁（先确保 :hotupdate 已编译）
.\gradlew.bat :patch:buildPatch -PpatchVersion=1

# 打包 autopatch --out 生成的 class，替代仓库自带示例
.\gradlew.bat :patch:buildPatch -PpatchClasses="path/to/autopatch-out" -PpatchVersion=2

# 补丁生成器（独立工程）
.\gradlew.bat -p autopatch test
```

`patch` 通过 `-PhostClasses="dir1;dir2"` 指向宿主 `build/tmp/kotlin-classes/release`；
Android SDK 从 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 读取。

## CI/CD

[CI 工作流](.github/workflows/ci.yml) 在 PR、推送到 `main` 以及手动运行时执行：

- Android：单测、lint、release AAR、源码包、发布元数据及示例补丁打包。
- JVM：插桩插件与补丁生成器的测试、插件 JAR、补丁生成器 ZIP，以及发布脚本测试。
- Workers 与 React 网页后台：使用 Node.js 24 开发工具，在 `server` 执行依赖安装和完整验证，构建前端，检查两端类型、部署打包与本地 D1 / R2 运行时，无需 Cloudflare 凭据。

使用 JDK 21、Android Platform 37.0 和固定版本的 GitHub Actions。测试与 lint 报告无论成功失败
都会保留 14 天；成功后可在 Actions 页面下载 `android-build`、`jvm-build` 和 `example-patch`。
示例补丁仅用于验证构建，实际业务补丁仍需针对宿主版本生成。

[Release 工作流](.github/workflows/release.yml) 在推送 `vX.Y.Z` 标签时执行，也可从 Actions 页面
选择现有标签手动运行。先将根目录 [VERSION](VERSION) 更新为新版本并合并到 `main`，再打标签：

```bash
git switch main
git pull --ff-only
git tag v1.0.1
git push origin v1.0.1
```

标签版本必须与该提交的 `VERSION` 完全一致，且提交属于 `main` 历史并包含工作流。
发布会固定到标签的提交，重新通过完整 CI，再将以下文件和 `SHA256SUMS` 上传到 GitHub Release：

- Android AAR、源码 JAR、POM 与 Gradle module metadata。
- 插桩插件 JAR、POM 与 Gradle module metadata。
- 可直接运行的 autopatch ZIP（通过 `-PreleaseVersion` 与本次版本对齐）。

上传完成后 Release 才公开；失败留下的草稿可通过重跑继续，已经公开的版本不会被覆盖。
`v1.0.1-rc.1` 这类标签会标为预发布。发布使用 GitHub 自动提供的令牌，无需额外 Secret；
JitPack 继续按标签构建 Maven 依赖。

## 不可破坏的约定

1. **包名固定**：`com.taotao.music.update` / `com.taotao.music.hotfix` 是插桩白名单、
   R8 keep 与补丁方法键的共同前缀，改名会让整套体系失配。
2. **补丁与宿主版本强绑定**：补丁只对生成它的那份 `versionCode` 生效。
3. **补丁只能改已有方法**：不能新增类/字段，Compose UI 不可热修，这类改动必须发整包。
4. **自愈优先**：补丁加载失败或加载后进程未能平稳运行，下次启动自动回滚。

## 许可

GPL-3.0，见 [LICENSE](LICENSE)。
