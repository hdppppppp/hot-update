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
            exchange.sendResponseHeaders(200, response.size.toLong())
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
