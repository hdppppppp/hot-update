package com.taotao.music.hotfix

import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class PatchBindingsTest {
    @Test
    fun separateReflectionLookupsIdentifyTheSameDispatcherSlot() {
        val first = HotfixLoader.FieldSlot(HostFixture::class.java.getDeclaredField("dispatcher"))
        val second = HotfixLoader.FieldSlot(HostFixture::class.java.getDeclaredField("dispatcher"))

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    @Test
    fun replacingPatchRestoresTargetsRemovedFromNewVersion() {
        val bindings = PatchBindings()
        val a = TestSlot()
        val b = TestSlot()
        val first = dispatcher()
        val second = dispatcher()

        bindings.replace(listOf(a), first)
        bindings.replace(listOf(b), second)

        assertNull(a.current)
        assertSame(second, b.current)
    }

    @Test
    fun failedTargetInitializationDoesNotChangeAnyExistingBinding() {
        val bindings = PatchBindings()
        val a = TestSlot()
        val b = TestSlot()
        val first = dispatcher()
        bindings.replace(listOf(a), first)
        b.readFailure = ExceptionInInitializerError("host initialization failed")

        assertFailure { bindings.replace(listOf(a, b), dispatcher()) }

        assertSame(first, a.current)
        assertNull(b.current)
    }

    @Test
    fun failedWriteRestoresOldPatchAndAllowsLaterRetry() {
        val bindings = PatchBindings()
        val a = TestSlot()
        val b = TestSlot()
        val first = dispatcher()
        val second = dispatcher()
        bindings.replace(listOf(a), first)
        b.failNextWrite = true

        assertFailure { bindings.replace(listOf(b), second) }

        assertSame(first, a.current)
        assertNull(b.current)

        bindings.replace(listOf(b), second)
        assertNull(a.current)
        assertSame(second, b.current)
    }

    @Test
    fun removingTargetRestoresItsOriginalDispatcher() {
        val original = dispatcher()
        val bindings = PatchBindings()
        val a = TestSlot(original)
        val b = TestSlot()
        bindings.replace(listOf(a), dispatcher())
        bindings.replace(listOf(b), dispatcher())

        assertSame(original, a.current)
    }

    private fun assertFailure(block: () -> Unit) {
        try {
            block()
            fail("Expected patch replacement to fail")
        } catch (_: IllegalStateException) {
        } catch (_: ExceptionInInitializerError) {
        }
    }

    private class TestSlot(var current: PatchDispatcher? = null) : PatchBindings.Slot {
        var failNextWrite = false
        var readFailure: Throwable? = null

        override fun read(): PatchDispatcher? {
            readFailure?.let { throw it }
            return current
        }

        override fun write(dispatcher: PatchDispatcher?) {
            if (failNextWrite) {
                failNextWrite = false
                // 模拟写入已经发生后才抛异常，也必须被补偿恢复。
                current = dispatcher
                error("write failed")
            }
            current = dispatcher
        }
    }

    private class HostFixture {
        companion object {
            @JvmField var dispatcher: PatchDispatcher? = null
        }
    }

    private fun dispatcher() = object : PatchDispatcher {
        override fun isSupport(methodKey: String) = false
        override fun dispatch(methodKey: String, receiver: Any?, args: Array<Any?>): Any? = null
    }
}
