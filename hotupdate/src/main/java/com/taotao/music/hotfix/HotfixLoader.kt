package com.taotao.music.hotfix

import android.content.Context
import android.os.Build
import android.util.Log
import com.taotao.music.update.PatchActivationMode
import dalvik.system.DexClassLoader
import java.io.File
import java.io.IOException
import java.lang.reflect.Array
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * 加载补丁并把分发器挂到目标类上。
 *
 * 即时模式用 `DexClassLoader` 起独立类加载器，不动宿主的 `dexElements`；补丁实现通过
 * [PatchDispatcher] 在插桩方法入口分发，因此可在当前进程生效。重启模式则在启动最早期
 * 将完整补丁 DEX 元素插到宿主 `PathClassLoader` 前面，替换目标类的整个定义。
 *
 * 在 `Application.attachBaseContext` 里调用：越早越好，晚于第一次业务调用就白打了。
 * 整个过程被 try 包住，任何异常都退回未打补丁的状态 —— 热修复失败只该让补丁失效，
 * 不能让应用起不来。
 */
object HotfixLoader {
    private const val TAG = "Hotfix"
    private val bindings = PatchBindings()

    /**
     * 插桩阶段在每个可热修类里注入的静态字段名。
     *
     * 用 `$$` 开头是为了不可能和业务代码里的字段撞名。Kotlin 的字符串模板会把 `$`
     * 当插值起始符，所以这里必须转义。
     */
    const val DISPATCHER_FIELD = "\$\$patchDispatcher"

    /**
     * 尝试加载已安装的补丁。
     *
     * @param installedVersionCode 宿主的 versionCode，与补丁登记的目标版本严格相等才加载。
     * @return 生效的补丁版本号；没有补丁或加载失败返回 0。
     */
    fun apply(context: Context, installedVersionCode: Long): Int {
        val store = HotfixStore(context)
        try {
            return applyStoredPatches(context, store, installedVersionCode)
        } finally {
            // Startup can follow a successful confirmation or rollback. Keep every artifact
            // still referenced by durable state, and collect only unreferenced patch APKs.
            runCatching { pruneInactivePatchArtifacts(context.filesDir) { store.protectedPatchArtifacts() } }
        }
    }

    private fun applyStoredPatches(context: Context, store: HotfixStore, installedVersionCode: Long): Int {
        val previousVersion = store.patchVersion()
        if (previousVersion > 0 && store.attempts() > 0) {
            val previousTarget = store.targetVersionCode()
            val pendingVersion = store.pendingPatchVersion()
            val recoveredVersion = rollbackAndLoadPrevious(
                context, store, previousVersion, previousTarget, installedVersionCode, "加载后启动失败",
            )
            // If a process died before confirming the old patch while a restart candidate was
            // staged, recover the old patch first and still try the candidate in this startup.
            // A failed state commit leaves the failed active version untouched; fail closed there.
            if (pendingVersion <= 0 ||
                (store.patchVersion() == previousVersion && store.targetVersionCode() == previousTarget)
            ) return recoveredVersion
        }

        // Restart-mode patches are promoted here, not when they are downloaded. The store
        // keeps the currently active patch as a durable fallback until the candidate is confirmed.
        try {
            store.activatePending()
        } catch (error: Throwable) {
            Log.e(TAG, "无法启用待重启补丁", error)
            store.note("待重启补丁状态读取失败：${error.message ?: error.javaClass.simpleName}")
        }
        val version = store.patchVersion()
        if (version == 0) return 0
        return loadActive(context, store, version, store.targetVersionCode(), installedVersionCode)
    }

