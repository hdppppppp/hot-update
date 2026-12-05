package com.taotao.music.hotfix

import android.content.Context
import android.content.SharedPreferences
import com.taotao.music.update.PatchActivationMode

/**
 * 热修复的本地状态。
 *
 * 除了记住"当前装了哪个补丁"，还承担**自愈**职责，这是整套机制敢上线的前提 ——
 * 唯一的修复通道本身就是更新通道，一个能让应用起不来的补丁如果不能自己退回去，
 * 就没有任何补救手段。
 *
 * 自愈靠一个加载尝试计数：
 *
 * - 每次加载补丁前把计数 +1 并**立刻写盘**（写在加载之前，否则加载过程直接崩就丢了）
 * - 应用平稳跑起来后清零
 * - 启动时发现计数已经不为 0，说明上一次加载后没能走到"平稳"，直接弃用该补丁
 *
 * 所以最坏情况是崩一次就自动回滚，而不是反复崩。
 *
 * ## 为什么要记「最近一次结果」
 *
 * 整条补丁链路原本只往 logcat 写日志。测试机连不上 adb，于是补丁没生效时
 * **界面上没有任何信息**：不知道是版本号不匹配、下载失败、校验不符，还是加载抛异常。
 * 真实发生过一次这样的排查，只能靠猜。所以每一步的结论都落盘，设置页直接读出来。
 */
