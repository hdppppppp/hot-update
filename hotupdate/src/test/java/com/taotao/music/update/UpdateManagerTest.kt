package com.taotao.music.update

import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class UpdateManagerTest {
    private val failures = mutableListOf<Throwable>()
    private lateinit var scope: CoroutineScope
    private lateinit var server: TestHttpServer
    private lateinit var host: TestHost
    private var response = """{"code":0,"data":{"update":{"available":false},"config":{}}}"""
    private var onRequest: () -> Unit = {}

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error -> failures += error })
        server = TestHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            onRequest()
            val bytes = response.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        host = TestHost("http://127.0.0.1:${server.address.port}")
    }

    @After fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
        server.stop(0)
    }

    @Test fun immediateScopeCanConstructAndPublishState() = runBlocking {
        val manager = manager()
        assertTrue("constructor failed: $failures", failures.isEmpty())
        assertEquals(manager.statusFlow.value, manager.status)
        manager.check(manual = true)
        assertEquals(UpdateStage.UP_TO_DATE, manager.statusFlow.value.stage)
        assertEquals(manager.statusFlow.value, manager.status)
        assertNotNull(manager.consumeManualResult())
        assertTrue(manager.events.replayCache.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test fun forcedGateStaysClosedWhileRechecking() = runBlocking {
        val manager = manager()
        response = """{"code":0,"data":{"update":{"available":true,"forced":true,"versionCode":99999,"versionName":"2.0","apkUrl":"https://example.com/app.apk","apkSize":10,"apkSha256":"abcd"},"config":{}}}"""
        manager.check()
        assertTrue(manager.statusFlow.value.blocking)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        onRequest = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val checking = launch(Dispatchers.Default) { manager.check() }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val during = withTimeout(5_000) { manager.statusFlow.first { it.stage == UpdateStage.CHECKING } }
            assertTrue(during.blocking)
            manager.dismiss()
            assertTrue(manager.statusFlow.value.blocking)
        } finally {
            release.countDown()
            checking.join()
        }
        assertTrue(manager.statusFlow.value.blocking)
    }

    @Test fun configSaveFailureRestoresStateAndReportsManualFailure() = runBlocking {
        val manager = manager()
        host.failSave = true
        manager.check(manual = true)
        assertEquals(UpdateStage.IDLE, manager.statusFlow.value.stage)
        assertEquals("检查更新失败，请稍后再试", manager.consumeManualResult())
    }

    @Test fun dismissalAndCheckCannotOverwriteEachOther() = runBlocking {
        val manager = manager()
        response = """{"code":0,"data":{"update":{"available":true,"versionCode":99999,"versionName":"2.0","apkUrl":"https://example.com/app.apk","apkSize":10,"apkSha256":"abcd"},"config":{}}}"""
        manager.check()
        assertEquals(UpdateStage.AVAILABLE, manager.statusFlow.value.stage)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        host.onDismiss = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val dismissing = launch(Dispatchers.Default) { manager.dismiss() }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            var requested = false
            onRequest = { requested = true }
            manager.check()
            assertFalse("check must skip while dismissal owns the operation lock", requested)
        } finally {
            release.countDown()
            dismissing.join()
        }
        assertEquals(UpdateStage.UP_TO_DATE, manager.statusFlow.value.stage)
    }

    private fun manager() = UpdateManager(RuntimeEnvironment.getApplication(), host, scope = scope)

    private class TestHost(override val endpoint: String) : UpdateHost {
        override val userAgent = "manager-test"
        var failSave = false
        var onDismiss: () -> Unit = {}
        override fun currentToken(): String? = null
        override fun deviceId() = "manager-test"
        override fun dismissedVersionCode() = 0L
        override fun commitDismissed(versionCode: Long) = onDismiss()
        override val config = object : UpdateConfigStore {
            override fun save(values: Map<String, String>, version: Long) { check(!failSave) }
            override fun text(key: String, default: String) = default
            override fun boolean(key: String, default: Boolean) = default
            override fun int(key: String, default: Int) = default
            override fun clear() = Unit
        }
    }
}
