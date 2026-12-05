package com.taotao.music.hotfix

import android.content.Context
import android.util.Log
import com.taotao.music.update.AvailablePatch
import com.taotao.music.update.PatchActivationMode
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.ZipFile
import java.util.zip.ZipException

private val PATCH_SHA256_PATTERN = Regex("[a-fA-F0-9]{64}")

/**
 * 下载并应用热修复补丁。
 *
 * 由更新检查驱动：`bootstrap` 顺带告知有没有补丁，这里判断要不要拿、拿回来验一遍、
 * 然后**立即生效**，不必等重启。
 *
 * 每一步都有明确的拒绝条件，宁可不打补丁也不能装一个来路不明或对不上版本的：
 * 唯一的修复通道本身就是更新通道。
 */
class HotfixInstaller(context: Context, private val userAgent: String) {
    private val appContext = context.applicationContext
    private val store = HotfixStore(appContext)

    /**
     * 处理一个服务端下发的补丁。返回是否有新补丁生效。
     *
     * 每个"不装"的分支都会 [HotfixStore.note] 一句人能读的结论 —— 原来它们只写
     * `Log.w` 就静默返回，而测试机连不上 adb，表现成"点了检查更新什么也没发生"，
     * 完全无法判断卡在哪一步。
     *
     * @param installedVersionCode 本机 versionCode，必须与补丁的目标版本严格相等。
     * @param activePatchVersion 本次启动已生效的补丁版本，用于跳过重复下载。
     */
    fun install(patch: AvailablePatch, installedVersionCode: Long, activePatchVersion: Int): Boolean =
        installWithResult(patch, installedVersionCode, activePatchVersion) == PatchInstallResult.ACTIVATED

    fun installWithResult(
        patch: AvailablePatch,
        installedVersionCode: Long,
        activePatchVersion: Int,
    ): PatchInstallResult = synchronized(installationLock) {
        installLocked(patch, installedVersionCode, activePatchVersion)
    }

    private fun installLocked(
        patch: AvailablePatch,
        installedVersionCode: Long,
        activePatchVersion: Int,
    ): PatchInstallResult = try {
        installLockedUnsafe(patch, installedVersionCode, activePatchVersion)
    } finally {
        // Installation runs on the update IO dispatcher. This also cleans stale artifacts
        // after successful activation, rejection recovery, or a staged restart update.
        runCatching { pruneInactivePatchArtifacts(appContext.filesDir) { store.protectedPatchArtifacts() } }
    }

