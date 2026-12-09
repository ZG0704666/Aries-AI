package com.ai.phoneagent.core.automation

import com.ai.phoneagent.core.config.AgentConfiguration
import com.ai.phoneagent.net.AutoGlmClient
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationTransportTest {
    @Test fun `HTTP 503 retry is controlled by the decision budget`() = runBlocking {
        val count = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (count.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } else {
                val output = """{"choices":[{"index":0,"message":{"role":"assistant","content":"ok"}}]}""".toByteArray()
                exchange.sendResponseHeaders(200, output.size.toLong())
                exchange.responseBody.use { it.write(output) }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/"
            val firstAttempt = runCatching {
                AutoGlmClient.requestAutomationAction("", url, "test", emptyList(), AgentConfiguration.DEFAULT)
            }
            val failure = firstAttempt.exceptionOrNull() as AutomationRequestFailure
            assertTrue(failure.retryable)
            assertEquals(0L, failure.retryAfterMs)
            assertEquals(1, count.get())
            assertEquals("ok", AutoGlmClient.requestAutomationAction("", url, "test", emptyList(), AgentConfiguration.DEFAULT))
            assertEquals(2, count.get())
        } finally {
            server.stop(0)
        }
    }
    @Test fun `cancelling in flight closes the transport`() = runBlocking {
        val receivedBody = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Int>()
        ServerSocket().use { server ->
            server.bind(InetSocketAddress("127.0.0.1", 0))
            server.soTimeout = 5_000
            val accept = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    var contentLength = 0
                    while (true) {
                        val line = input.readLine() ?: error("Missing HTTP headers")
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    repeat(contentLength) { check(input.read() >= 0) }
                    receivedBody.complete(Unit)
                    closed.complete(input.read())
                }
            }
            val request = launch {
                AutoGlmClient.requestAutomationAction("", "http://127.0.0.1:${server.localPort}", "test", emptyList(), AgentConfiguration.DEFAULT)
            }
            withTimeout(5_000) { receivedBody.await() }
            request.cancelAndJoin()
            assertEquals(-1, withTimeout(5_000) { closed.await() })
            accept.join()
        }
    }

    @Test fun `HTTP 429 preserves Retry-After and the next request reuses its connection`() = runBlocking {
        val requests = AtomicInteger()
        val reuse = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val limited = requests.incrementAndGet() == 1
            if (limited) exchange.responseHeaders.add("Retry-After", "2")
            val body = if (limited) "rate limited" else """{"choices":[{"index":0,"message":{"role":"assistant","content":"ok"}}]}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(if (limited) 429 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/"
            suspend fun request() = AutoGlmClient.requestAutomationAction("", url, "test", emptyList(), AgentConfiguration.DEFAULT) { pooled, bytes ->
                check(bytes > 0)
                reuse += requireNotNull(pooled)
            }
            val failure = runCatching { request() }.exceptionOrNull() as AutomationRequestFailure
            assertEquals(2_000L, failure.retryAfterMs)
            assertTrue(failure.retryable)
            assertEquals("ok", request())
            assertEquals(listOf(false, true), reuse.toList())
        } finally {
            server.stop(0)
        }
    }

}
