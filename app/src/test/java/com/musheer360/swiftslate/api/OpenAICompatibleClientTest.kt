package com.musheer360.swiftslate.api

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.musheer360.swiftslate.R
import com.musheer360.swiftslate.manager.KeyCipher
import com.musheer360.swiftslate.manager.KeyManager
import com.musheer360.swiftslate.model.PrefKeys
import com.musheer360.swiftslate.model.ProviderType
import com.musheer360.swiftslate.service.CommandOutcome
import com.musheer360.swiftslate.service.runTextCommand
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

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

    @Test
    fun generate_withBlankApiKey_omitsAuthorizationHeader() = runBlocking {
        val authHeader = AtomicReference<String?>("SENTINEL")
        server.createContext("/") { exchange ->
            authHeader.set(exchange.requestHeaders.getFirst("Authorization"))
            val body = """{"choices":[{"message":{"content":"Fixed text"}}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        val client = OpenAICompatibleClient()
        val result = client.generate(
            prompt = "Fix grammar",
            text = "fxd txt",
            apiKey = "",
            model = "local-model",
            temperature = 0.5,
            endpoint = "$baseUrl/v1"
        )

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals("Fixed text", result.getOrNull()?.text)
        assertNull("Authorization header must be omitted for blank apiKey", authHeader.get())
    }

    @Test
    fun runTextCommand_keylessLocalCustomSucceeds_andPublicCustomStillRequiresKey() = runBlocking {
        server.createContext("/") { exchange ->
            val body = """{"choices":[{"message":{"content":"Local response"}}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        app.getSharedPreferences("secure_keys_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        settings.edit()
            .clear()
            .putString(PrefKeys.PROVIDER_TYPE, ProviderType.CUSTOM)
            .putString(PrefKeys.CUSTOM_ENDPOINT, "$baseUrl/v1")
            .putString(PrefKeys.CUSTOM_MODEL, "local-model")
            .commit()

        val unavailableCipher = object : KeyCipher {
            override val available: Boolean = false
            override fun encrypt(plainText: String): String = error("unused")
            override fun decrypt(encrypted: String): String? = null
        }
        val keyManager = KeyManager(app, unavailableCipher)
        val localOutcome = runTextCommand(
            context = app,
            keyManager = keyManager,
            geminiClient = GeminiClient(),
            openAIClient = OpenAICompatibleClient(),
            prompt = "Rewrite",
            text = "hello"
        )
        assertEquals(CommandOutcome.Success("Local response"), localOutcome)

        settings.edit().putString(PrefKeys.CUSTOM_ENDPOINT, "https://api.openai.com/v1").commit()
        @Suppress("DEPRECATION")
        val fakeResources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getText(id: Int): CharSequence = when (id) {
                R.string.toast_no_keys -> "No API keys configured"
                else -> super.getText(id)
            }
        }
        val testContext = object : ContextWrapper(app) {
            override fun getResources(): Resources = fakeResources
        }
        val availableCipher = object : KeyCipher {
            override val available: Boolean = true
            override fun encrypt(plainText: String): String = error("unused")
            override fun decrypt(encrypted: String): String? = null
        }
        val publicOutcome = runTextCommand(
            context = testContext,
            keyManager = KeyManager(app, availableCipher),
            geminiClient = GeminiClient(),
            openAIClient = OpenAICompatibleClient(),
            prompt = "Rewrite",
            text = "hello"
        )
        assertEquals(CommandOutcome.Failure("No API keys configured"), publicOutcome)
    }

    @Test
    fun generate_retriesWithoutTemperature_whenModelRejectsTemperature() = runBlocking {
        val requestBodies = CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            requestBodies.add(reqBody)
            if (requestBodies.size == 1) {
                val err = """{"error":{"message":"Unsupported value: 'temperature' does not support 0.5 with this model. Only the default (1) value is supported.","type":"invalid_request_error","param":"temperature"}}"""
                    .toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
            } else {
                val ok = """{"choices":[{"message":{"content":"Retried without temperature"}}]}"""
                    .toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }
            }
        }

        val client = OpenAICompatibleClient()
        val result = client.generate(
            prompt = "Fix grammar",
            text = "helo",
            apiKey = "sk-test",
            model = "gpt-6-luna",
            temperature = 0.5,
            endpoint = "$baseUrl/v1"
        )

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals("Retried without temperature", result.getOrNull()?.text)
        assertEquals(2, requestBodies.size)
        assertTrue("first request should include temperature", requestBodies[0].contains("\"temperature\""))
        assertFalse("retry must omit temperature", requestBodies[1].contains("\"temperature\""))
    }
}