    private fun loadActive(
        context: Context,
        store: HotfixStore,
        version: Int,
        targetVersionCode: Long,
        installedVersionCode: Long,
    ): Int {
        if (targetVersionCode != installedVersionCode) {
            return rollbackAndLoadPrevious(
                context, store, version, targetVersionCode, installedVersionCode,
                "补丁目标宿主版本已变更",
            )
        }
        val file = activePatchFile(context, version, targetVersionCode)
        if (!file.isFile || file.length() == 0L) {
            return rollbackAndLoadPrevious(context, store, version, targetVersionCode, installedVersionCode, "补丁文件缺失")
        }
        return try {
            val activationMode = store.activationMode()
            // A restart candidate may sit on disk while the host APK changes. Validate its
            // container and exact installed DEX baseline again immediately before injection.
            validatePatchEngine(file, activationMode) { installedDexFingerprint(context) }
            store.beginAttempt()
            if (activationMode == PatchActivationMode.RESTART) {
                prependPatchDex(context, file)
            } else {
                load(context, file)
            }
            Log.i(TAG, "补丁 $version 已生效")
            store.note(
                if (activationMode == PatchActivationMode.RESTART) {
                    "补丁 $version 的整类 DEX 已在进程启动时生效"
                } else {
                    "补丁 $version 启动时加载成功"
                },
            )
            version
        } catch (error: Throwable) {
            val reason = error.message ?: error.javaClass.simpleName
            Log.e(TAG, "补丁 $version 加载失败", error)
            rollbackAndLoadPrevious(context, store, version, targetVersionCode, installedVersionCode, reason)
        }
    }

    private fun rollbackAndLoadPrevious(
        context: Context,
        store: HotfixStore,
        failedVersion: Int,
        failedTarget: Long,
        installedVersionCode: Long,
        reason: String,
    ): Int {
        Log.w(TAG, "补丁 $failedVersion 启动失败，正在回滚：$reason")
        val previous = try {
            store.rollbackFailedAttempt(failedVersion, failedTarget, reason)
        } catch (error: Throwable) {
            Log.e(TAG, "无法持久化补丁回滚状态", error)
            store.note("补丁 $failedVersion 回滚状态无法持久化：${error.message ?: error.javaClass.simpleName}")
            return 0
        }
        activePatchFile(context, failedVersion, failedTarget).delete()
        store.note("补丁 $failedVersion 加载失败，已回滚到 ${previous.version.takeIf { it > 0 }?.let { "v$it" } ?: "无补丁"}：$reason")
        if (previous.version <= 0) return 0
        if (previous.attempts > 0) {
            return rollbackAndLoadPrevious(
                context, store, previous.version, previous.targetVersionCode, installedVersionCode,
                "回滚补丁尚未确认稳定",
            )
        }
        return loadActive(context, store, previous.version, previous.targetVersionCode, installedVersionCode)
    }

    /**
     * 加载一个刚下载好的补丁，立即生效，不必等重启。
     *
     * 这是 Robust 式分发相比替换 DEX 的主要好处。返回是否成功。
     */
    fun applyNow(context: Context, patchVersion: Int, targetVersionCode: Long = HotfixStore(context).targetVersionCode()): Boolean {
        val file = activePatchFile(context, patchVersion, targetVersionCode)
        return try {
            load(context, file)
            Log.i(TAG, "补丁 $patchVersion 已即时生效")
            true
        } catch (error: Throwable) {
            Log.e(TAG, "补丁 $patchVersion 即时加载失败", error)
            HotfixStore(context).disable(patchVersion, error.message ?: error.javaClass.simpleName)
            file.delete()
            false
        }
    }

    private fun load(context: Context, file: File) {
        // Android 14（API 34）起，动态加载的 dex 必须是**只读**的，否则构造类加载器时
        // 直接抛 SecurityException。安装时已经设过一次，这里再兜一次底：旧版本装下的
        // 补丁文件可能还是可写的，升级后第一次启动加载它会失败。
        //
        // 判断只读而不是无条件调用：setReadOnly 在已只读的文件上返回 true，但多一次
        // 系统调用没必要，而且失败时要能区分"本来就设不上"和"刚才没设成"。
        if (file.canWrite() && !file.setReadOnly()) {
            error("补丁文件无法设为只读，Android 14+ 拒绝加载可写的 dex")
        }
        // optimizedDirectory 传应用私有目录：Android 8 起这个参数被忽略，但传 null
        // 在部分低版本 ROM 上会落到 /data/dalvik-cache 取不到写权限。
        val optimized = File(context.filesDir, "hotfix/odex").apply { mkdirs() }
        val loader = DexClassLoader(file.absolutePath, optimized.absolutePath, null, context.classLoader)
        val entry = loader.loadClass(PatchEntry.ENTRY_CLASS)
            .getDeclaredConstructor()
            .newInstance() as PatchEntry
        val dispatcher = entry.dispatcher()

        val targets = entry.targets().distinct().map { target ->
            // 目标类用**宿主**的加载器取：要改的是宿主那份类的静态字段。
            val hostClass = context.classLoader.loadClass(target)
            val field = hostClass.getDeclaredField(DISPATCHER_FIELD)
            check(Modifier.isStatic(field.modifiers) && !Modifier.isFinal(field.modifiers)) {
                "目标类的补丁字段必须是可写静态字段：$target"
            }
            check(field.type == PatchDispatcher::class.java) { "目标类的补丁字段类型不匹配：$target" }
            field.isAccessible = true
            FieldSlot(field)
        }
        // 不允许忽略缺失或未插桩的目标：多类补丁少生效一个就可能破坏行为约定。
        // 验证和静态初始化全部成功后替换；失败则恢复之前每个目标的分发器。
        bindings.replace(targets, dispatcher)
    }

