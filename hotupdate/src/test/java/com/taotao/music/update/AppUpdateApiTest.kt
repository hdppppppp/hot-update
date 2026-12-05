package com.taotao.music.update

import java.net.InetSocketAddress
import java.net.URLDecoder
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AppUpdateApiTest {
    private lateinit var server: TestHttpServer
    private lateinit var host: TestHost
    private var query: Map<String, String> = emptyMap()
    private var path = ""
    private var authorization: String? = null
    private var statusCode = 200
    private var body = """{"code":0,"data":{"update":{"available":false},"config":{"notice":"你好"},"configVersion":1}}"""

    @Before fun setUp() {
        server = TestHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            path = exchange.requestURI.path
            query = exchange.requestURI.rawQuery.split('&').associate { pair ->
                val (key, value) = pair.split('=', limit = 2)
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }
            authorization = exchange.requestHeaders.getFirst("Authorization")
            val response = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(statusCode, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
            exchange.close()
        }
        server.start()
        host = TestHost("  http://127.0.0.1:${server.address.port}///  ")
    }

    @After fun tearDown() { server.stop(0) }

    @Test fun queryValuesRoundTripAndTrailingBaseSlashesAreNormalized() {
        val channel = "beta+内部 & canary#1"
        val deviceId = "device+one&two=三#four%"

        val result = AppUpdateApi(host).bootstrap(71L, 35, deviceId, channel)

        assertEquals("/api/v1/app/bootstrap", path)
        assertEquals(channel, query["channel"])
        assertEquals(deviceId, query["deviceId"])
        assertEquals("71", query["versionCode"])
        assertEquals("35", query["sdk"])
        assertEquals("你好", result.config["notice"])
    }

    @Test fun tokenIsOptionalAndSentWithoutRefresh() {
        val api = AppUpdateApi(host)
        api.bootstrap(71L, 35, "d")
        assertNull(authorization)
        host.token = "expired-token"

        api.bootstrap(71L, 35, "d")

        assertEquals("Bearer expired-token", authorization)
        assertEquals(2, host.tokenReads)
    }

    @Test fun appIdSelectsApplicationAndPreservesTheBootstrapContract() {
        host.appId = "taotao.music_2-beta"
        host.token = "app-token"
        body = """{"code":0,"data":{"update":{"available":true,"versionCode":72,"versionName":"1.2","apkUrl":"https://updates.example.com/music.apk","forced":true,"minSupportedVersionCode":70},"patch":{"available":true,"targetVersionCode":71,"patchVersion":2,"url":"https://updates.example.com/music.dex","sha256":"ABCDEF","activationMode":"restart"},"config":{"notice":"你好"},"configVersion":3}}"""

        val result = AppUpdateApi(host).bootstrap(71L, 35, "设备+1", "beta & internal")

        assertEquals("/api/v1/apps/taotao.music_2-beta/bootstrap", path)
        assertEquals("71", query["versionCode"])
        assertEquals("35", query["sdk"])
        assertEquals("设备+1", query["deviceId"])
        assertEquals("beta & internal", query["channel"])
        assertEquals("Bearer app-token", authorization)
        assertEquals(72L, result.release?.versionCode)
        assertTrue(result.forced)
        assertEquals(70L, result.minSupportedVersionCode)
        assertEquals(71L, result.patch?.targetVersionCode)
        assertEquals(2, result.patch?.patchVersion)
        assertEquals(PatchActivationMode.RESTART, result.patch?.activationMode)
        assertEquals("abcdef", result.patch?.sha256)
        assertEquals("你好", result.config["notice"])
        assertEquals(3L, result.configVersion)
    }

    @Test fun olderServerPatchDescriptorsDefaultToImmediateActivation() {
        body = """{"code":0,"data":{"patch":{"available":true,"targetVersionCode":71,"patchVersion":1,"url":"https://updates.example.com/patch.apk","sha256":"${"a".repeat(64)}"}}}"""

        val result = AppUpdateApi(host).bootstrap(71L, 35, "d")

        assertEquals(PatchActivationMode.IMMEDIATE, result.patch?.activationMode)
    }

    @Test fun applicationIdsAcceptTheMinimumAndMaximumLength() {
        listOf("0", "a".repeat(64)).forEach { appId ->
            host.appId = appId

            AppUpdateApi(host).bootstrap(71L, 35, "d")

            assertEquals("/api/v1/apps/$appId/bootstrap", path)
        }
    }

    @Test fun invalidApplicationIdsAreRejectedBeforeAnyRequest() {
        listOf("", " ", " music", "music ", "Music", "../music", "a/b", "a%2fb", "a?b", "a#b", "-a", "_a", "应用", "a".repeat(65)).forEach { appId ->
            host.appId = appId

            assertThrows("appId=$appId", IllegalArgumentException::class.java) {
                AppUpdateApi(host).bootstrap(71L, 35, "d")
            }
        }

        assertEquals("", path)
        assertEquals(0, host.tokenReads)
    }

    @Test fun unknownApplicationDoesNotFallBackToTheLegacyApplication() {
        host.appId = "unknown-app"
        statusCode = 404

        val failure = assertThrows(IllegalStateException::class.java) {
            AppUpdateApi(host).bootstrap(71L, 35, "d")
        }

        assertEquals("检查更新失败：HTTP 404", failure.message)
        assertEquals("/api/v1/apps/unknown-app/bootstrap", path)
        assertEquals(1, host.tokenReads)
    }

    @Test fun missingSuccessCodeIsRejected() {
        body = """{"data":{"update":{"available":false}}}"""

        assertThrows(IllegalStateException::class.java) { AppUpdateApi(host).bootstrap(71L, 35, "d") }
    }

    @Test fun businessErrorIsRejected() {
        body = """{"code":4005,"message":"bad version"}"""

        val failure = assertThrows(IllegalStateException::class.java) { AppUpdateApi(host).bootstrap(71L, 35, "d") }
        assertEquals("bad version", failure.message)
    }

    private class TestHost(override val endpoint: String) : UpdateHost {
        override var appId: String? = null
        override val userAgent = "api-test"
        var token: String? = null
        var tokenReads = 0
        override fun currentToken(): String? { tokenReads++; return token }
        override fun deviceId() = "d"
        override fun dismissedVersionCode() = 0L
        override fun commitDismissed(versionCode: Long) = Unit
        override val config = object : UpdateConfigStore {
            override fun save(values: Map<String, String>, version: Long) = Unit
            override fun text(key: String, default: String) = default
            override fun boolean(key: String, default: Boolean) = default
            override fun int(key: String, default: Int) = default
            override fun clear() = Unit
        }
    }
}
