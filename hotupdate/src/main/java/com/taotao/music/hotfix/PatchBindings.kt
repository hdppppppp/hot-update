package com.taotao.music.hotfix

/** 管理本进程挂载过的分发器；一次替换成功后只保留新补丁声明的目标。 */
internal class PatchBindings {
    internal interface Slot {
        fun read(): PatchDispatcher?
        fun write(dispatcher: PatchDispatcher?)
    }

    // 记录首次挂载前的值，补丁撤销某个目标时恢复它，而不是让旧版本继续运行。
    private var originals = emptyMap<Slot, PatchDispatcher?>()

    @Synchronized
    fun replace(targets: List<Slot>, dispatcher: PatchDispatcher) {
        check(targets.isNotEmpty()) { "补丁没有声明任何目标类" }
        val newTargets = targets.toSet()
        val allTargets = originals.keys + newTargets

        // read 会触发宿主的静态初始化。必须先把所有目标初始化、读取完成，
        // 才能开始改字段；后面的类初始化失败不能留下前面已经生效的半个补丁。
        val previous = allTargets.associateWith { it.read() }
        val nextOriginals = newTargets.associateWith {
            if (originals.containsKey(it)) originals[it] else previous[it]
        }
        val changed = ArrayList<Slot>()
        try {
            for (target in allTargets) {
                val replacement = if (target in newTargets) dispatcher else originals[target]
                if (previous[target] === replacement) continue
                changed += target
                target.write(replacement)
            }
        } catch (error: Throwable) {
            for (target in changed.asReversed()) {
                try {
                    target.write(previous[target])
                } catch (rollbackError: Throwable) {
                    if (rollbackError !== error) error.addSuppressed(rollbackError)
                }
            }
            throw error
        }
        originals = nextOriginals
    }
}