    /**
     * Install a Tinker-style full-class DEX overlay into the app PathClassLoader.
     *
     * This must run from Application.attachBaseContext before patched app classes are first
     * resolved. The patch's dex elements are prepended, so their full class definitions (including
     * new classes, fields, constructors, and methods) win over the base APK for this process.
     */
    private fun prependPatchDex(context: Context, file: File) {
        check(file.isFile && file.length() > 0L) { "整类补丁 DEX 文件缺失或为空" }
        if (file.canWrite() && !file.setReadOnly()) error("整类补丁无法设为只读")

        val classLoader = context.classLoader
        allowHiddenApiReflection()
        val pathList = findField(classLoader.javaClass, "pathList").get(classLoader)
            ?: error("应用 ClassLoader 没有 pathList")
        val elementsField = findField(pathList.javaClass, "dexElements")
        val originalElements = elementsField.get(pathList) ?: error("应用 DEX 元素列表为空")
        val optimizedDirectory = File(context.filesDir, "hotfix/odex").apply {
            check(isDirectory || mkdirs()) { "无法创建补丁优化目录" }
        }
        val suppressed = ArrayList<IOException>()
        val pathFiles = arrayListOf(file)
        val makeElements = findDexElementsFactory(pathList.javaClass, classLoader)
        val patchElements = try {
            makeElements.first.invoke(pathList, *makeElements.second(pathFiles, optimizedDirectory, suppressed))
        } catch (error: java.lang.reflect.InvocationTargetException) {
            throw error.targetException
        } ?: error("无法创建整类补丁 DEX 元素")
        check(suppressed.isEmpty()) { "补丁 DEX 加载失败：${suppressed.joinToString { it.message.orEmpty() }}" }
        check(Array.getLength(patchElements) > 0) { "整类补丁中没有可加载的 DEX" }

        // Build the replacement array completely before touching the live class loader.
        val combined = prependDexElements(originalElements, patchElements)
        elementsField.set(pathList, combined)
    }

