# autopatch

> Android 热修复的**补丁自动生成器**。诊断 base→head 两次构建的差异，判定能否热修，并生成两类可下发 DEX。

这是一个独立的 JVM 工具项目（自带 `settings.gradle.kts`，可整目录拎出去开源），
即时引擎面向「编译期插桩 + 运行时方法分发」（Robust 同类模型）；重启引擎输出整类 DEX 覆盖，采用 QZone 类启动期类路径替换思路。
它不是 Tencent Tinker：当前没有 Tinker 的 DEX 差分重构、资源补丁或 native library 补丁。
插桩与运行时由接入方提供（桃桃音乐侧：`build-logic` 的 `com.taotao.hotfix` 插件 +
`androidApp` 的 `com.taotao.music.hotfix` 运行时）。

## 为什么再造一个

现有开源方案里，方法级热修只有 Robust 是同模型，但：

- Robust 的**插桩**用的老 `Transform` API 在 AGP 8 已被删除；
- 它的**补丁生成器**基于 Javassist，为「有混淆」的通用场景设计，反射改写复杂且脆弱。

本项目利用一个关键简化：**目标宿主不做混淆**（R8 保留 `-dontobfuscate`，见主仓
`androidApp/proguard-rules.pro`）时，方法键天然稳定，Robust 一半的复杂度消失。

## 全链路的对齐命门：方法键

生成器算出的方法键必须与插桩器写进字节码的**逐字节一致**：

```
<owner 内部名>#<方法名><descriptor>
例：com/taotao/music/data/im/WukongImClient#mergeSyncedConversations(Lorg/json/JSONArray;)I
```

见 `core/MethodKey.kt`。可插桩判定 `core/Instrumentable` 复刻插桩器的**两层**规则：
类级（内部名含 `$` 的合成类整类排除、`TaotaoApplication`、hotfix 运行时包）与方法级
（接口/抽象/native/构造器/`<clinit>`/合成方法）。

## 两种引擎

| 引擎 | 运行时效果 | 支持范围 | 选择方式 |
| --- | --- | --- | --- |
| `immediate`（默认） | 下载、校验后当前进程立即分发到修改过的方法 | 只能改符合闸门约束的已有方法体；不能给已有类增删字段/方法 | `--engine immediate` |
| `restart` | 下载后先暂存；下一次进程启动时把整类 DEX 放到宿主 DEX 前面 | 可覆盖完整类定义，包括已有类的方法、构造器、字段、类初始化，以及新增类和辅助类 | `--engine restart` |

重启引擎复制每个变化类在 head 构建中的完整 `.class`，而不是把旧的 `PatchEntry` 延后执行；因此新增字段和方法确实会出现在 DEX 中。由于基线 DEX 的类定义无法被删除，**删除类的变更必须整包**。所有变化类和新增类仍受 `--allow` 限制；需把跨模块依赖的 base/head 编译目录全部纳入扫描。

整类替换只能在目标类第一次加载前完成，宿主必须在 `Application.attachBaseContext` 的早期调用 `HotUpdate.installPatches`。已加载类（包括 Application 子类自身）无法替换；这也意味着不可用于修复启动期已经执行的类初始化。重启模式当前只处理 DEX 类，不包含 Android resources/resource ID 或 `.so` 更新。运行时通过 Android `DexPathList` 私有实现前置元素，需在目标 Android API/ROM 矩阵和真机上做启动、构造器、资源及回滚验证后再扩大放量。

重启补丁必须绑定生成时的基线 APK DEX 集合。`buildPatch` 会把一个或多个基线 APK 中按 DEX 条目计算的 SHA-256 指纹写入包；客户端在暂存前计算已安装 base/split APK 指纹并做精确比对。基线不匹配或缺少指纹时会拒绝补丁，不能只靠相同的 `versionCode` 判断兼容。
这项约束只比较代码 DEX，不比较资源、签名证书或 APK 外层打包；已发布的旧格式重启补丁不含指纹，新运行时会拒绝加载，须基于原始基线重新生成并递增 `patchVersion` 发布。

两种引擎的补丁产物格式不同，同一宿主版本下每个 `patchVersion` 的**文件内容与生效模式都不可变**；更改文件或切换引擎必须递增补丁版本。

## 管线

```
① 扫描   ClassScanner.scanDirs(baseDirs) / (headDirs)  → 每个方法算「忽略行号与栈帧」的语义指纹，
                                                          并收集不可移植结构（super 调用、new 宿主类型等）
② diff    diff(base, head)                              → 变化/新增/删除的方法、字段、类
③ 闸门    HotfixGate.evaluate(diff, config)             → Eligible(可热修方法键) | Rejected(必须整包，逐条原因)
④ 生成    --engine immediate → PatchEmitter.emit(...)    → 补丁入口类（impl$i 静态方法 + Refl 反射改写）
          --engine restart   → 复制变化类的完整 head 字节码 → 整类覆盖定义
⑤ 打包    （交给宿主的 :patch:buildPatch）               → d8 打成补丁 DEX
```