    private fun installLockedUnsafe(
        patch: AvailablePatch,
        installedVersionCode: Long,
        activePatchVersion: Int,
    ): PatchInstallResult {
        if (patch.targetVersionCode != installedVersionCode) {
            val message = "补丁 ${patch.patchVersion} 是给版本 ${patch.targetVersionCode} 的，本机是 $installedVersionCode，不适用"
            Log.i(TAG, message)
            store.note(message)
            return PatchInstallResult.SKIPPED
        }
        if (patch.patchVersion <= 0 || patch.size < 0L || patch.size > MAX_PATCH_SIZE) {
            store.note("补丁元数据无效或超过 ${MAX_PATCH_SIZE / (1024 * 1024)} MiB 上限，拒绝安装")
            return PatchInstallResult.SKIPPED
        }
        val storedVersion = if (store.targetVersionCode() == installedVersionCode) store.patchVersion() else 0
        val pendingVersion = if (store.pendingTargetVersionCode() == installedVersionCode) store.pendingPatchVersion() else 0
        if (patch.patchVersion == pendingVersion && patch.activationMode != store.pendingActivationMode()) {
            store.note("补丁 ${patch.patchVersion} 已按另一种生效方式暂存；请递增补丁版本号后重新发布")
            return PatchInstallResult.SKIPPED
        }
        if (patch.patchVersion == pendingVersion && patch.activationMode == PatchActivationMode.RESTART) {
            val staged = HotfixLoader.patchFile(appContext, patch.patchVersion, patch.targetVersionCode)
            if (staged.isFile && staged.length() > 0L && runCatching { sha256Of(staged) }.getOrNull()
                    ?.equals(patch.sha256.trim(), ignoreCase = true) == true) {
                store.note("补丁 ${patch.patchVersion} 已暂存，将在下次启动时生效")
                return PatchInstallResult.PENDING_RESTART
            }
        }
        if (patch.patchVersion <= maxOf(activePatchVersion, storedVersion) || patch.patchVersion < pendingVersion) {
            store.note("补丁 ${patch.patchVersion} 已经在生效中，无需重复安装")
            return PatchInstallResult.SKIPPED
        }
        // 加载失败过的补丁不再重试，否则会陷入「下载 → 崩 → 回滚 → 再下载」的循环。
        // 判断带上宿主版本：补丁号按宿主版本各自从 1 开始，旧宿主上失败的 v1
        // 不该拦住新宿主上的 v1。
        if (patch.patchVersion == store.failedPatchVersion(installedVersionCode)) {
            val message = "补丁 ${patch.patchVersion} 之前加载失败过（${store.failureReason() ?: "原因未记录"}），已停止重试。可在设置里清除失败记录"
            Log.w(TAG, message)
            store.note(message)
            return PatchInstallResult.SKIPPED
        }
        val expectedSha256 = patch.sha256.trim()
        if (!PATCH_SHA256_PATTERN.matches(expectedSha256)) {
            store.note("补丁 ${patch.patchVersion} 没有有效的 SHA-256 校验值，拒绝安装")
            return PatchInstallResult.SKIPPED
        }

        val target = HotfixLoader.patchFile(appContext, patch.patchVersion, patch.targetVersionCode)
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.part")
        try {
            download(patch.url, temporary, patch.size)
            val actual = sha256Of(temporary)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                val message = "补丁 ${patch.patchVersion} 校验不一致，期望 ${expectedSha256.take(12)}… 实际 ${actual.take(12)}…"
                Log.w(TAG, message)
                store.note(message)
                return PatchInstallResult.SKIPPED
            }
            validatePatchEngine(temporary, patch.activationMode) { installedDexFingerprint(appContext) }
            if (target.exists() && !target.delete()) {
                store.note("补丁 ${patch.patchVersion} 无法替换损坏的旧文件")
                return PatchInstallResult.SKIPPED
            }
            if (!temporary.renameTo(target)) {
                store.note("补丁 ${patch.patchVersion} 无法写入存储")
                return PatchInstallResult.SKIPPED
            }
            // Android 14（API 34）的「Safer dynamic code loading」：targetSdk ≥ 34 时
            // 所有动态加载的 dex/jar/apk **必须先标记只读**，否则加载时系统直接抛
            //   SecurityException: Writable dex file '...' is not allowed
            // 本项目 targetSdk = 35，所以这一步是必需的，不是可选的加固。
            //
            // 漏掉它的表现极其隐蔽：下载、校验、落盘全部成功，只在 DexClassLoader
            // 构造时抛异常；异常被 applyNow 捕获后补丁被标记为「失败过」而永不重试，
            // 界面上没有任何提示。真实踩过一次，查了很久。
            if (!target.setReadOnly()) {
                store.note("补丁 ${patch.patchVersion} 无法设为只读，Android 14+ 会拒绝加载可写的 dex")
                target.delete()
                return PatchInstallResult.SKIPPED
            }
        } catch (error: Throwable) {
            val message = "补丁 ${patch.patchVersion} 下载失败：${error.message ?: error.javaClass.simpleName}"
            Log.w(TAG, message, error)
            store.note(message)
            return PatchInstallResult.SKIPPED
        } finally {
            temporary.delete()
        }

        if (patch.activationMode == PatchActivationMode.RESTART) {
            return try {
                store.stagePending(patch.patchVersion, patch.targetVersionCode, patch.activationMode)
                store.note("补丁 ${patch.patchVersion} 已校验并暂存，将在下次启动时生效")
                PatchInstallResult.PENDING_RESTART
            } catch (error: Exception) {
                store.note("补丁 ${patch.patchVersion} 待重启状态无法持久化，已取消安装：${error.message ?: error.javaClass.simpleName}")
                target.delete()
                PatchInstallResult.SKIPPED
            }
        }

