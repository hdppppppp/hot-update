package com.taotao.music.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 每个新补丁单独观察稳定期，旧启动版本的确认不会提前确认新补丁。 */
internal class PatchConfirmation(
    private val scope: CoroutineScope,
    initialVersion: Int,
    private val confirm: (Int) -> Unit,
) {
    private var activeVersion = initialVersion
    private var appStable = false
    private var pending: Job? = null

    @Synchronized
    fun activated(version: Int) {
        // 失败重查可能恢复同一个旧补丁；不要让高频提示不断重置其稳定期。
        if (activeVersion == version && pending?.isActive == true) return
        activeVersion = version
        pending?.cancel()
        pending = null
        if (appStable) schedule(version)
    }

    @Synchronized
    fun confirmAppStable(observedVersion: Int) {
        appStable = true
        if (observedVersion == activeVersion && observedVersion > 0) {
            pending?.cancel()
            pending = null
            confirm(observedVersion)
        } else if (activeVersion > 0 && pending?.isActive != true) {
            schedule(activeVersion)
        }
    }

    private fun schedule(version: Int) {
        pending = scope.launch {
            delay(5_000)
            synchronized(this@PatchConfirmation) {
                if (appStable && activeVersion == version) confirm(version)
            }
        }
    }
}