本仓库打包生成器产物时，显式传入第 ④ 步的输出目录。即时模式的入口类和 `Refl.class` 会一起进入 DEX：

```powershell
.\gradlew.bat :patch:buildPatch -PpatchClasses="生成器的out目录" -PpatchVersion=1
```

省略 `patchClasses` 时编译的是仓库内的手写示例补丁。

①②③ 是「**自动识别能不能热修**」；④ 已实现：实例/静态成员访问统一改写成
`io.autopatch.runtime.Refl` 的反射（随补丁 DEX 下发），唯一不支持的是 `new` 宿主类型
（闸门在 ③ 就会拒绝这类改动）。

多模块宿主（androidApp + shared）把各自 `build/tmp/kotlin-classes/release` 一起传入：
**shared 的类不进 diff，其改动就会静默丢失**；同一内部名出现在两个目录会在扫描期报错。

## 当前状态

- [x] 方法键契约 + 可插桩判定（`core/MethodKey.kt`）
- [x] 类扫描与语义指纹（`core/ClassScan.kt`，含 indy bootstrap 参数与 switch 分支目标）
- [x] 差集计算（`core/Diff.kt`）
- [x] 资格闸门（`core/Gate.kt`，不可移植结构结构化拒绝）
- [x] 补丁实现生成（`emit/MethodTransplanter` + `emit/HostAccessRewriter` + `runtime/Refl`）
- [x] 补丁入口类生成（`emit/PatchEmitter`）
- [x] CLI（`cli/Main.kt` + `cli/AutopatchCli.kt`，多目录扫描）
- [x] 全链路单测（`src/test/...`）
- [ ] 云端 `workflow_dispatch` 集成

## 已知空缺

- **Kotlin `inline` 函数无法从被调方字节码识别**：调用点已内联，补被调方无效。识别它需要
  解析 Kotlin `@Metadata`，尚未实现；闸门目前以 warning 提示人工确认。
- `suspend` 函数仅部分支持：状态机类是合成类（不可插桩），挂起点结构变化的改动会被
  闸门按「不可插桩」整包拒绝；挂起点不变的纯逻辑改动可以热修。
- 接口 default 方法不可热修（接口不插桩）。
- 补丁实现抛出的异常在原方法 try 块覆盖范围之外传播，作者需自行兜底（见宿主
  `PatchDispatcher` 的作者须知）。

## 构建

```bash
# 在主仓里借用 root 的 gradle wrapper（本项目暂无独立 wrapper）
./gradlew.bat -p autopatch test
```

## CLI 用法

```bash
autopatch --base <androidApp的kotlin-classes>,<shared的kotlin-classes> \
          --head <修好后的androidApp>,<修好后的shared> \
          --out <outDir> [--engine immediate|restart] [--host com/taotao/music] \
          [--allow com/taotao/music/data/,com/taotao/music/player/,com/taotao/music/update/]
```

生成重启生效补丁的例子：

```powershell
autopatch --base "base-app;shared-base" --head "fixed-app;shared-fixed" `
  --out build/restart-patch-classes --engine restart `
  --allow com/taotao/music/data/,com/taotao/music/player/,com/taotao/music/update/
.\gradlew.bat :patch:buildPatch -PpatchClasses="build/restart-patch-classes" -PpatchVersion=12 -PpatchEngine=restart -PbaseApk="releases/base.apk"
```

如果安装包使用多个 split APK，须将生成补丁时的完整基线集合传给 `-PbaseApks`，以分号分隔：

```powershell
.\gradlew.bat :patch:buildPatch -PpatchClasses="build/restart-patch-classes" -PpatchVersion=12 -PpatchEngine=restart -PbaseApks="releases/base.apk;releases/feature.apk"
```

只能使用与用户设备上实际安装代码完全对应的 APK 集合；重新签名或重打包但 DEX 未变不影响此指纹，任何 DEX 变化都会要求重新生成补丁。

上传生成的 `patch-12.apk` 后，在后台发布时选择 **重启后生效**；即时补丁使用默认引擎并选择 **即时生效**。两边模式必须匹配。

- `--base` / `--head` 支持逗号分隔多目录；同一内部名不允许出现在两个目录里。
- `--allow` 未传时默认取插桩三包（**必须与 build-logic 的
  `HotfixInstrumentationPlugin.includedPackages` 保持一致，改一边同步另一边**）。