        return activateImmediately(patch, target)
    }

    private fun activateImmediately(patch: AvailablePatch, target: File): PatchInstallResult {
        // 先记状态再加载：pendingAttempt 为真意味着"这次加载还没被确认"，
        // 万一它把当前进程搞崩，下次启动就会立刻回滚。
        val previous = try {
            store.stageReplacement(patch.patchVersion, patch.targetVersionCode, patch.activationMode)
        } catch (error: Exception) {
            store.note("补丁 ${patch.patchVersion} 状态无法持久化，已取消加载：${error.message ?: error.javaClass.simpleName}")
            target.delete()
            return PatchInstallResult.SKIPPED
        }
        val ok = HotfixLoader.applyNow(appContext, patch.patchVersion, patch.targetVersionCode)
        if (!ok) {
            try {
                store.restoreAfterFailedReplacement(previous, patch.patchVersion, patch.targetVersionCode)
            } catch (error: Exception) {
                store.note("补丁 ${patch.patchVersion} 加载失败，旧补丁状态恢复失败：${error.message ?: error.javaClass.simpleName}")
                return PatchInstallResult.SKIPPED
            }
        }
        store.note(
            if (ok) "补丁 ${patch.patchVersion} 已加载生效"
            else "补丁 ${patch.patchVersion} 加载失败：${store.failureReason() ?: "原因未记录"}",
        )
        return if (ok) PatchInstallResult.ACTIVATED else PatchInstallResult.SKIPPED
    }

    /**
     * 确认补丁可用。
     *
     * 应在应用平稳跑起来之后调用（不是刚启动就调）—— 这个调用是自愈机制的另一半，
     * 太早调等于把保护关掉。
     */
    fun confirm() = store.confirm()

    /** 精确确认当前已经稳定运行的版本，避免旧版本的定时任务提前确认新补丁。 */
    fun confirm(patchVersion: Int) = store.confirm(patchVersion)

    /** 当前状态快照，给设置页展示。 */
    fun diagnose(installedVersionCode: Long, activePatchVersion: Int) = HotfixDiagnostics(
        installedVersionCode = installedVersionCode,
        activePatchVersion = activePatchVersion,
        targetVersionCode = store.targetVersionCode(),
        failedPatchVersion = store.failedPatchVersion(installedVersionCode),
        failureReason = store.failureReason(),
        lastOutcome = store.lastOutcome(),
        lastOutcomeAt = store.lastOutcomeAt(),
        activationMode = store.activationMode(),
        pendingPatchVersion = store.pendingPatchVersion(),
    )

    /** 清除"失败过"的记忆，让下次检查更新重新尝试同一个补丁。 */
    fun forgetFailure() = store.forgetFailure()

    private fun download(url: String, target: File, expectedSize: Long) {
        // 补丁是动态加载执行的代码，传输通道必须加密。sha256 只保证「下载内容与清单一致」，
        // 清单与文件同源时防不了篡改清单的中间人 —— 唯一的门槛就是通道本身，所以协议
        // 不是 https 一律拒绝（防 bootstrap 响应被改成 http:// 后补丁明文落地）。
        var current = URL(url)
        check(current.protocol.equals("https", ignoreCase = true)) {
            "补丁下载地址必须是 https，实际是 ${current.protocol}，已拒绝明文下载"
        }
        check(!current.host.isNullOrBlank() && current.userInfo == null) { "补丁下载地址无效" }
        var redirects = 0
        var connection: HttpURLConnection? = null
        try {
            while (true) {
                val activeConnection = (current.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept-Encoding", "identity")
                }
                connection = activeConnection
                val code = activeConnection.responseCode
                if (code in REDIRECT_CODES) {
                    val next = resolvePatchRedirect(current, activeConnection.getHeaderField("Location"), redirects)
                    redirects++
                    activeConnection.disconnect()
                    connection = null
                    current = next
                    continue
                }
                check(code in 200..299) { "下载补丁失败：HTTP $code" }
                val declaredLength = activeConnection.contentLengthLong
                check(declaredLength <= MAX_PATCH_SIZE) { "补丁超过 ${MAX_PATCH_SIZE / (1024 * 1024)} MiB 上限" }
                check(declaredLength <= 0L || expectedSize <= 0L || declaredLength == expectedSize) {
                    "补丁响应大小与服务端清单不符"
                }
                // 补丁只有几 KB，不做断点续传；按实际读取量限制，不能只信 Content-Length。
                activeConnection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val enforcedSize = expectedSize.takeIf { it > 0L } ?: declaredLength.coerceAtLeast(0L)
                        copyPatchPayload(input, output, enforcedSize, MAX_PATCH_SIZE)
                    }
                }
                check(target.length() > 0L) { "补丁内容为空" }
                break
            }
        } finally {
            connection?.let {
                runCatching { it.errorStream?.close() }
                it.disconnect()
            }
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "Hotfix"
        const val MAX_PATCH_SIZE = 32L * 1024 * 1024
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        // 多个管理器/Installer 实例也不能并发写同一个 .part 文件或相互覆盖失败恢复。
        val installationLock = patchArtifactLock
    }
}

