package com.taotao.music.update

import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class UpdateDownloaderTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: TestHttpServer
    private lateinit var downloader: UpdateDownloader
    private val requests = AtomicInteger()
    private val ranges = Collections.synchronizedList(mutableListOf<String?>())
    private var handler: (TestHttpExchange) -> Unit = {}
    private val bytes = ByteArray(128 * 1024) { (it % 251).toByte() }

    @Before fun setUp() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = folder.root
        }
        downloader = UpdateDownloader(context, "downloader-test")
        server = TestHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            ranges.add(exchange.requestHeaders.getFirst("Range"))
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
        server.start()
    }

    @After fun tearDown() { server.stop(0) }

    @Test fun interruptedTransferKeepsPrefixAndResumesIt() {
        val release = release()
        handler = { exchange ->
            if (requests.get() == 1) interrupt(exchange, bytes)
            else respondWithRange(exchange, bytes)
        }
        assertThrows(IllegalStateException::class.java) { downloader.download(release) {} }
        val partialSize = part().length()
        assertTrue(partialSize in 1 until bytes.size.toLong())

        val apk = downloader.download(release) {}

        assertEquals(listOf(null, "bytes=$partialSize-"), ranges.toList())
        assertArrayEquals(bytes, apk.readBytes())
        assertFalse(partFiles().any())
    }

    @Test fun serverIgnoringRangeReplacesPartialInsteadOfAppending() {
        val release = release()
        handler = { exchange ->
            if (requests.get() == 1) interrupt(exchange, bytes) else respond(exchange, bytes)
        }
        assertThrows(IllegalStateException::class.java) { downloader.download(release) {} }

        assertArrayEquals(bytes, downloader.download(release) {}.readBytes())
        assertNotNull(ranges[1])
    }

    @Test fun wrongContentRangeIsRejectedAndDiscarded() {
        val release = release()
        handler = { exchange ->
            if (requests.get() == 1) interrupt(exchange, bytes)
            else {
                exchange.responseHeaders.set("Content-Range", "bytes 0-${bytes.lastIndex}/${bytes.size}")
                respond(exchange, bytes, 206)
            }
        }
        assertThrows(IllegalStateException::class.java) { downloader.download(release) {} }

        assertThrows(IllegalStateException::class.java) { downloader.download(release) {} }

        assertFalse(partFiles().any())
        assertNull(downloader.completedApk(release))
    }

    @Test fun completePartIsVerifiedAndPromotedAfter416() {
        val release = release(size = 0L)
        handler = { exchange ->
            if (requests.get() == 1) respond(exchange, bytes)
            else {
                exchange.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                exchange.sendResponseHeaders(416, -1)
            }
        }
        // 模拟字节已写完但尚未 rename 时进程退出留下的完整分片。
        assertThrows(IllegalStateException::class.java) {
            downloader.download(release) { if (it == 100) throw IOException("interrupted before commit") }
        }
        assertEquals(bytes.size.toLong(), part().length())

        val apk = downloader.download(release) {}

        assertEquals("bytes=${bytes.size}-", ranges[1])
        assertArrayEquals(bytes, apk.readBytes())
        assertEquals(apk, downloader.completedApk(release))
    }

    @Test fun completePartWithWrongDigestIsDiscardedAfter416() {
        val release = release()
        val corrupted = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        handler = { exchange ->
            if (requests.get() == 1) respond(exchange, corrupted)
            else {
                exchange.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                exchange.sendResponseHeaders(416, -1)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            downloader.download(release) { if (it == 100) throw IOException("interrupted before commit") }
        }

        assertThrows(IllegalStateException::class.java) { downloader.download(release) {} }
        assertFalse(partFiles().any())
        assertNull(downloader.completedApk(release))
    }

    @Test fun changedDigestForSameVersionDoesNotReuseCachedPackage() {
        val replacement = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        handler = { respond(it, if (requests.get() == 1) bytes else replacement) }
        downloader.download(release()) {}
        val changed = release().copy(apkSha256 = sha256(replacement))

        assertNull(downloader.completedApk(changed))
        assertArrayEquals(replacement, downloader.download(changed) {}.readBytes())
        assertEquals(listOf(null, null), ranges.toList())
    }

    @Test fun changedDigestForSameVersionDoesNotResumeOldPartial() {
        val replacement = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        handler = { exchange ->
            if (requests.get() == 1) interrupt(exchange, bytes) else respond(exchange, replacement)
        }
        assertThrows(IllegalStateException::class.java) { downloader.download(release()) {} }

        val changed = release().copy(apkSha256 = sha256(replacement))
        assertArrayEquals(replacement, downloader.download(changed) {}.readBytes())
        assertEquals(listOf(null, null), ranges.toList())
    }

    @Test fun corruptCachedPackageIsDetectedEvenWhenLengthIsUnchanged() {
        val release = release()
        handler = { respond(it, bytes) }
        val apk = downloader.download(release) {}
        apk.writeBytes(bytes.copyOf().also { it[0] = (it[0] + 1).toByte() })

        assertNull(downloader.completedApk(release))
        assertArrayEquals(bytes, downloader.download(release) {}.readBytes())
        assertEquals(2, requests.get())
    }

    @Test fun unknownSizePackageIsCachedAfterDigestValidation() {
        val release = release(size = 0L)
        handler = { respond(it, bytes) }

        val apk = downloader.download(release) {}

        assertEquals(apk, downloader.completedApk(release))
        assertEquals(apk, downloader.download(release) {})
        assertEquals(1, requests.get())
    }

    @Test fun releasesWithoutDigestUseUrlToSeparateChannels() {
        val first = release().copy(apkSha256 = "", apkUrl = "${baseUrl()}/apk?channel=one")
        val second = first.copy(apkUrl = "${baseUrl()}/apk?channel=two")
        handler = { respond(it, bytes) }
        downloader.download(first) {}

        assertNull(downloader.completedApk(second))
        downloader.download(second) {}
        assertEquals(2, requests.get())
    }

    private fun release(size: Long = bytes.size.toLong()) = UpdateRelease(
        versionCode = 72,
        versionName = "1.0.72",
        apkUrl = "${baseUrl()}/apk",
        apkSize = size,
        apkSha256 = sha256(bytes),
        releaseNote = "",
    )

    private fun baseUrl() = "http://127.0.0.1:${server.address.port}"
    private fun partFiles() = File(folder.root, "update").listFiles().orEmpty().filter { it.name.endsWith(".part") }
    private fun part() = partFiles().single()
    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it) }

    private fun interrupt(exchange: TestHttpExchange, value: ByteArray) {
        exchange.sendResponseHeaders(200, value.size.toLong())
        exchange.responseBody.write(value, 0, value.size / 2)
        exchange.responseBody.flush()
        // 声明全长但提前结束连接，模拟真实的传输中断。
        runCatching { exchange.responseBody.close() }
    }

    private fun respondWithRange(exchange: TestHttpExchange, value: ByteArray) {
        val offset = requireNotNull(exchange.requestHeaders.getFirst("Range")).removePrefix("bytes=").removeSuffix("-").toInt()
        exchange.responseHeaders.set("Content-Range", "bytes $offset-${value.lastIndex}/${value.size}")
        respond(exchange, value.copyOfRange(offset, value.size), 206)
    }

    private fun respond(exchange: TestHttpExchange, value: ByteArray, code: Int = 200) {
        exchange.sendResponseHeaders(code, value.size.toLong())
        exchange.responseBody.use { it.write(value) }
    }
}