class HotfixStore internal constructor(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("hotfix", Context.MODE_PRIVATE))

    internal data class InstalledPatch(
        val version: Int,
        val targetVersionCode: Long,
        val attempts: Int,
        val mode: PatchActivationMode = PatchActivationMode.IMMEDIATE,
        val pendingVersion: Int = 0,
        val pendingTargetVersionCode: Long = 0L,
        val pendingMode: PatchActivationMode = PatchActivationMode.IMMEDIATE,
    )

    /** An on-disk artifact identity; patch versions are scoped to a host version. */
    internal data class PatchArtifact(val version: Int, val targetVersionCode: Long)

    /** Files that must remain available for the active patch, staged candidate, or rollback. */
    internal fun protectedPatchArtifacts(): Set<PatchArtifact> = synchronized(stateLock) {
        buildSet {
            fun addIfValid(version: Int, target: Long) {
                if (version > 0 && target > 0L) add(PatchArtifact(version, target))
            }

            addIfValid(patchVersion(), targetVersionCode())
            addIfValid(pendingPatchVersion(), pendingTargetVersionCode())
            if (preferences.getBoolean(KEY_HAS_PREVIOUS, false)) {
                addIfValid(
                    preferences.getInt(KEY_PREVIOUS_VERSION, 0),
                    preferences.getLong(KEY_PREVIOUS_TARGET, 0L),
                )
                addIfValid(
                    preferences.getInt(KEY_PREVIOUS_PENDING_VERSION, 0),
                    preferences.getLong(KEY_PREVIOUS_PENDING_TARGET, 0L),
                )
            }
        }
    }

    /** 当前应生效的补丁版本，0 表示没有。 */
    fun patchVersion(): Int = preferences.getInt(KEY_VERSION, 0)

    /** 这个补丁是给哪个应用版本做的。宿主版本不匹配时补丁必须失效。 */
    fun targetVersionCode(): Long = preferences.getLong(KEY_TARGET, 0L)

    fun activationMode(): PatchActivationMode = readMode(KEY_MODE)

    /** Candidate downloaded in restart mode; it is not active until the next process startup. */
    fun pendingPatchVersion(): Int = preferences.getInt(KEY_PENDING_VERSION, 0)

    fun pendingTargetVersionCode(): Long = preferences.getLong(KEY_PENDING_TARGET, 0L)

    fun pendingActivationMode(): PatchActivationMode = readMode(KEY_PENDING_MODE)

    internal fun pendingPatch(): InstalledPatch? = synchronized(stateLock) {
        val version = pendingPatchVersion()
        if (version <= 0) null else InstalledPatch(
            version,
            pendingTargetVersionCode(),
            0,
            mode = readMode(KEY_PENDING_MODE),
        )
    }

    /**
     * 记下一个刚下载好的补丁。
     *
     * [pendingAttempt] 为真表示这次会立即加载（下载完就生效那条路径），
     * 因此把尝试计数预置为 1 —— 万一它把当前进程搞崩，下次启动就能立刻回滚。
     */
    fun install(
        patchVersion: Int,
        targetVersionCode: Long,
        pendingAttempt: Boolean,
        mode: PatchActivationMode = PatchActivationMode.IMMEDIATE,
    ) {
        synchronized(stateLock) {
            val previous = snapshot()
            val committed = preferences.edit()
                .putInt(KEY_VERSION, patchVersion)
                .putLong(KEY_TARGET, targetVersionCode)
                .putInt(KEY_ATTEMPTS, if (pendingAttempt) 1 else 0)
                .putString(KEY_MODE, mode.name)
                .remove(KEY_PENDING_VERSION)
                .remove(KEY_PENDING_TARGET)
                .remove(KEY_PENDING_MODE)
                .remove(KEY_FAILED)
                .remove(KEY_FAILED_TARGET)
                .remove(KEY_REASON)
                .remove(KEY_HAS_PREVIOUS)
                .remove(KEY_PREVIOUS_VERSION)
                .remove(KEY_PREVIOUS_TARGET)
                .remove(KEY_PREVIOUS_ATTEMPTS)
                .remove(KEY_PREVIOUS_MODE)
                .remove(KEY_PREVIOUS_PENDING_VERSION)
                .remove(KEY_PREVIOUS_PENDING_TARGET)
                .remove(KEY_PREVIOUS_PENDING_MODE)
                .commit()
            if (!committed) {
                // commit 失败仍会修改 SharedPreferences 的内存值，恢复它以免本进程
                // 把一个从未加载的新补丁当成已安装；无论恢复是否落盘都拒绝执行新代码。
                restore(previous)
                error("无法持久化补丁状态，已取消加载")
            }
        }
    }

    /** 快照与安装共用一个锁，不能遗漏恰好在替换前完成的旧补丁确认。 */
    internal fun stageReplacement(
        patchVersion: Int,
        targetVersionCode: Long,
        mode: PatchActivationMode = PatchActivationMode.IMMEDIATE,
    ): InstalledPatch = synchronized(stateLock) {
        val previousState = snapshot()
        val previous = InstalledPatch(
            this.patchVersion(), this.targetVersionCode(), attempts(), activationMode(),
            pendingPatchVersion(), pendingTargetVersionCode(), readMode(KEY_PENDING_MODE),
        )
        val committed = preferences.edit()
            .putBoolean(KEY_HAS_PREVIOUS, true)
            .putInt(KEY_PREVIOUS_VERSION, previous.version)
            .putLong(KEY_PREVIOUS_TARGET, previous.targetVersionCode)
            .putInt(KEY_PREVIOUS_ATTEMPTS, previous.attempts)
            .putString(KEY_PREVIOUS_MODE, previous.mode.name)
            .putInt(KEY_PREVIOUS_PENDING_VERSION, previous.pendingVersion)
            .putLong(KEY_PREVIOUS_PENDING_TARGET, previous.pendingTargetVersionCode)
            .putString(KEY_PREVIOUS_PENDING_MODE, previous.pendingMode.name)
            .putInt(KEY_VERSION, patchVersion)
            .putLong(KEY_TARGET, targetVersionCode)
            .putInt(KEY_ATTEMPTS, 1)
            .putString(KEY_MODE, mode.name)
            .remove(KEY_PENDING_VERSION)
            .remove(KEY_PENDING_TARGET)
            .remove(KEY_PENDING_MODE)
            .remove(KEY_FAILED)
            .remove(KEY_FAILED_TARGET)
            .remove(KEY_REASON)
            .commit()
        if (!committed) {
            restore(previousState)
            error("无法持久化补丁替换状态，已取消加载")
        }
        previous
    }

    /** Persist a validated restart-mode candidate without changing the currently active patch. */
    internal fun stagePending(
        patchVersion: Int,
        targetVersionCode: Long,
        mode: PatchActivationMode,
    ) = synchronized(stateLock) {
        require(patchVersion > 0 && targetVersionCode > 0L)
        require(mode == PatchActivationMode.RESTART)
        val previous = snapshot()
        val committed = preferences.edit()
            .putInt(KEY_PENDING_VERSION, patchVersion)
            .putLong(KEY_PENDING_TARGET, targetVersionCode)
            .putString(KEY_PENDING_MODE, mode.name)
            .remove(KEY_FAILED)
            .remove(KEY_FAILED_TARGET)
            .remove(KEY_REASON)
            .commit()
        if (!committed) {
            restore(previous)
            error("无法持久化待重启补丁，已取消安装")
        }
    }

    /** Promote a staged candidate only during process startup, retaining the old patch as rollback. */
    internal fun activatePending(): InstalledPatch? = synchronized(stateLock) {
        val candidate = pendingPatch() ?: return@synchronized null
        val previousState = snapshot()
        val previous = InstalledPatch(
            patchVersion(), targetVersionCode(), attempts(), activationMode(),
            pendingPatchVersion(), pendingTargetVersionCode(), readMode(KEY_PENDING_MODE),
        )
        val committed = preferences.edit()
            .putBoolean(KEY_HAS_PREVIOUS, true)
            .putInt(KEY_PREVIOUS_VERSION, previous.version)
            .putLong(KEY_PREVIOUS_TARGET, previous.targetVersionCode)
            .putInt(KEY_PREVIOUS_ATTEMPTS, previous.attempts)
            .putString(KEY_PREVIOUS_MODE, previous.mode.name)
            .putInt(KEY_PREVIOUS_PENDING_VERSION, previous.pendingVersion)
            .putLong(KEY_PREVIOUS_PENDING_TARGET, previous.pendingTargetVersionCode)
            .putString(KEY_PREVIOUS_PENDING_MODE, previous.pendingMode.name)
            .putInt(KEY_VERSION, candidate.version)
            .putLong(KEY_TARGET, candidate.targetVersionCode)
            .putInt(KEY_ATTEMPTS, 0)
            .putString(KEY_MODE, candidate.mode.name)
            .remove(KEY_PENDING_VERSION)
            .remove(KEY_PENDING_TARGET)
            .remove(KEY_PENDING_MODE)
            .remove(KEY_FAILED)
            .remove(KEY_FAILED_TARGET)
            .remove(KEY_REASON)
            .commit()
        if (!committed) {
            restore(previousState)
            error("无法持久化待重启补丁状态，已取消加载")
        }
        candidate
    }

    /** Blacklist a failed active candidate and atomically restore the previous patch, if any. */
    internal fun rollbackFailedAttempt(failedVersion: Int, failedTarget: Long, reason: String): InstalledPatch =
        synchronized(stateLock) {
            check(patchVersion() == failedVersion && targetVersionCode() == failedTarget) {
                "补丁状态已变化，不能回滚过期的补丁"
            }
            val hasPrevious = preferences.getBoolean(KEY_HAS_PREVIOUS, false)
            val previous = if (hasPrevious) {
                InstalledPatch(
                    preferences.getInt(KEY_PREVIOUS_VERSION, 0),
                    preferences.getLong(KEY_PREVIOUS_TARGET, 0L),
                    preferences.getInt(KEY_PREVIOUS_ATTEMPTS, 0),
                    readMode(KEY_PREVIOUS_MODE),
                    preferences.getInt(KEY_PREVIOUS_PENDING_VERSION, 0),
                    preferences.getLong(KEY_PREVIOUS_PENDING_TARGET, 0L),
                    readMode(KEY_PREVIOUS_PENDING_MODE),
                )
            } else InstalledPatch(
                0, 0L, 0, pendingVersion = pendingPatchVersion(),
                pendingTargetVersionCode = pendingTargetVersionCode(),
                pendingMode = readMode(KEY_PENDING_MODE),
            )
            // A restart candidate is copied into the rollback snapshot when it is promoted.
            // Once that candidate fails, restore the old active patch but do not re-queue the
            // failed candidate for the next launch.
            val restored = if (previous.pendingVersion == failedVersion &&
                previous.pendingTargetVersionCode == failedTarget
            ) {
                previous.copy(pendingVersion = 0, pendingTargetVersionCode = 0L)
            } else {
                previous
            }
            val editor = preferences.edit()
                .putInt(KEY_FAILED, failedVersion)
                .putLong(KEY_FAILED_TARGET, failedTarget)
                .putString(KEY_REASON, reason)
                .putInt(KEY_ATTEMPTS, restored.attempts)
                .putInt(KEY_PENDING_VERSION, restored.pendingVersion)
                .putLong(KEY_PENDING_TARGET, restored.pendingTargetVersionCode)
                .putString(KEY_PENDING_MODE, restored.pendingMode.name)
            if (previous.version > 0) {
                editor.putInt(KEY_VERSION, restored.version)
                    .putLong(KEY_TARGET, restored.targetVersionCode)
                    .putString(KEY_MODE, restored.mode.name)
            } else {
                editor.remove(KEY_VERSION).remove(KEY_TARGET).remove(KEY_MODE)
            }
            check(editor.remove(KEY_HAS_PREVIOUS)
                .remove(KEY_PREVIOUS_VERSION)
                .remove(KEY_PREVIOUS_TARGET)
                .remove(KEY_PREVIOUS_ATTEMPTS)
                .remove(KEY_PREVIOUS_MODE)
                .remove(KEY_PREVIOUS_PENDING_VERSION)
                .remove(KEY_PREVIOUS_PENDING_TARGET)
                .remove(KEY_PREVIOUS_PENDING_MODE)
                .commit()) { "无法持久化补丁回滚状态" }
            restored
        }

    /** 分发器恢复旧版本后同步恢复其启动状态，同时保留新补丁的失败记录。 */
    internal fun restoreAfterFailedReplacement(previous: InstalledPatch, failedVersion: Int, failedTarget: Long) {
        synchronized(stateLock) {
            check(patchVersion() == 0 && failedPatchVersion(failedTarget) == failedVersion) {
                "补丁状态已变化，不能恢复过期的补丁快照"
            }
            check(preferences.edit()
                .putInt(KEY_VERSION, previous.version)
                .putLong(KEY_TARGET, previous.targetVersionCode)
                .putInt(KEY_ATTEMPTS, previous.attempts)
                .putString(KEY_MODE, previous.mode.name)
                .putInt(KEY_PENDING_VERSION, previous.pendingVersion)
                .putLong(KEY_PENDING_TARGET, previous.pendingTargetVersionCode)
                .putString(KEY_PENDING_MODE, previous.pendingMode.name)
                .remove(KEY_HAS_PREVIOUS)
                .remove(KEY_PREVIOUS_VERSION)
                .remove(KEY_PREVIOUS_TARGET)
                .remove(KEY_PREVIOUS_ATTEMPTS)
                .remove(KEY_PREVIOUS_MODE)
                .remove(KEY_PREVIOUS_PENDING_VERSION)
                .remove(KEY_PREVIOUS_PENDING_TARGET)
                .remove(KEY_PREVIOUS_PENDING_MODE)
                .commit()) { "无法持久化上一个补丁的恢复状态" }
        }
    }

    /** 加载尝试次数。启动时不为 0 就说明上次没能平稳跑起来。 */
    fun attempts(): Int = preferences.getInt(KEY_ATTEMPTS, 0)

    /** 必须在真正加载**之前**调用并同步写盘，否则加载即崩时这条记录会丢。 */
    fun beginAttempt() {
        synchronized(stateLock) {
            val previous = attempts()
            if (!preferences.edit().putInt(KEY_ATTEMPTS, previous + 1).commit()) {
                preferences.edit().putInt(KEY_ATTEMPTS, previous).commit()
                error("无法持久化补丁加载标记，已取消加载")
            }
        }
    }

    /** 应用已平稳运行，确认补丁可用。 */
    fun confirm() = synchronized(stateLock) { confirm(patchVersion()) }

    /** 只确认被实际观察过的版本；旧补丁的延迟确认不能清掉新补丁的保护标记。 */
    fun confirm(patchVersion: Int) {
        synchronized(stateLock) {
            if (patchVersion <= 0 || patchVersion != this.patchVersion() || attempts() == 0) return
            preferences.edit()
                .putInt(KEY_ATTEMPTS, 0)
                .remove(KEY_HAS_PREVIOUS)
                .remove(KEY_PREVIOUS_VERSION)
                .remove(KEY_PREVIOUS_TARGET)
                .remove(KEY_PREVIOUS_ATTEMPTS)
                .remove(KEY_PREVIOUS_MODE)
                .remove(KEY_PREVIOUS_PENDING_VERSION)
                .remove(KEY_PREVIOUS_PENDING_TARGET)
                .remove(KEY_PREVIOUS_PENDING_MODE)
                .apply()
        }
    }

    /**
     * 弃用补丁，退回未打补丁的状态。
     *
     * 记下失败的版本号：服务端可能还在下发同一个补丁，不记住会陷入
     * 「下载 → 崩 → 回滚 → 再下载」的循环。
     *
     * 同时记下**它是给哪个宿主版本的**。补丁版本号是按宿主版本各自从 1 开始编的，
     * 所以 vc71 的 v1 和 vc72 的 v1 是两个完全不同的补丁。只记版本号的话，
     * 一个在旧宿主上失败过的 v1 会把新宿主上同名的 v1 一并拦掉 ——
     * 而 SharedPreferences 跨升级保留，于是**每次升级都会撞**，
     * 表现成"新版本装上了但补丁永远装不上，必须手动清一次失败记录"。
     */
    fun disable(patchVersion: Int, reason: String) {
        synchronized(stateLock) {
            // 先取出来：同一次编辑里 KEY_TARGET 会被删掉。
            val failedTarget = targetVersionCode()
            preferences.edit()
                .remove(KEY_VERSION)
                .remove(KEY_TARGET)
                .putInt(KEY_ATTEMPTS, 0)
                .putInt(KEY_FAILED, patchVersion)
                .putLong(KEY_FAILED_TARGET, failedTarget)
                .putString(KEY_REASON, reason)
                .apply()
        }
    }

    /**
     * 已知加载失败过的补丁版本，不再重试。
     *
     * [installedVersionCode] 用来判断这条记录还算不算数：宿主已经换版本了，
     * 旧宿主上的失败记录不该影响新宿主上同名的补丁。
     */
    fun failedPatchVersion(installedVersionCode: Long): Int {
        val failedTarget = preferences.getLong(KEY_FAILED_TARGET, 0L)
        if (failedTarget != 0L && failedTarget != installedVersionCode) return 0
        return preferences.getInt(KEY_FAILED, 0)
    }

    fun failureReason(): String? = preferences.getString(KEY_REASON, null)

    /**
     * 记下链路里最近一次发生了什么，供设置页展示。
     *
     * 每一个「不装」的分支都要调它 —— 静默返回 false 是这套机制最难排查的地方：
     * 界面上看不出区别，而 logcat 在测试机上取不到。
     */
    fun note(outcome: String) {
        preferences.edit()
            .putString(KEY_OUTCOME, outcome)
            .putLong(KEY_OUTCOME_AT, System.currentTimeMillis())
            .apply()
    }

    fun lastOutcome(): String? = preferences.getString(KEY_OUTCOME, null)

    fun lastOutcomeAt(): Long = preferences.getLong(KEY_OUTCOME_AT, 0L)

    /**
     * 解除"这个补丁失败过"的记忆，让服务端下发的同一版本能被重新尝试。
     *
     * [failedPatchVersion] 原本没有任何清除入口：补丁一旦失败过一次就永久装不上，
     * 而用户看不到原因也没有重试手段 —— 这是个死锁。所以设置页要有一个显式出口。
     * 不清 [KEY_VERSION]：正在生效的补丁不该被这个动作弄掉。
     */
    fun forgetFailure() = synchronized(stateLock) {
        preferences.edit()
            .remove(KEY_FAILED)
            .remove(KEY_FAILED_TARGET)
            .remove(KEY_REASON)
            .putString(KEY_OUTCOME, "已清除失败记录，下次检查更新会重新尝试")
            .putLong(KEY_OUTCOME_AT, System.currentTimeMillis())
            .apply()
    }

    /** 换账号或宿主升级后清空，避免旧状态影响判断。 */
    fun clear() = synchronized(stateLock) { preferences.edit().clear().apply() }

    private data class PatchState(
        val version: Int,
        val target: Long,
        val attempts: Int,
        val failed: Int,
        val failedTarget: Long,
        val reason: String?,
        val mode: String,
        val pendingVersion: Int,
        val pendingTarget: Long,
        val pendingMode: String,
        val hasPrevious: Boolean,
        val previousVersion: Int,
        val previousTarget: Long,
        val previousAttempts: Int,
        val previousMode: String,
        val previousPendingVersion: Int,
        val previousPendingTarget: Long,
        val previousPendingMode: String,
    )

    private fun snapshot() = PatchState(
        patchVersion(),
        targetVersionCode(),
        attempts(),
        preferences.getInt(KEY_FAILED, 0),
        preferences.getLong(KEY_FAILED_TARGET, 0L),
        failureReason(),
        preferences.getString(KEY_MODE, PatchActivationMode.IMMEDIATE.name) ?: PatchActivationMode.IMMEDIATE.name,
        pendingPatchVersion(),
        pendingTargetVersionCode(),
        preferences.getString(KEY_PENDING_MODE, PatchActivationMode.IMMEDIATE.name) ?: PatchActivationMode.IMMEDIATE.name,
        preferences.getBoolean(KEY_HAS_PREVIOUS, false),
        preferences.getInt(KEY_PREVIOUS_VERSION, 0),
        preferences.getLong(KEY_PREVIOUS_TARGET, 0L),
        preferences.getInt(KEY_PREVIOUS_ATTEMPTS, 0),
        preferences.getString(KEY_PREVIOUS_MODE, PatchActivationMode.IMMEDIATE.name) ?: PatchActivationMode.IMMEDIATE.name,
        preferences.getInt(KEY_PREVIOUS_PENDING_VERSION, 0),
        preferences.getLong(KEY_PREVIOUS_PENDING_TARGET, 0L),
        preferences.getString(KEY_PREVIOUS_PENDING_MODE, PatchActivationMode.IMMEDIATE.name) ?: PatchActivationMode.IMMEDIATE.name,
    )

    private fun restore(state: PatchState) {
        preferences.edit()
            .putInt(KEY_VERSION, state.version)
            .putLong(KEY_TARGET, state.target)
            .putInt(KEY_ATTEMPTS, state.attempts)
            .putInt(KEY_FAILED, state.failed)
            .putLong(KEY_FAILED_TARGET, state.failedTarget)
            .putString(KEY_REASON, state.reason)
            .putString(KEY_MODE, state.mode)
            .putInt(KEY_PENDING_VERSION, state.pendingVersion)
            .putLong(KEY_PENDING_TARGET, state.pendingTarget)
            .putString(KEY_PENDING_MODE, state.pendingMode)
            .putBoolean(KEY_HAS_PREVIOUS, state.hasPrevious)
            .putInt(KEY_PREVIOUS_VERSION, state.previousVersion)
            .putLong(KEY_PREVIOUS_TARGET, state.previousTarget)
            .putInt(KEY_PREVIOUS_ATTEMPTS, state.previousAttempts)
            .putString(KEY_PREVIOUS_MODE, state.previousMode)
            .putInt(KEY_PREVIOUS_PENDING_VERSION, state.previousPendingVersion)
            .putLong(KEY_PREVIOUS_PENDING_TARGET, state.previousPendingTarget)
            .putString(KEY_PREVIOUS_PENDING_MODE, state.previousPendingMode)
            .commit()
    }

    private fun readMode(key: String): PatchActivationMode =
        runCatching { PatchActivationMode.valueOf(preferences.getString(key, null) ?: "") }
            .getOrDefault(PatchActivationMode.IMMEDIATE)

    private companion object {
        // HotfixLoader 与 HotfixInstaller 各有一个 Store 实例，实例锁无法保护它们之间
        // 的「比较版本 -> 确认」与「替换版本 -> 标记待确认」操作。
        val stateLock = Any()
        const val KEY_VERSION = "patch_version"
        const val KEY_TARGET = "target_version_code"
        const val KEY_ATTEMPTS = "load_attempts"
        const val KEY_MODE = "patch_activation_mode"
        const val KEY_PENDING_VERSION = "pending_patch_version"
        const val KEY_PENDING_TARGET = "pending_patch_target_version_code"
        const val KEY_PENDING_MODE = "pending_patch_activation_mode"
        const val KEY_HAS_PREVIOUS = "has_previous_patch"
        const val KEY_PREVIOUS_VERSION = "previous_patch_version"
        const val KEY_PREVIOUS_TARGET = "previous_patch_target_version_code"
        const val KEY_PREVIOUS_ATTEMPTS = "previous_patch_attempts"
        const val KEY_PREVIOUS_MODE = "previous_patch_activation_mode"
        const val KEY_PREVIOUS_PENDING_VERSION = "previous_pending_patch_version"
        const val KEY_PREVIOUS_PENDING_TARGET = "previous_pending_patch_target_version_code"
        const val KEY_PREVIOUS_PENDING_MODE = "previous_pending_patch_activation_mode"
        const val KEY_FAILED = "failed_version"
        const val KEY_FAILED_TARGET = "failed_target_version_code"
        const val KEY_REASON = "failure_reason"
        const val KEY_OUTCOME = "last_outcome"
        const val KEY_OUTCOME_AT = "last_outcome_at"
    }
}