/** The mode marker prevents a method-dispatch DEX from being silently accepted as a class overlay. */
internal fun validatePatchEngine(
    file: File,
    requestedMode: PatchActivationMode,
    installedDexFingerprintProvider: () -> String? = { null },
) {
    try {
        ZipFile(file).use { zip ->
            val entries = zip.entries().toList()
            val markerEntries = entries.filter { it.name == PATCH_ENGINE_MARKER }
            if (markerEntries.size > 1) throw IOException("补丁包包含重复的引擎标记")
            val markerEntry = markerEntries.firstOrNull()
            val marker = markerEntry?.let {
                zip.getInputStream(it).bufferedReader(Charsets.UTF_8).use { reader ->
                    reader.readLine()?.trim()?.lowercase()
                }
            }
            val baselineEntries = entries.filter { it.name == PATCH_BASELINE_MARKER }
            if (baselineEntries.size > 1) throw IOException("补丁包包含重复的基线指纹")
            val baselineFingerprint = baselineEntries.firstOrNull()?.let { entry ->
                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readLine()?.trim()?.lowercase() }
            }
            if (baselineFingerprint != null && !PATCH_SHA256_PATTERN.matches(baselineFingerprint)) {
                throw IOException("补丁基线 DEX 指纹无效")
            }
            val actualMode = when (marker) {
                null, "immediate" -> PatchActivationMode.IMMEDIATE
                "restart" -> PatchActivationMode.RESTART
                else -> throw IOException("补丁引擎标记无效：$marker")
            }
            if (actualMode != requestedMode) {
                throw IOException("补丁内容是 $actualMode 格式，服务端声明为 $requestedMode，拒绝安装")
            }
            if (requestedMode == PatchActivationMode.RESTART && baselineFingerprint == null) {
                throw IOException("重启补丁缺少基线 DEX 指纹，请重新生成补丁")
            }
            if (baselineFingerprint != null) {
                val installedFingerprint = installedDexFingerprintProvider()
                    ?: throw IOException("无法读取本机 DEX 基线，拒绝安装带基线约束的补丁")
                if (!baselineFingerprint.equals(installedFingerprint, ignoreCase = true)) {
                    throw IOException("补丁基线与本机安装包不匹配，拒绝安装")
                }
            }
            // Marked packages are produced by :patch:buildPatch. Validate their DEX container now,
            // while the candidate is still inactive, instead of discovering a truncated/corrupt DEX
            // only after promoting it at process startup. Unmarked immediate payloads remain compatible.
            if (marker != null || requestedMode == PatchActivationMode.RESTART) {
                validatePatchDexEntries(zip, entries)
            }
        }
    } catch (error: ZipException) {
        if (requestedMode == PatchActivationMode.RESTART) {
            throw IOException("重启模式补丁必须是带有引擎标记的 DEX 补丁包", error)
        }
        return // Legacy immediate payloads may be raw DEX or old unmarked ZIP files.
    }
}

private const val PATCH_ENGINE_MARKER = "META-INF/hotupdate-engine"
private const val PATCH_BASELINE_MARKER = "META-INF/hotupdate-base-dex-sha256"
private const val DEX_HEADER_SIZE = 0x70
private const val MAX_PATCH_DEX_SIZE = 32L * 1024 * 1024
private val DEX_ENTRY_PATTERN = Regex("classes(?:([2-9]|[1-9][0-9]+))?[.]dex")
private val SUPPORTED_DEX_VERSIONS = setOf("035", "037", "038", "039", "040")

