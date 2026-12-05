package com.taotao.music.hotfix

import android.content.SharedPreferences
import com.taotao.music.update.PatchActivationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class HotfixStoreTest {
    @Test
    fun installationPersistsPendingAttemptBeforeReturning() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)

        store.install(2, 71L, pendingAttempt = true)

        assertEquals(2, preferences.disk["patch_version"])
        assertEquals(1, preferences.disk["load_attempts"])
    }

    @Test
    fun failedInstallationCommitThrowsAndRestoresPreviousPatch() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = false)
        preferences.failNextCommit = true

        assertWriteRejected { store.install(2, 71L, pendingAttempt = true) }

        assertEquals(1, store.patchVersion())
        assertEquals(0, store.attempts())
        assertEquals(1, preferences.disk["patch_version"])
    }

    @Test
    fun failedAttemptCommitDoesNotPermitLoading() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = false)
        preferences.failNextCommit = true

        assertWriteRejected { store.beginAttempt() }

        assertEquals(0, store.attempts())
        assertEquals(0, preferences.disk["load_attempts"])
    }

    @Test
    fun oldConfirmationCannotConfirmNewPatchAcrossStoreInstances() {
        val preferences = MemoryPreferences()
        val installer = HotfixStore(preferences)
        val confirmer = HotfixStore(preferences)
        installer.install(1, 71L, pendingAttempt = true)
        confirmer.confirm(1)
        installer.install(2, 71L, pendingAttempt = true)

        confirmer.confirm(1)
        assertEquals(1, installer.attempts())

        confirmer.confirm(2)
        assertEquals(0, installer.attempts())
    }

    @Test
    fun failedReplacementRestoresConfirmedOldPatchAndRetainsNewFailureBlacklist() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = true)
        store.confirm(1)
        val previous = store.stageReplacement(2, 71L)
        store.disable(2, "invalid patch")

        store.restoreAfterFailedReplacement(previous, 2, 71L)

        assertEquals(1, store.patchVersion())
        assertEquals(71L, store.targetVersionCode())
        assertEquals(0, store.attempts())
        assertEquals(2, store.failedPatchVersion(71L))
        assertEquals("invalid patch", store.failureReason())
        assertEquals(1, preferences.disk["patch_version"])
        assertEquals(2, preferences.disk["failed_version"])
    }

    @Test
    fun failedFirstPatchPersistsFailureWithoutCreatingAnInstalledPatch() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        val previous = store.stageReplacement(1, 71L)
        store.disable(1, "invalid patch")

        store.restoreAfterFailedReplacement(previous, 1, 71L)

        assertEquals(0, store.patchVersion())
        assertEquals(0, store.attempts())
        assertEquals(1, store.failedPatchVersion(71L))
        assertEquals(0, preferences.disk["patch_version"])
        assertEquals(1, preferences.disk["failed_version"])
    }

    @Test
    fun staleFailureRecoveryCannotOverwriteANewerInstallation() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = false)
        val previous = store.stageReplacement(2, 71L)
        store.disable(2, "invalid patch")
        store.install(3, 71L, pendingAttempt = true)

        assertWriteRejected { store.restoreAfterFailedReplacement(previous, 2, 71L) }

        assertEquals(3, store.patchVersion())
        assertEquals(1, store.attempts())
    }

    @Test
    fun restartCandidateIsStagedThenPromotedAndFailedCandidateIsNotRequeued() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = false)
        store.stagePending(2, 71L, PatchActivationMode.RESTART)

        assertEquals(1, store.patchVersion())
        assertEquals(2, store.pendingPatchVersion())

        val candidate = store.activatePending()
        assertEquals(2, candidate?.version)
        assertEquals(2, store.patchVersion())
        assertEquals(0, store.pendingPatchVersion())
        store.beginAttempt()

        val fallback = store.rollbackFailedAttempt(2, 71L, "cold-start failure")

        assertEquals(1, fallback.version)
        assertEquals(1, store.patchVersion())
        assertEquals(0, store.pendingPatchVersion())
        assertEquals(2, store.failedPatchVersion(71L))
        assertEquals(null, store.activatePending())
    }

    @Test
    fun protectedArtifactsIncludeActivePendingAndBothRollbackReferences() {
        val store = HotfixStore(MemoryPreferences())
        store.install(1, 71L, pendingAttempt = false)
        store.stagePending(2, 71L, PatchActivationMode.RESTART)
        store.stageReplacement(3, 71L)
        store.stagePending(4, 71L, PatchActivationMode.RESTART)

        assertEquals(
            setOf(
                HotfixStore.PatchArtifact(1, 71L),
                HotfixStore.PatchArtifact(2, 71L),
                HotfixStore.PatchArtifact(3, 71L),
                HotfixStore.PatchArtifact(4, 71L),
            ),
            store.protectedPatchArtifacts(),
        )
    }

    @Test
    fun failedPendingCandidateCommitKeepsTheCurrentActivePatch() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(1, 71L, pendingAttempt = false)
        preferences.failNextCommit = true

        assertWriteRejected {
            store.stagePending(2, 71L, PatchActivationMode.RESTART)
        }

        assertEquals(1, store.patchVersion())
        assertEquals(0, store.pendingPatchVersion())
        assertEquals(1, preferences.disk["patch_version"])
    }

    @Test
    fun forgettingFailurePreservesInstalledPatchState() {
        val preferences = MemoryPreferences()
        val store = HotfixStore(preferences)
        store.install(3, 71L, pendingAttempt = false)
        preferences.edit()
            .putInt("failed_version", 2)
            .putLong("failed_target_version_code", 71L)
            .putString("failure_reason", "bad patch")
            .apply()

        store.forgetFailure()

        assertEquals(3, store.patchVersion())
        assertEquals(71L, store.targetVersionCode())
        assertEquals(0, store.failedPatchVersion(71L))
        assertEquals(null, store.failureReason())
    }

    private fun assertWriteRejected(block: () -> Unit) {
        try {
            block()
            fail("A failed disk write must reject patch execution")
        } catch (_: IllegalStateException) {
        }
    }

    /** apply 更新内存但不模拟刷盘，commit(false) 也先更新内存，与 Android 契约一致。 */
    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        val disk = mutableMapOf<String, Any?>()
        var failNextCommit = false

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? MutableSet<String> ?: defValues)
        override fun getInt(key: String?, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun contains(key: String?) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = Editor()

        private inner class Editor : SharedPreferences.Editor {
            private val updates = mutableMapOf<String, Any?>()
            private var clear = false

            override fun putString(key: String, value: String?) = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { updates[key] = values?.toMutableSet() }
            override fun putInt(key: String, value: Int) = apply { updates[key] = value }
            override fun putLong(key: String, value: Long) = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
            override fun remove(key: String) = apply { updates[key] = null }
            override fun clear() = apply { clear = true }
            override fun apply() {
                if (clear) values.clear()
                for ((key, value) in updates) {
                    if (value == null) values.remove(key) else values[key] = value
                }
            }

            override fun commit(): Boolean {
                apply()
                if (failNextCommit) {
                    failNextCommit = false
                    return false
                }
                disk.clear()
                disk.putAll(values)
                return true
            }
        }
    }
}
