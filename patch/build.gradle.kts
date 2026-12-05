import java.util.Properties
import java.security.MessageDigest
import java.util.zip.ZipFile

// 热修复补丁模块。
//
// 这个模块**不打进 APK**，只在需要发补丁时单独编译成 patch.dex。
//
// 关键约定是所有对宿主的依赖都用 compileOnly：补丁 DEX 里绝不能包含宿主已有的类。
// 一旦包含了，那个类会从补丁的类加载器里加载，与宿主的同名类是两个不同的 Class 对象，
// 传参时直接 ClassCastException。
plugins {
    kotlin("jvm")
}

/**
 * 从 local.properties 或环境变量取 SDK 路径。补丁编译与 d8 都要用到。
 *
 * 独立仓库没有宿主的 local.properties，CI 或本地可改用 ANDROID_HOME / ANDROID_SDK_ROOT。
 */
val sdkDirectory: String by lazy {
    val local = rootProject.file("local.properties")
    val fromFile = if (local.isFile) {
        Properties().apply { local.inputStream().use { load(it) } }.getProperty("sdk.dir")
    } else {
        null
    }
    fromFile
        ?: System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("找不到 Android SDK：请在 local.properties 配置 sdk.dir，或设置 ANDROID_HOME")
}

/**
 * 宿主编译产物。补丁代码按类型引用宿主类时靠它解析。
 *
 * 本仓库自带的示例补丁只依赖 :hotupdate 的接口与 android.jar；接入自己的宿主时，
 * 用 `-PhostClasses="dir1;dir2"` 传入宿主 `build/tmp/kotlin-classes/release` 等目录。
 */
val hostClasses = (project.findProperty("hostClasses") as String?)
    ?.split(File.pathSeparator, ";")
    ?.filter { it.isNotBlank() }
    ?.map { rootProject.file(it) }
    .orEmpty()
// update/hotfix 两包在 :hotupdate 模块里，补丁引用其中的类型需要它的编译产物。
val hotupdateClasses = rootProject.file("hotupdate/build/tmp/kotlin-classes/release")

/** 与库使用同一个 SDK；可用 -Photupdate.compileSdk=... 一起覆盖。 */
val androidApi = providers.gradleProperty("hotupdate.compileSdk").getOrElse("37")
val androidJar: File by lazy {
    // 新 SDK 管理器以 android-37.0 命名整级平台，兼容既有 android-37 安装布局。
    listOf(androidApi, "$androidApi.0").distinct()
        .map { file("$sdkDirectory/platforms/android-$it/android.jar") }
        .firstOrNull { it.isFile }
        ?: error("找不到 Android $androidApi 的 android.jar，请安装对应 SDK Platform")
}

// 自动生成器输出的是 class 目录，必须直接交给 d8，不能再编译仓库里的示例入口。
val generatedPatchClasses = providers.gradleProperty("patchClasses")

/** One installed base APK plus any feature/configuration split APKs, separated by semicolons. */
val baselineApks = ((project.findProperty("baseApks") as String?)
    ?: (project.findProperty("baseApk") as String?))
    ?.split(';')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.map { rootProject.file(it) }
    .orEmpty()

private val patchDexPattern = Regex("classes(?:([2-9]|[1-9][0-9]+))?[.]dex")