private fun validatePatchDexEntries(zip: ZipFile, entries: List<java.util.zip.ZipEntry>) {
    val dexLikeEntries = entries.filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
    if (dexLikeEntries.any { !DEX_ENTRY_PATTERN.matches(it.name) }) {
        throw IOException("补丁包 DEX 条目命名无效")
    }
    val dexEntries = entries.filter { DEX_ENTRY_PATTERN.matches(it.name) }
    if (dexEntries.isEmpty()) throw IOException("补丁包不包含 classes.dex")
    if (dexEntries.map { it.name }.toSet().size != dexEntries.size) {
        throw IOException("补丁包包含重复的 DEX 条目")
    }
    val indexed = dexEntries.map { entry ->
        val match = DEX_ENTRY_PATTERN.matchEntire(entry.name)!!
        val suffix = match.groupValues[1]
        val index = when {
            suffix.isEmpty() -> 1
            else -> suffix.toIntOrNull() ?: throw IOException("补丁 DEX 条目编号无效：${entry.name}")
        }
        index to entry
    }.sortedBy { it.first }
    if (indexed.map { it.first } != (1..indexed.size).toList()) {
        throw IOException("补丁包 DEX 条目编号不连续")
    }
    var totalSize = 0L
    for ((_, entry) in indexed) {
        if (entry.size < DEX_HEADER_SIZE || entry.size > MAX_PATCH_DEX_SIZE - totalSize) {
            throw IOException("补丁 DEX 大小无效或超过允许上限：${entry.name}")
        }
        totalSize += entry.size
        zip.getInputStream(entry).use { input -> validateDexFile(input, entry.size, entry.name) }
    }
}

/** Validate DEX framing plus the format's SHA-1 signature and Adler-32 checksum in a stream. */
private fun validateDexFile(input: InputStream, entrySize: Long, entryName: String) {
    val header = ByteArray(DEX_HEADER_SIZE)
    var headerBytes = 0
    while (headerBytes < header.size) {
        val read = input.read(header, headerBytes, header.size - headerBytes)
        if (read < 0) throw IOException("补丁 DEX 头部不完整：$entryName")
        if (read == 0) continue
        headerBytes += read
    }
    val version = String(header, 4, 3, Charsets.US_ASCII)
    if (header[0] != 'd'.code.toByte() || header[1] != 'e'.code.toByte() ||
        header[2] != 'x'.code.toByte() || header[3] != '\n'.code.toByte() ||
        header[7] != 0.toByte() || version !in SUPPORTED_DEX_VERSIONS
    ) throw IOException("补丁 DEX magic/version 无效：$entryName")
    if (readDexUInt(header, 32) != entrySize || readDexUInt(header, 36) != DEX_HEADER_SIZE.toLong() ||
        readDexUInt(header, 40) != DEX_ENDIAN_CONSTANT
    ) throw IOException("补丁 DEX 文件头与实际大小不匹配：$entryName")
    if (readDexUInt(header, 96) <= 0L) throw IOException("补丁 DEX 不包含任何类定义：$entryName")

    val signature = MessageDigest.getInstance("SHA-1")
    signature.update(header, 32, header.size - 32)
    val checksum = Adler32().apply { update(header, 12, header.size - 12) }
    var totalRead = header.size.toLong()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        totalRead += read
        if (totalRead > entrySize || totalRead > MAX_PATCH_DEX_SIZE) {
            throw IOException("补丁 DEX 实际内容超过声明大小：$entryName")
        }
        signature.update(buffer, 0, read)
        checksum.update(buffer, 0, read)
    }
    if (totalRead != entrySize) throw IOException("补丁 DEX 实际内容与声明大小不符：$entryName")
    if (readDexUInt(header, 8) != checksum.value) throw IOException("补丁 DEX Adler-32 校验失败：$entryName")
    val actualSignature = signature.digest()
    if (!header.copyOfRange(12, 32).contentEquals(actualSignature)) {
        throw IOException("补丁 DEX SHA-1 签名校验失败：$entryName")
    }
}

private fun readDexUInt(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xff) or
        ((bytes[offset + 1].toLong() and 0xff) shl 8) or
        ((bytes[offset + 2].toLong() and 0xff) shl 16) or
        ((bytes[offset + 3].toLong() and 0xff) shl 24)

private const val DEX_ENDIAN_CONSTANT = 0x12345678L

/** Hash code-bearing DEX entries from the installed base and split APKs, independent of paths/order. */
internal fun installedDexFingerprint(context: Context): String {
    val applicationInfo = context.applicationInfo
    val apkFiles = buildList {
        applicationInfo.sourceDir?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
        applicationInfo.splitSourceDirs?.forEach { path -> if (path.isNotBlank()) add(File(path)) }
    }.distinctBy { it.canonicalPath }
    if (apkFiles.isEmpty() || apkFiles.any { !it.isFile }) throw IOException("无法定位完整的本机 APK 基线")
    return dexFingerprintOfApks(apkFiles)
}