    /** Tinker-style DexPathList injection touches non-SDK members on Android P and newer. */
    private fun allowHiddenApiReflection() {
        if (Build.VERSION.SDK_INT < 28) return
        val runtimeClass = Class.forName("dalvik.system.VMRuntime")
        val runtime = runtimeClass.getDeclaredMethod("getRuntime").apply { isAccessible = true }.invoke(null)
        val exemptions = runtimeClass.getDeclaredMethod("setHiddenApiExemptions", kotlin.Array<String>::class.java)
            .apply { isAccessible = true }
        try {
            exemptions.invoke(runtime, *arrayOf(arrayOf("L")))
        } catch (error: java.lang.reflect.InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun findDexElementsFactory(
        type: Class<*>,
        classLoader: ClassLoader,
    ): Pair<java.lang.reflect.Method, (List<File>, File, List<IOException>) -> kotlin.Array<Any?>> {
        val names = setOf("makeDexElements", "makePathElements")
        var current: Class<*>? = type
        while (current != null) {
            current.declaredMethods
                .filter { method ->
                    method.name in names && method.parameterTypes.size in 3..5 &&
                    method.parameterTypes[0].isAssignableFrom(ArrayList::class.java) &&
                    method.parameterTypes[1].isAssignableFrom(File::class.java) &&
                    method.parameterTypes[2].isAssignableFrom(ArrayList::class.java)
                }
                .sortedByDescending { it.parameterTypes.size }
                .firstOrNull { method ->
                    method.parameterTypes.drop(3).all { parameter ->
                        parameter.isAssignableFrom(classLoader.javaClass) ||
                            parameter == Boolean::class.javaPrimitiveType ||
                            parameter == Boolean::class.java
                    }
                }?.let { method ->
                    method.isAccessible = true
                    return method to { files, optimizedDirectory, suppressed ->
                        arrayOfNulls<Any>(method.parameterTypes.size).also { arguments ->
                            arguments.indices.forEach { index ->
                            when (index) {
                                    0 -> arguments[index] = files
                                    1 -> arguments[index] = optimizedDirectory
                                    2 -> arguments[index] = suppressed
                                    else -> arguments[index] = if (method.parameterTypes[index] == Boolean::class.javaPrimitiveType ||
                                    method.parameterTypes[index] == Boolean::class.java
                                    ) false else classLoader
                                }
                            }
                        }
                    }
                }
            current = current.superclass
        }
        error("当前 Android 版本的 DexPathList 不支持补丁 DEX 注入")
    }

    private fun findField(type: Class<*>, name: String): Field {
        var current: Class<*>? = type
        while (current != null) {
            runCatching { current.getDeclaredField(name) }.getOrNull()?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        error("找不到类加载器字段：${type.name}.$name")
    }

    internal data class FieldSlot(val field: Field) : PatchBindings.Slot {
        override fun read(): PatchDispatcher? = field.get(null) as PatchDispatcher?

        // 字段在插桩侧声明为 volatile，反射写入仍保有 volatile 的线程可见性。
        override fun write(dispatcher: PatchDispatcher?) = field.set(null, dispatcher)
    }

    /** Legacy patch path retained for patches installed by earlier runtime versions. */
    fun patchFile(context: Context, patchVersion: Int): File =
        File(context.filesDir, "hotfix/patch-$patchVersion.apk")

    /** New artifact path is scoped by the target host version, where patch numbers may repeat. */
    fun patchFile(context: Context, patchVersion: Int, targetVersionCode: Long): File =
        File(context.filesDir, "hotfix/patch-$targetVersionCode-v$patchVersion.apk")

    private fun activePatchFile(context: Context, patchVersion: Int, targetVersionCode: Long): File {
        val scoped = patchFile(context, patchVersion, targetVersionCode)
        return scoped.takeIf { it.isFile } ?: patchFile(context, patchVersion)
    }
}

/** Remove old scoped and legacy patch APKs without touching artifacts still referenced by state. */
internal fun pruneInactivePatchArtifacts(
    filesDir: File,
    protectedArtifacts: () -> Set<HotfixStore.PatchArtifact>,
): Int = synchronized(patchArtifactLock) {
    val directory = File(filesDir, "hotfix")
    val files = directory.listFiles() ?: return@synchronized 0
    // Read durable state only after acquiring the same lock used by publication; otherwise a
    // stale snapshot taken before waiting could delete a just-staged candidate.
    val retainedArtifacts = protectedArtifacts()
    val retainedNames = buildSet {
        retainedArtifacts.forEach { artifact ->
            add("patch-${artifact.targetVersionCode}-v${artifact.version}.apk")
            // Older runtime versions stored patch-$version.apk without host-version scoping.
            add("patch-${artifact.version}.apk")
        }
    }
    var removed = 0
    files.filter {
        it.isFile && PATCH_ARTIFACT_FILE.matches(it.name) &&
            (it.name.endsWith(".part") || it.name.removeSuffix(".part") !in retainedNames)
    }
        .forEach { if (it.delete()) removed++ }
    removed
}

/** Serializes patch publication with orphan cleanup so a freshly downloaded candidate is not removed. */
internal val patchArtifactLock = Any()

private val PATCH_ARTIFACT_FILE = Regex("patch-[0-9]+(?:-v[0-9]+)?[.]apk(?:[.]part)?")

/** Put all overlay elements before the base class path while preserving the runtime array type. */
internal fun prependDexElements(baseElements: Any, patchElements: Any): Any {
    require(baseElements.javaClass.isArray && patchElements.javaClass.isArray) { "DEX 元素必须是数组" }
    val baseCount = Array.getLength(baseElements)
    val patchCount = Array.getLength(patchElements)
    val componentType = baseElements.javaClass.componentType
    val merged = Array.newInstance(componentType, patchCount + baseCount)
    for (index in 0 until patchCount) {
        val element = Array.get(patchElements, index)
        require(componentType.isInstance(element)) { "补丁 DEX 元素类型与宿主不匹配" }
        Array.set(merged, index, element)
    }
    System.arraycopy(baseElements, 0, merged, patchCount, baseCount)
    return merged
}
