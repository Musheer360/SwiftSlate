package com.musheer360.swiftslate.api

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class OpenAICompatibleClientTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val receivedPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        receivedPaths.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun fetchModels_withoutFallbackPaths_probesOnlyModelsOnce() = runBlocking {
        server.createContext("/") { exchange ->
            receivedPaths.add(exchange.requestURI.path)
            val body = """{"data":[{"id":"openai/gpt-oss-120b"}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        val client = OpenAICompatibleClient()
        val result = client.fetchModels("test-key", "$baseUrl/v1", includeFallbackPaths = false)

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals(listOf("openai/gpt-oss-120b"), result.getOrNull())
        assertEquals(listOf("/v1/models"), receivedPaths.toList())
    }
}