/** Stable SHA-256 over every DEX in one or more APKs; split APK order and filesystem paths are ignored. */
internal fun dexFingerprintOfApks(apkFiles: List<File>): String {
    if (apkFiles.isEmpty()) throw IOException("没有可用于计算基线指纹的 APK")
    val perApkFingerprints = apkFiles.distinctBy { it.canonicalPath }.map { apk ->
        if (!apk.isFile) throw IOException("本机 APK 不存在：${apk.name}")
        ZipFile(apk).use { zip ->
            val entries = zip.entries().toList()
            val dexLikeEntries = entries.filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
            if (dexLikeEntries.any { !DEX_ENTRY_PATTERN.matches(it.name) }) {
                throw IOException("APK 中 DEX 条目命名无效：${apk.name}")
            }
            val dexEntries = dexLikeEntries.map { entry ->
                val match = DEX_ENTRY_PATTERN.matchEntire(entry.name)!!
                val suffix = match.groupValues[1]
                val index = when {
                    suffix.isEmpty() -> 1
                    else -> suffix.toIntOrNull() ?: throw IOException("APK 中 DEX 编号无效：${entry.name}")
                }
                index to entry
            }.sortedBy { it.first }
            if (dexEntries.isEmpty()) return@use null
            if (dexEntries.map { it.first } != (1..dexEntries.size).toList()) {
                throw IOException("APK 中 DEX 编号不连续：${apk.name}")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            for ((_, entry) in dexEntries) {
                val name = entry.name.toByteArray(Charsets.UTF_8)
                updateUInt(digest, name.size.toLong())
                digest.update(name)
                updateUInt(digest, entry.size)
                zip.getInputStream(entry).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) digest.update(buffer, 0, read)
                    }
                }
            }
            digest.digest()
        }
    }.filterNotNull()
    if (perApkFingerprints.isEmpty()) throw IOException("本机 APK 中没有 DEX")
    val combined = MessageDigest.getInstance("SHA-256")
    updateUInt(combined, perApkFingerprints.size.toLong())
    perApkFingerprints.map { digest -> digest.joinToString("") { "%02x".format(it) } }.sorted().forEach { fingerprint ->
        combined.update(fingerprint.toByteArray(Charsets.US_ASCII))
    }
    return combined.digest().joinToString("") { "%02x".format(it) }
}

private fun updateUInt(digest: MessageDigest, value: Long) {
    repeat(4) { index -> digest.update((value ushr (index * 8)).toByte()) }
}

enum class PatchInstallResult { SKIPPED, ACTIVATED, PENDING_RESTART }

/** Read a patch response with hard byte and optional server-declared length limits. */
internal fun copyPatchPayload(input: InputStream, output: OutputStream, expectedSize: Long, maxSize: Long): Long {
    if (expectedSize < 0L || maxSize <= 0L || expectedSize > maxSize) {
        throw IOException("补丁大小无效或超过允许上限")
    }
    var copied = 0L
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        if (read.toLong() > maxSize - copied) throw IOException("补丁超过允许大小")
        output.write(buffer, 0, read)
        copied += read
    }
    if (expectedSize > 0L && copied != expectedSize) throw IOException("补丁实际大小与声明不符")
    return copied
}

/** Resolve a redirect without permitting protocol downgrade or unbounded redirect chains. */
internal fun resolvePatchRedirect(current: URL, location: String?, redirectsFollowed: Int): URL {
    if (redirectsFollowed >= MAX_PATCH_REDIRECTS) throw IOException("补丁下载重定向次数过多")
    if (location.isNullOrBlank()) throw IOException("补丁下载重定向缺少目标地址")
    val next = try {
        URL(current, location)
    } catch (error: Exception) {
        throw IOException("补丁下载重定向地址无效", error)
    }
    if (!next.protocol.equals("https", ignoreCase = true) || next.host.isNullOrBlank() || next.userInfo != null) {
        throw IOException("补丁下载重定向必须保持 HTTPS")
    }
    return next
}

private const val MAX_PATCH_REDIRECTS = 5
