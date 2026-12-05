package com.taotao.music.hotfix

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PatchArtifactCleanupTest {
    @Test
    fun cleanupRemovesOnlyUnreferencedPatchApksAndKeepsOdexFiles() {
        val root = createTempDirectory("hotfix-cleanup").toFile()
        try {
            val hotfix = File(root, "hotfix").apply { mkdirs() }
            val active = File(hotfix, "patch-71-v3.apk").apply { writeText("active") }
            val pending = File(hotfix, "patch-71-v4.apk").apply { writeText("pending") }
            val rollback = File(hotfix, "patch-71-v2.apk").apply { writeText("rollback") }
            val legacy = File(hotfix, "patch-3.apk").apply { writeText("legacy active") }
            val stale = File(hotfix, "patch-71-v1.apk").apply { writeText("stale") }
            val abandonedDownload = File(hotfix, "patch-71-v0.apk.part").apply { writeText("partial") }
            val unrelated = File(hotfix, "patch-not-an-artifact.apk").apply { writeText("keep") }
            val odex = File(hotfix, "odex").apply { mkdirs() }
            File(odex, "cache.dex").writeText("keep")

            val removed = pruneInactivePatchArtifacts(
                root,
                {
                    setOf(
                        HotfixStore.PatchArtifact(3, 71L),
                        HotfixStore.PatchArtifact(4, 71L),
                        HotfixStore.PatchArtifact(2, 71L),
                    )
                },
            )

            assertEquals(2, removed)
            assertTrue(active.exists())
            assertTrue(pending.exists())
            assertTrue(rollback.exists())
            assertTrue(legacy.exists())
            assertFalse(stale.exists())
            assertFalse(abandonedDownload.exists())
            assertTrue(unrelated.exists())
            assertTrue(File(odex, "cache.dex").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cleanupWithNoProtectedStateRemovesManagedArtifactsOnly() {
        val root = createTempDirectory("hotfix-cleanup-empty").toFile()
        try {
            val hotfix = File(root, "hotfix").apply { mkdirs() }
            val one = File(hotfix, "patch-71-v8.apk").apply { writeText("stale") }
            val two = File(hotfix, "patch-8.apk").apply { writeText("stale legacy") }
            val marker = File(hotfix, "README.txt").apply { writeText("keep") }

            assertEquals(2, pruneInactivePatchArtifacts(root) { emptySet() })

            assertFalse(one.exists())
            assertFalse(two.exists())
            assertTrue(marker.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cleanupReadsProtectedStateAfterWaitingForPublicationLock() {
        val root = createTempDirectory("hotfix-cleanup-race").toFile()
        try {
            val hotfix = File(root, "hotfix").apply { mkdirs() }
            val pending = File(hotfix, "patch-71-v2.apk").apply { writeText("candidate") }
            val context = RuntimeEnvironment.getApplication()
            context.getSharedPreferences("hotfix", 0).edit().clear().commit()
            val store = HotfixStore(context)
            store.install(1, 71L, pendingAttempt = false)
            val started = CountDownLatch(1)
            val result = IntArray(1)
            val cleanup = Thread {
                started.countDown()
                result[0] = pruneInactivePatchArtifacts(root) { store.protectedPatchArtifacts() }
            }

            synchronized(patchArtifactLock) {
                cleanup.start()
                assertTrue("cleanup thread did not start", started.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (cleanup.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
                assertEquals(Thread.State.BLOCKED, cleanup.state)
                store.stagePending(2, 71L, com.taotao.music.update.PatchActivationMode.RESTART)
            }
            cleanup.join(5_000)

            assertFalse("cleanup thread did not finish", cleanup.isAlive)
            assertEquals(0, result[0])
            assertTrue("newly staged candidate was removed", pending.exists())
        } finally {
            root.deleteRecursively()
        }
    }

}
