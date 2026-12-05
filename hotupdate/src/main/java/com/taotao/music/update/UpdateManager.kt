package com.taotao.music.update

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taotao.music.hotfix.HotfixInstaller
import com.taotao.music.hotfix.PatchInstallResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 热更新流程编排：检查、下载、安装。
 *
 * 状态以 Compose 状态暴露，界面只读不写。所有网络与磁盘动作都在 IO 线程执行，
 * 状态回写发生在主线程。
 *
 * 宿主依赖（令牌、设备号、远程配置与划掉记录的本地存储）经 [UpdateHost] 注入：
 * 模块本身不依赖 app 的会话与 Room，独立维护时只需实现这一个契约。
 */
class UpdateManager(
    context: Context,
    private val host: UpdateHost,
    initialPatchVersion: Int = 0,
    private val channel: String = "release",
    /** 状态桥接与后台任务的作用域；默认自建，宿主传自己的作用域可统一生命周期。 */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val appContext = context.applicationContext
    private val api = AppUpdateApi(host)
    private val downloader = UpdateDownloader(appContext, host.userAgent)
    private val installer = UpdateInstaller(appContext)
    private val hotfix = HotfixInstaller(appContext, host.userAgent)

    /** 远程配置缓存，界面可直接读取，取不到时用代码内默认值。 */
    val remoteConfig: UpdateConfigStore get() = host.config

    /** 检查和下载互斥；状态从 flow 同步读取，避免 Compose 桥接尚未执行时重复进入。 */
    private val operationLock = Mutex()

    /**
     * 状态的单一事实源。Compose 客户端仍直接读 [status] 等属性（零改动）；
     * 非 Compose 客户端（Service、普通 Activity、桌面端桥接等）订阅
     * [statusFlow] / [events] 拿同样的信息，不引入 Compose 依赖。
     */
    private val _statusFlow = MutableStateFlow(UpdateStatus())

    var status by mutableStateOf(UpdateStatus())
        private set

    /**
     * [status] 的 StateFlow 视图。
     *
     * 两个通道由 [init] 里的单向桥接保持同步：所有写路径改 flow，
     * flow 订阅把值回填到 Compose 状态。非 Compose 客户端订阅它即可获得
     * 与 Compose 重组完全一致的更新序列（StateFlow 去重相同值）。
     */
    val statusFlow: StateFlow<UpdateStatus> = _statusFlow.asStateFlow()

    private val currentStatus: UpdateStatus get() = _statusFlow.value

    /**
     * 手动检查的结果，供界面弹一次提示后自行清空。
     * 后台检查刻意不写它 —— 网络不好不该打扰用户。
     */
    var manualResult by mutableStateOf<String?>(null)
        private set

    /**
     * 手动检查结果与下载进度错误的回调通道（非 Compose 客户端用）。
     *
     * SharedFlow 会重放最近 1 条 manualResult，新订阅者也能立刻拿到
     * 当前待展示的提示；consumeManualResult 会清除重放缓存。
     */
    private val _events = MutableSharedFlow<HotUpdateEvent>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val events: SharedFlow<HotUpdateEvent> = _events.asSharedFlow()

    /** 本机已安装的版本号，用于上报和比对。 */
    val installedVersionCode: Long = versionCodeOf(packageInfo())
    val installedVersionName: String = packageInfo()?.versionName ?: "未知"

    /**
     * 当前生效的热修复补丁版本，0 表示没有。
     *
     * 初值来自 Application 启动时的加载结果，**必须在构造时就填上**：
     * `check()` 是网络调用，可能比"平稳运行后确认"那个 5 秒延迟先跑完。
     * 初值留 0 的话，启动时已经加载好的补丁会被判成"有新补丁"再下载一遍。
     *
     * Compose 客户端可以直接观察；普通 View/Service 可订阅 activePatchVersionFlow。
     * 新补丁的确认由 PatchConfirmation 按版本独立调度。
     */
    var activePatchVersion by mutableStateOf(initialPatchVersion)
        private set

    private val _activePatchVersionFlow = MutableStateFlow(initialPatchVersion)
    val activePatchVersionFlow: StateFlow<Int> = _activePatchVersionFlow.asStateFlow()

    /** Restart-mode candidate downloaded and waiting for the next process start; 0 means none. */
    private val _pendingPatchVersionFlow = MutableStateFlow(0)
    val pendingPatchVersionFlow: StateFlow<Int> = _pendingPatchVersionFlow.asStateFlow()

    private val patchConfirmation = PatchConfirmation(scope, initialPatchVersion) { version -> hotfix.confirm(version) }

    init {
        // Main.immediate 可能立即执行，所有被订阅字段和 Compose delegate 必须先初始化。
        scope.launch(Dispatchers.Main.immediate) { _statusFlow.collect { status = it } }
        scope.launch(Dispatchers.Main.immediate) { _activePatchVersionFlow.collect { activePatchVersion = it } }
    }

    /**
     * 确认热修复补丁可用。
     *
     * 必须在应用**平稳跑起来之后**调用，不是刚启动就调 —— 这是自愈机制的另一半：
     * 加载前记了尝试计数，只有走到这里才清零；太早调等于把保护关掉。
     *
     * [activeVersion] 是宿主已经观察并确认稳定的版本。旧版本的确认不能清掉新补丁的
     * 回滚标记；应用确认稳定后，中途安装的每个新补丁会独立观察 5 秒再确认。
     */
    fun confirmPatch(activeVersion: Int) {
        patchConfirmation.confirmAppStable(activeVersion)
    }

    /**
     * 检查更新并落盘远程配置。
     *
     * [manual] 为真表示用户主动点了「检查更新」：此时必须给出可见结果，
     * 因为静默失败在按钮上的表现是「点了没反应」。后台检查仍然保持安静 ——
     * 网络不好不该让用户看到一个错误弹窗。
     *
     * 检查是**非破坏性**的：失败时保留已经发现的更新，不把 AVAILABLE 抹回 UP_TO_DATE。
     * 会话中途会被响应头触发重查，抹掉状态等于让用户刚看到的更新提示消失。
     */
    suspend fun check(manual: Boolean = false) {
        // tryLock 而不是 lock：重复触发直接丢弃，不排队。
        if (!operationLock.tryLock()) return
        val previous = currentStatus
        try {
            publishStatus(previous.copy(stage = UpdateStage.CHECKING))
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    api.bootstrap(installedVersionCode, Build.VERSION.SDK_INT, host.deviceId(), channel)
                }
            }.getOrElse {
                if (it is CancellationException) {
                    publishStatus(previous)
                    throw it
                }
                // 失败时回到检查前的状态，而不是造一个全新的 UP_TO_DATE。
                publishStatus(if (previous.stage == UpdateStage.CHECKING) UpdateStatus(stage = UpdateStage.UP_TO_DATE) else previous)
                if (manual) publishManualResult("检查更新失败，请稍后再试")
                return
            }

            withContext(Dispatchers.IO) { remoteConfig.save(result.config, result.configVersion) }

            // 热修复始终后台静默安装；用户只关心整包版本，不展示补丁状态或失败细节。
            result.patch?.let { patch ->
                withContext(Dispatchers.IO) {
                    val currentVersion = _activePatchVersionFlow.value
                    when (hotfix.installWithResult(patch, installedVersionCode, currentVersion)) {
                        PatchInstallResult.ACTIVATED -> {
                            // 在回到调用者前记录加载结果；调用者取消不能丢掉已经生效补丁的确认。
                            _activePatchVersionFlow.value = patch.patchVersion
                            _pendingPatchVersionFlow.value = 0
                            patchConfirmation.activated(patch.patchVersion)
                        }
                        PatchInstallResult.PENDING_RESTART -> _pendingPatchVersionFlow.value = patch.patchVersion
                        PatchInstallResult.SKIPPED -> if (currentVersion > 0 && patch.patchVersion > currentVersion) {
                            // 替换期间旧版本的确认可能被存储层版本保护忽略；恢复后重新观察旧补丁。
                            patchConfirmation.activated(currentVersion)
                        }
                    }
                }
            }

            val release = result.release
            if (release == null || release.versionCode <= installedVersionCode) {
                // 服务端不该下发不高于当前版本的包，真出现时按无更新处理，避免死循环提示。
                publishStatus(UpdateStatus(stage = UpdateStage.UP_TO_DATE))
                if (manual) publishManualResult("已是最新版本 $installedVersionName")
                return
            }
            // 用户划掉过这个版本就不再自动弹；手动检查视为明确想看，忽略这条记录。
            if (!manual && !result.forced && release.versionCode == dismissedVersionCode()) {
                publishStatus(UpdateStatus(stage = UpdateStage.UP_TO_DATE))
                return
            }
            val ready = withContext(Dispatchers.IO) { downloader.completedApk(release) }
            publishStatus(
                if (ready != null) {
                    UpdateStatus(stage = UpdateStage.READY, release = release, forced = result.forced, progressPercent = 100, apk = ready)
                } else {
                    UpdateStatus(stage = UpdateStage.AVAILABLE, release = release, forced = result.forced)
                },
            )
        } catch (error: CancellationException) {
            publishStatus(previous)
            throw error
        } catch (error: Exception) {
            publishStatus(previous)
            if (manual) publishManualResult("检查更新失败，请稍后再试")
        } finally {
            operationLock.unlock()
        }
    }

    /**
     * 响应头带回的版本号提示。
     *
     * 服务端在每个响应上下发当前全量可用的最高版本号，比本机高时才检查整包。
     * 头只是提示，是否真的要更新仍由 `/app/bootstrap` 判定。
     */
    suspend fun onLatestVersionHint(latestVersionCode: Long) {
        if (latestVersionCode <= installedVersionCode) return
        if (latestVersionCode == dismissedVersionCode()) return
        // 已经发现同一个版本就不用再查了。
        if (currentStatus.release?.versionCode == latestVersionCode) return
        if (currentStatus.stage == UpdateStage.DOWNLOADING || currentStatus.stage == UpdateStage.READY) return
        check()
    }

    /**
     * 正常业务响应带回“本 APK 对应的最新补丁号”。只有它严格高于本地补丁时才检查，
     * 所以每次请求只做两个整数比较，不会把 Bootstrap 变成高频轮询。
     */
    suspend fun onLatestPatchHint(latestPatchVersion: Int) {
        if (latestPatchVersion <= _activePatchVersionFlow.value) return
        check()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun consumeManualResult(): String? = manualResult?.also {
        manualResult = null
        _events.resetReplayCache()
    }

    /** 下载安装包。完成后停在 [UpdateStage.READY]，由用户点击触发安装。 */
    suspend fun download() {
        if (!operationLock.tryLock()) return
        try {
            val previous = currentStatus
            val release = previous.release ?: return
            publishStatus(previous.copy(stage = UpdateStage.DOWNLOADING, progressPercent = 0, error = null))
            try {
                val apk = withContext(Dispatchers.IO) {
                    downloader.download(release) { percent ->
                        _statusFlow.update { it.copy(progressPercent = percent) }
                    }
                }
                publishStatus(currentStatus.copy(stage = UpdateStage.READY, progressPercent = 100, apk = apk))
            } catch (error: CancellationException) {
                publishStatus(previous)
                throw error
            } catch (error: Exception) {
                publishStatus(currentStatus.copy(stage = UpdateStage.FAILED, error = error.message ?: "下载失败，请重试"))
            }
        } finally {
            operationLock.unlock()
        }
    }

    /** 唤起安装。失败时把原因写进状态供界面提示。 */
    fun install() {
        val apk = currentStatus.apk ?: return
        installer.install(apk)?.let { reason ->
            publishStatus(currentStatus.copy(stage = UpdateStage.FAILED, error = reason))
        }
    }

    /**
     * 用户忽略本次可选更新；强制更新不允许忽略。
     * 记下版本号并持久化：否则会话中途的重查会让刚划掉的弹窗立刻复活。
     */
    fun dismiss() {
        if (!operationLock.tryLock()) return
        try {
            if (currentStatus.forced) return
            currentStatus.release?.versionCode?.let { host.commitDismissed(it) }
            publishStatus(UpdateStatus(stage = UpdateStage.UP_TO_DATE))
        } finally {
            operationLock.unlock()
        }
    }

    private fun dismissedVersionCode(): Long = host.dismissedVersionCode()

    /** 失败后重试：已下载的分片会被续传复用。 */
    suspend fun retry() {
        if (currentStatus.release == null) check(manual = true) else download()
    }

    /**
     * 唯一的状态写入口：先落 flow（事实源），Compose 状态由 init 桥接同步。
     * StateFlow 对相同值去重，无谓的重组与事件都不会发生。
     */
    private fun publishStatus(value: UpdateStatus) {
        _statusFlow.value = value
    }

    /** 手动检查结果的双通道写入：Compose 状态 + 事件流（供非 Compose 客户端弹提示）。 */
    private fun publishManualResult(message: String) {
        manualResult = message
        _events.tryEmit(HotUpdateEvent.ManualResult(message))
    }

    private fun packageInfo(): PackageInfo? = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0)
    }.getOrNull()

    private fun versionCodeOf(info: PackageInfo?): Long = when {
        info == null -> 0L
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> info.longVersionCode
        else -> @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    private companion object
}

/**
 * 非订阅 [UpdateManager.events] 的客户端可收到的一次性事件。
 *
 * [ManualResult] 与 `manualResult` Compose 状态同源同语义：
 * 后台检查不发，只有用户主动检查才产生。
 */
sealed interface HotUpdateEvent {
    /** 用户主动检查更新的可见结果（成功/失败文案，界面弹一次即可）。 */
    data class ManualResult(val message: String) : HotUpdateEvent
}
