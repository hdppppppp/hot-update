# hot-update

Android 方法级热修复 + 整包更新 / 灰度发布 / 远程配置的完整可复用实现。

本仓库从 [taotaomusic/core](https://github.com/taotaomusic/core) 的热更新模块同步而来，
包含客户端运行时、补丁生成器、Node 服务端 SDK 与自建服务参考实现。

## 目录

| 目录 | 内容 |
| --- | --- |
| `hotupdate/` | Kotlin/Android library：整包更新、远程配置、DEX 热修运行时，宿主经 `UpdateHost` 契约接入 |
| `hotupdate-node/` | 零运行时依赖的 Node SDK：bootstrap 客户端、断点续传下载、灰度分桶、TOTP、发布管理接口，以及 `createHotUpdateServer` 自建服务 |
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

    override fun onCreate() {
        super.onCreate()
        // ① 尽早加载已安装补丁，返回本次生效的补丁版本
        startupPatchVersion = HotUpdate.installPatches(this)
        // ② 创建管理器并检查更新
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

### Node 侧

```powershell
npm install https://github.com/hdppppppp/hot-update/releases/download/v1.0.0/taotao-hotupdate-node-1.0.0.tgz
```

或在本仓库直接运行：

```powershell
cd hotupdate-node
npm install
npm run verify   # tsc 构建 + 全部单测
npm start -- --port 4730 --token <管理令牌> --data ./data
```

客户端/SDK/服务端的调用方式见 [`hotupdate-node/README.md`](hotupdate-node/README.md)。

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
