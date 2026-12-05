package io.autopatch.cli

import io.autopatch.core.ClassScanner
import io.autopatch.core.GateConfig
import io.autopatch.core.HotfixGate
import io.autopatch.core.PatchEngine
import io.autopatch.core.Verdict
import io.autopatch.core.diff
import io.autopatch.emit.EmitConfig
import io.autopatch.emit.PatchEmitter
import io.autopatch.emit.PatchTarget
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.io.File

/**
 * 一次补丁生成的输入。
 *
 * [baseDirs] / [headDirs] 是若干份编译产物目录（如 `androidApp` 与 `shared` 各自的
 * `build/tmp/kotlin-classes/release`）：base = 线上那个版本，head = 修好之后。
 * 必须把 shared 这类独立模块的目录一起传入 —— 漏掉的话其改动对 diff 不可见，
 * 补丁会放行「方法体半新半旧」的类（补丁类走新实现、经父加载器拿到的同模块
 * 旧类走旧实现），且无任何告警。
 */
data class CliRequest(
    val baseDirs: List<File>,
    val headDirs: List<File>,
    val outDir: File,
    val gateConfig: GateConfig,
    val emitConfig: EmitConfig,
    val engine: PatchEngine = PatchEngine.IMMEDIATE,
)

sealed interface CliResult {
    /** 判定必须整包，逐条原因。 */
    data class Rejected(val reasons: List<String>) : CliResult

    /** 生成成功。[patchableKeys] 是被写进补丁的方法键；[writtenFiles] 是产物路径。 */
    data class Generated(
        val patchableKeys: List<String>,
        val writtenFiles: List<File>,
        val warnings: List<String>,
        val engine: PatchEngine = PatchEngine.IMMEDIATE,
        val overlayClasses: List<String> = emptyList(),
    ) : CliResult
}

/**
 * 端到端：扫描 → diff → 闸门 → 按引擎生成方法分发补丁或整类 DEX 覆盖。
 *
 * 这一层不碰 d8/打包（那步交给宿主的 `:patch:buildPatch`），只产出 `.class`。
 */
object AutopatchCli {

    fun run(request: CliRequest): CliResult {
        val base = ClassScanner.scanDirs(request.baseDirs)
        val head = ClassScanner.scanDirs(request.headDirs)
        val d = diff(base, head)

        val verdict = HotfixGate.evaluate(d, request.gateConfig, request.engine)
        if (verdict is Verdict.Rejected) return CliResult.Rejected(verdict.reasons)
        verdict as Verdict.Eligible

        val outPath = request.outDir.canonicalFile.toPath()
        val inputPaths = (request.baseDirs + request.headDirs).map { it.canonicalFile.toPath() }
        require(inputPaths.none { input -> outPath.startsWith(input) || input.startsWith(outPath) }) {
            "补丁输出目录不能与 base/head 输入目录重叠：${request.outDir}"
        }
        request.outDir.mkdirs()
        cleanClassFiles(request.outDir)
        val written = ArrayList<File>()

        if (request.engine == PatchEngine.RESTART) {
            for (owner in verdict.overlayClasses.sorted()) {
                val source = findClassFile(owner, request.headDirs)
                val target = File(request.outDir, "$owner.class")
                target.parentFile.mkdirs()
                source.copyTo(target, overwrite = true)
                written += target
            }
            return CliResult.Generated(
                patchableKeys = emptyList(),
                writtenFiles = written,
                warnings = verdict.warnings,
                engine = PatchEngine.RESTART,
                overlayClasses = verdict.overlayClasses.sorted(),
            )
        }

        // 为每个可热修方法键，从 head 产物里取带指令的 MethodNode。
        val targets = verdict.patchableKeys.map { key -> toPatchTarget(key, request.headDirs) }

        val entryBytes = PatchEmitter(request.emitConfig).emit(targets)

        val entryPath = File(request.outDir, "${request.emitConfig.entryClassInternalName}.class")
        entryPath.parentFile.mkdirs()
        entryPath.writeBytes(entryBytes)
        written += entryPath

        // Refl 是自包含支撑类，必须随补丁 DEX 一起打包。
        val reflPath = File(request.outDir, "io/autopatch/runtime/Refl.class")
        reflPath.parentFile.mkdirs()
        reflPath.writeBytes(reflClassBytes())
        written += reflPath

        return CliResult.Generated(
            patchableKeys = verdict.patchableKeys,
            writtenFiles = written,
            warnings = verdict.warnings,
            engine = PatchEngine.IMMEDIATE,
        )
    }

    private fun findClassFile(owner: String, dirs: List<File>): File = dirs.asSequence()
        .map { File(it, "$owner.class") }
        .firstOrNull { it.isFile }
        ?: error("head 里找不到整类补丁：$owner.class（查找过的目录：${dirs.joinToString("、")}）")

    /** Prevent a previous engine's generated classes from leaking into this D8 input directory. */
    private fun cleanClassFiles(root: File) {
        if (root.exists()) require(root.isDirectory) { "补丁输出路径不是目录：$root" }
        else require(root.mkdirs()) { "无法创建补丁输出目录：$root" }
        root.walkBottomUp()
            .filter { it.isFile && it.extension == "class" }
            .forEach { file -> check(file.delete()) { "无法清理旧补丁 class：$file" } }
    }

    /** 键形如 `owner#name(desc)ret`，据此定位 head 里的类文件与方法。 */
    private fun toPatchTarget(key: String, headDirs: List<File>): PatchTarget {
        val hash = key.indexOf('#')
        require(hash > 0) { "非法方法键：$key" }
        val owner = key.substring(0, hash)
        val methodPart = key.substring(hash + 1)
        val paren = methodPart.indexOf('(')
        require(paren > 0) { "非法方法键（缺描述符）：$key" }
        val name = methodPart.substring(0, paren)
        val desc = methodPart.substring(paren)

        // scanDirs 已保证同一内部名只属于一个目录，命中第一个即唯一。
        val classFile = findClassFile(owner, headDirs)
        val node = ClassNode()
        ClassReader(classFile.readBytes()).accept(node, 0)
        val method: MethodNode = node.methods.single { it.name == name && it.desc == desc }
        return PatchTarget(key, owner, method)
    }

    private fun reflClassBytes(): ByteArray =
        AutopatchCli::class.java.getResourceAsStream("/io/autopatch/runtime/Refl.class")
            ?.readBytes()
            ?: error("classpath 里找不到 Refl.class —— 生成器构建产物异常")
}