private fun updateUInt(digest: MessageDigest, value: Long) {
    repeat(4) { index -> digest.update((value ushr (index * 8)).toByte()) }
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** Keep this byte-for-byte compatible with hotupdate.dexFingerprintOfApks. */
private fun dexFingerprintOfApks(apks: List<File>): String {
    require(apks.isNotEmpty()) { "缺少基线 APK：请传入 -PbaseApk=<线上基线 APK>，split APK 用 -PbaseApks=apk1;apk2" }
    val apkFingerprints = apks.distinctBy { it.canonicalPath }.map { apk ->
        require(apk.isFile) { "找不到基线 APK：${apk.absolutePath}" }
        ZipFile(apk).use { zip ->
            val entries = zip.entries().toList()
            val dexLike = entries.filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
            require(dexLike.all { patchDexPattern.matches(it.name) }) { "基线 APK 包含无效 DEX 条目：${apk.name}" }
            val dexEntries = dexLike.map { entry ->
                val suffix = patchDexPattern.matchEntire(entry.name)!!.groupValues[1]
                val index = if (suffix.isEmpty()) 1 else suffix.toIntOrNull()
                    ?: error("基线 APK DEX 编号无效：${entry.name}")
                index to entry
            }.sortedBy { it.first }
            if (dexEntries.isEmpty()) return@use null // Resource-only split APKs have no DEX.
            require(dexEntries.map { it.first } == (1..dexEntries.size).toList()) {
                "基线 APK DEX 编号不连续：${apk.name}"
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
    require(apkFingerprints.isNotEmpty()) { "基线 APK 集合中没有任何 DEX" }
    val combined = MessageDigest.getInstance("SHA-256")
    updateUInt(combined, apkFingerprints.size.toLong())
    apkFingerprints.map(::hex).sorted().forEach { combined.update(it.toByteArray(Charsets.US_ASCII)) }
    return hex(combined.digest())
}

// 补丁编译依赖 hotupdate 的 release 编译产物（PatchEntry / PatchDispatcher 等接口）。
tasks.named("compileKotlin") { dependsOn(":hotupdate:compileReleaseKotlin") }

dependencies {
    compileOnly(files(hostClasses, hotupdateClasses))
    compileOnly(files(provider { androidJar }))
    compileOnly(kotlin("stdlib"))
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

/**
 * 把编译好的补丁类打成 DEX，再压成一个 zip（沿用 .apk 后缀，服务端按文件下发）。
 *
 * 用 SDK 自带的 d8。不走 AGP 是因为这个模块刻意不是 Android 模块 ——
 * 它只产出一个 dex，不需要资源、清单、签名那一整套。
 *
 * 用法：./gradlew :patch:buildPatch -PpatchVersion=1
 */
val buildPatch by tasks.registering {
    group = "热修复"
    description = "编译补丁并打包成可下发的补丁包"
    if (generatedPatchClasses.isPresent) {
        dependsOn(":hotupdate:compileReleaseKotlin")
    } else {
        dependsOn(tasks.named("classes"))
    }

    doLast {
        val buildTools = file("$sdkDirectory/build-tools").listFiles()
            ?.filter { it.isDirectory }
            ?.maxByOrNull { it.name }
            ?: error("找不到 build-tools")
        val d8 = file("$buildTools/d8.bat").takeIf { it.exists() } ?: file("$buildTools/d8")
        check(d8.exists()) { "找不到 d8：$d8" }

        val classesDir = generatedPatchClasses.orNull?.let { rootProject.file(it) }
            ?: layout.buildDirectory.dir("classes/kotlin/main").get().asFile
        check(classesDir.isDirectory) { "找不到补丁 class 目录：$classesDir" }
        val classFiles = classesDir.walkTopDown().filter { it.extension == "class" }.toList()
        check(classFiles.isNotEmpty()) {
            "补丁目录里没有 class；先生成补丁，或编译示例 PatchEntryImpl"
        }

        val outputDir = layout.buildDirectory.dir("patch").get().asFile.apply { mkdirs() }
        check(classesDir.canonicalFile != outputDir.canonicalFile &&
            !classesDir.canonicalFile.toPath().startsWith(outputDir.canonicalFile.toPath())) {
            "补丁 class 输入不能放在会被清理的输出目录内"
        }
        outputDir.listFiles()?.filter { it.name.matches(Regex("classes[0-9]*[.]dex|patch-[0-9]+[.]apk")) }
            ?.forEach { check(it.delete()) { "无法清理旧补丁产物：$it" } }
        file("$outputDir/META-INF/hotupdate-base-dex-sha256").delete()

        // d8 需要 android.jar 做 library，否则引用 android.* 的类会报缺符号。
        // 宿主类作为 classpath 而不是输入：只是给 d8 解析引用用，不会进 dex。
        val arguments = buildList {
            add("--output"); add(outputDir.absolutePath)
            add("--min-api"); add("24")
            add("--lib"); add(androidJar.absolutePath)
            if (hotupdateClasses.exists()) { add("--classpath"); add(hotupdateClasses.absolutePath) }
            hostClasses.filter { it.exists() }.forEach { add("--classpath"); add(it.absolutePath) }
            addAll(classFiles.map { it.absolutePath })
        }
        providers.exec {
            commandLine(listOf(d8.absolutePath) + arguments)
        }.standardOutput.asText.get().takeIf { it.isNotBlank() }?.let { logger.lifecycle(it) }

        val dex = file("$outputDir/classes.dex")
        check(dex.exists()) { "d8 没有产出 classes.dex" }

        val patchVersion = (project.findProperty("patchVersion") as String?)?.toIntOrNull() ?: 1
        val patchEngine = (project.findProperty("patchEngine") as String?)?.lowercase() ?: "immediate"
        check(patchEngine == "immediate" || patchEngine == "restart") {
            "patchEngine 必须是 immediate 或 restart"
        }
        if (patchEngine == "restart") {
            check(generatedPatchClasses.isPresent) {
                "restart 模式必须显式传入 autopatch --engine restart 生成的 -PpatchClasses；不能用示例 PatchEntry"
            }
            check(classFiles.none { it.path.replace('\\', '/').contains("/PatchEntryImpl.class") ||
                it.path.replace('\\', '/').endsWith("/io/autopatch/runtime/Refl.class")
            }) { "restart 模式输入仍含即时分发器类，请重新生成整类覆盖产物" }
            check(baselineApks.isNotEmpty()) {
                "restart 模式必须绑定线上基线 APK：请传入 -PbaseApk=<线上基线 APK>，split APK 用 -PbaseApks=apk1;apk2"
            }
        }
        val baseDexFingerprint = baselineApks.takeIf { it.isNotEmpty() }?.let(::dexFingerprintOfApks)
        file("$outputDir/META-INF/hotupdate-engine").apply {
            parentFile.mkdirs()
            writeText(patchEngine + "\n", Charsets.UTF_8)
        }
        baseDexFingerprint?.let { fingerprint ->
            file("$outputDir/META-INF/hotupdate-base-dex-sha256").apply {
                parentFile.mkdirs()
                writeText(fingerprint + "\n", Charsets.UTF_8)
            }
        }
        val zip = file("$outputDir/patch-$patchVersion.apk")
        ant.withGroovyBuilder {
            "zip"("destfile" to zip.absolutePath, "compress" to true) {
                "fileset"("dir" to outputDir.absolutePath, "includes" to "classes*.dex")
                "zipfileset"("dir" to outputDir.absolutePath, "includes" to "META-INF/hotupdate-engine,META-INF/hotupdate-base-dex-sha256")
            }
        }
        logger.lifecycle("补丁已生成：${zip.absolutePath}（engine=$patchEngine，baseDex=${baseDexFingerprint ?: "未绑定"}，${zip.length()} 字节，${classFiles.size} 个 class）")
    }
}

/**
 * 列出当前 release APK 里所有可用的方法键。
 *
 * 直接从产物里读而不是从源码推：只有实际插过桩的方法才可能被补丁接管，
 * 从 DEX 里找是唯一不会说谎的口径。DEX 的字符串池是明文的，直接搜就行。
 *
 * 用法：./gradlew :patch:printMethodKeys -Pfilter=TencentMusicApi -Papk=/path/to/host-release.apk
 */
val printMethodKeys by tasks.registering {
    group = "热修复"
    description = "列出宿主 release APK 里所有可被补丁接管的方法键"

    doLast {
        val apkPath = (project.findProperty("apk") as String?)
            ?: "androidApp/build/outputs/apk/release/androidApp-release.apk"
        val apk = rootProject.file(apkPath)
        check(apk.exists()) { "找不到宿主 release APK：${apk.absolutePath}，用 -Papk=<路径> 指定" }

        val filter = project.findProperty("filter") as String?
        val keys = sortedSetOf<String>()
        // 插桩生成的键形如 com/taotao/music/data/Xxx#method(...)Lyyy;
        // DEX 的字符串以 NUL 结尾，必须用它收边 —— 相邻字符串之间没有空格，
        // 只有长度前缀和结束符，不收边会把下一个字符串一起吞进来。
        val nul = Char(0)
        val pattern = Regex(
            "com/taotao/music/(?:data|player|update)/(?:[A-Za-z0-9_$]+/)*[A-Za-z0-9_$]+" +
                "#[A-Za-z0-9_$<>]+[(][^)$nul]*[)][^$nul]{0,80}",
        )
        ZipFile(apk).use { zip ->
            for (entry in zip.entries().toList()) {
                if (!entry.name.matches(Regex("classes[0-9]*[.]dex"))) continue
                val text = zip.getInputStream(entry).readBytes().toString(Charsets.ISO_8859_1)
                for (match in pattern.findAll(text)) keys += match.value
            }
        }
        val shown = if (filter.isNullOrBlank()) keys.toList() else keys.filter { it.contains(filter, true) }
        logger.lifecycle("共 ${keys.size} 个可接管方法" + if (filter.isNullOrBlank()) "" else "，匹配「$filter」${shown.size} 个")
        shown.forEach { logger.lifecycle("  $it") }
    }
}
