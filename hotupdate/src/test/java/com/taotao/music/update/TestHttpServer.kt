package com.taotao.music.update

import java.io.BufferedReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** A loopback HTTP fixture using APIs available on Android's unit-test compilation classpath. */
internal class TestHttpServer private constructor(address: InetSocketAddress, backlog: Int) {
    private val socket = ServerSocket().apply { bind(address, backlog) }
    private val workers = CopyOnWriteArrayList<Thread>()
    private val clients = CopyOnWriteArrayList<Socket>()
    private val failure = AtomicReference<Throwable?>()
    private var handler: (TestHttpExchange) -> Unit = {}
    private lateinit var accepting: Thread
    val address: InetSocketAddress get() = socket.localSocketAddress as InetSocketAddress

    fun createContext(path: String, handler: (TestHttpExchange) -> Unit) {
        require(path == "/")
        this.handler = handler
    }

    fun start() {
        accepting = thread(name = "test-http-accept", isDaemon = true) {
            try {
                while (!socket.isClosed) {
                    val client = socket.accept()
                    clients += client
                    workers += thread(name = "test-http-request", isDaemon = true) {
                        client.use {
                            try {
                                handler(TestHttpExchange(client))
                            } catch (error: Throwable) {
                                if (!socket.isClosed) failure.compareAndSet(null, error)
                            } finally {
                                clients -= client
                            }
                        }
                    }
                }
            } catch (error: SocketException) {
                if (!socket.isClosed) failure.compareAndSet(null, error)
            }
        }
    }

    fun stop(delay: Int) {
        require(delay == 0)
        socket.close()
        clients.forEach { it.close() }
        if (::accepting.isInitialized) accepting.join(1_000)
        workers.forEach { it.join(1_000) }
        failure.get()?.let { throw AssertionError("HTTP fixture handler failed", it) }
    }

    companion object {
        fun create(address: InetSocketAddress, backlog: Int) = TestHttpServer(address, backlog)
    }
}

internal class TestHttpExchange(private val socket: Socket) {
    val requestHeaders = TestHttpHeaders()
    val responseHeaders = TestHttpHeaders()
    val requestURI: URI
    val responseBody: OutputStream = socket.getOutputStream()

    init {
        socket.soTimeout = 10_000
        val input: BufferedReader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val request = requireNotNull(input.readLine()) { "Missing HTTP request" }.split(' ', limit = 3)
        requestURI = URI(request[1])
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            require(separator > 0)
            requestHeaders.set(line.substring(0, separator), line.substring(separator + 1).trim())
        }
    }

    fun sendResponseHeaders(code: Int, length: Long) {
        responseHeaders.set("Content-Length", length.coerceAtLeast(0L).toString())
        responseHeaders.set("Connection", "close")
        val headers = buildString {
            append("HTTP/1.1 $code Test\r\n")
            responseHeaders.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        responseBody.write(headers.toByteArray(Charsets.ISO_8859_1))
        responseBody.flush()
    }

    fun close() { socket.close() }
}

internal class TestHttpHeaders {
    private val values = linkedMapOf<String, String>()
    fun set(name: String, value: String) { values[name.lowercase()] = value }
    fun getFirst(name: String): String? = values[name.lowercase()]
    fun forEach(action: (Map.Entry<String, String>) -> Unit) = values.entries.forEach(action)
}
