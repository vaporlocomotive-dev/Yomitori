package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.isAllowedShareStreamUri
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AidokuHostBoundarySecurityTest {

    @Test
    fun `wasm guest pointer arithmetic guards 64-bit overflow negative offsets and error underflow`() {
        AidokuWasmRuntime.safeGuestOffset(0, 8) shouldBe 8
        AidokuWasmRuntime.safeGuestOffset(Int.MAX_VALUE - 8, 8) shouldBe Int.MAX_VALUE
        AidokuWasmRuntime.safeGuestOffset(Int.MAX_VALUE - 4, 8).shouldBeNull()
        AidokuWasmRuntime.safeGuestOffset(Int.MAX_VALUE, 1).shouldBeNull()
        AidokuWasmRuntime.safeGuestOffset(-1, 4).shouldBeNull()
        AidokuWasmRuntime.safeGuestOffset(4, -1).shouldBeNull()

        val onePage = 65_536L
        AidokuWasmRuntime.isMemoryRangeValid(0, 16, onePage) shouldBe true
        AidokuWasmRuntime.isMemoryRangeValid(65_520, 16, onePage) shouldBe true
        AidokuWasmRuntime.isMemoryRangeValid(65_521, 16, onePage) shouldBe false
        AidokuWasmRuntime.isMemoryRangeValid(Int.MAX_VALUE - 4, 16, Long.MAX_VALUE) shouldBe false
        AidokuWasmRuntime.isMemoryRangeValid(-1, 4, onePage) shouldBe false
        AidokuWasmRuntime.isMemoryRangeValid(0, -1, onePage) shouldBe false
        AidokuWasmRuntime.isMemoryRangeValid(
            ptr = 0,
            len = AidokuWasmRuntime.MAX_SHORT_STRING_SLICE + 1,
            totalMemoryBytes = 1024L * 1024L,
            maxLen = AidokuWasmRuntime.MAX_SHORT_STRING_SLICE,
        ) shouldBe false
        AidokuWasmRuntime.isMemoryRangeValid(
            ptr = 65_537,
            len = 0,
            totalMemoryBytes = onePage,
        ) shouldBe false

        AidokuWasmRuntime.safeErrorMessageLength(Int.MIN_VALUE) shouldBe 0
        AidokuWasmRuntime.safeErrorMessageLength(11) shouldBe 0
        AidokuWasmRuntime.safeErrorMessageLength(12) shouldBe 0
        AidokuWasmRuntime.safeErrorMessageLength(20) shouldBe 8
        AidokuWasmRuntime.safeErrorMessageLength(Int.MAX_VALUE) shouldBe AidokuWasmRuntime.MAX_ERROR_MESSAGE_BYTES
    }

    @Test
    fun `source isolated cookie jar separates cookies across sources and enforces capacity`() {
        val jarA = SourceIsolatedCookieJar(maxCookies = 2)
        val jarB = SourceIsolatedCookieJar(maxCookies = 2)
        val url = "https://source.example/path".toHttpUrl()
        val cookie1 = Cookie.parse(url, "sid=secret-a; Path=/; HttpOnly")!!
        val cookie2 = Cookie.parse(url, "tok=v2; Path=/")!!
        val cookie3 = Cookie.parse(url, "tok3=v3; Path=/")!!

        jarA.saveFromResponse(url, listOf(cookie1))
        jarA.loadForRequest(url).map { it.name } shouldBe listOf("sid")
        jarB.loadForRequest(url).shouldBeEmpty()

        jarA.saveFromResponse(url, listOf(cookie2, cookie3))
        jarA.loadForRequest(url) shouldHaveSize 2
        jarA.loadForRequest(url).map { it.name } shouldBe listOf("tok", "tok3")

        jarA.clear()
        jarA.loadForRequest(url).shouldBeEmpty()
    }

    @Test
    fun `host store rejects forbidden headers control chars dangerous methods and strips cross-origin auth`() {
        AidokuHostStore.isAllowedWasmHeader("Referer", "https://example.test/") shouldBe true
        AidokuHostStore.isAllowedWasmHeader("Host", "evil.example") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("Content-Length", "10") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("Transfer-Encoding", "chunked") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("Proxy-Authorization", "Basic abc") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("X-Test", "val\r\nInjected: 1") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("X-Test", "val\u0000nul") shouldBe false
        AidokuHostStore.isAllowedWasmHeader("Bad Name", "val") shouldBe false

        val defaults = AidokuDefaultsStore(
            backend = InMemoryAidokuDefaultsBackend(),
            manifest = AixSourceJson(info = AixSourceInfo(id = "test.src", name = "Test")),
            settings = emptyList(),
        )
        val client = OkHttpClient.Builder().build()
        try {
            val store = AidokuHostStore(
                httpClient = client,
                defaultUserAgent = { "TestUA/1.0" },
                defaults = defaults,
                canvasBackend = JvmAidokuCanvasBackend(),
            )
            // CONNECT (7) and TRACE (8) are rejected
            val connectReq = AidokuStoreItem.HttpRequestItem(method = 7, url = "http://127.0.0.1:1/")
            store.executeHttpRequest(connectReq) shouldBe AidokuHostStore.NET_ERR_INVALID_METHOD
            val traceReq = AidokuStoreItem.HttpRequestItem(method = 8, url = "http://127.0.0.1:1/")
            store.executeHttpRequest(traceReq) shouldBe AidokuHostStore.NET_ERR_INVALID_METHOD

            // Cross-origin redirect (different port = different origin) must strip Authorization, Cookie, X-Api-Key
            val capturedHeaders = AtomicReference<String>("")
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { target ->
                val targetThread = thread(isDaemon = true) {
                    runCatching {
                        target.soTimeout = 5_000
                        target.accept().use { sock ->
                            val reader = sock.getInputStream().bufferedReader()
                            val headerLines = StringBuilder()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                headerLines.append(line).append('\n')
                            }
                            capturedHeaders.set(headerLines.toString())
                            val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                        }
                    }
                }
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { origin ->
                    val originThread = thread(isDaemon = true) {
                        runCatching {
                            origin.soTimeout = 5_000
                            origin.accept().use { sock ->
                                val reader = sock.getInputStream().bufferedReader()
                                while (!reader.readLine().isNullOrEmpty()) { }
                                val loc = "http://127.0.0.1:${target.localPort}/final"
                                val resp = "HTTP/1.1 302 Found\r\n" +
                                    "Location: $loc\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                                sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                                sock.getOutputStream().flush()
                            }
                        }
                    }
                    val req = AidokuStoreItem.HttpRequestItem(
                        method = 0,
                        url = "http://127.0.0.1:${origin.localPort}/start",
                        headers = linkedMapOf(
                            "Authorization" to "Bearer top-secret",
                            "Cookie" to "session=secret-cookie",
                            "X-Api-Key" to "secret-api-key",
                            "X-Benign" to "kept",
                        ),
                    )
                    store.executeHttpRequest(req) shouldBe 0
                    originThread.join(5_000)
                }
                targetThread.join(5_000)
            }
            val forwarded = capturedHeaders.get()
            forwarded.contains("top-secret", ignoreCase = true) shouldBe false
            forwarded.contains("secret-cookie", ignoreCase = true) shouldBe false
            forwarded.contains("secret-api-key", ignoreCase = true) shouldBe false
            forwarded.contains("X-Benign: kept", ignoreCase = true) shouldBe true
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `defaults store rejects internal prefix nul chars oversized values and isolates sources`() {
        val manifest = AixSourceJson(info = AixSourceInfo(id = "test.defaults", name = "Defaults"))
        val prefsA = InMemorySharedPreferences()
        val prefsB = InMemorySharedPreferences()
        val storeA = AidokuDefaultsStore(
            backend = SharedPreferencesAidokuDefaultsBackend(prefsA, manifest, emptyList()),
            manifest = manifest,
            settings = emptyList(),
        )
        val storeB = AidokuDefaultsStore(
            backend = SharedPreferencesAidokuDefaultsBackend(prefsB, manifest, emptyList()),
            manifest = manifest,
            settings = emptyList(),
        )

        val validPayload = AidokuPostcard.encodeString("secret-a")
        storeA.setFromWasm("token", 4, validPayload) shouldBe true
        storeA.getEncoded("token") shouldBe validPayload
        storeB.getEncoded("token").shouldBeNull()

        // Reserved prefix, blank, control chars, NUL in value, oversized payload
        storeA.setFromWasm("__aidoku_rt_token", 4, validPayload) shouldBe false
        storeA.setFromWasm("", 4, validPayload) shouldBe false
        storeA.setFromWasm("bad\u0000key", 4, validPayload) shouldBe false
        storeA.setFromWasm("bad\nkey", 4, validPayload) shouldBe false
        storeA.setFromWasm("k".repeat(AidokuDefaultsStore.MAX_KEY_LENGTH + 1), 4, validPayload) shouldBe false
        storeA.setFromWasm("nulval", 4, AidokuPostcard.encodeString("a\u0000b")) shouldBe false
        storeA.setFromWasm("huge", 0, ByteArray(AidokuDefaultsStore.MAX_VALUE_BYTES + 1)) shouldBe false
    }

    @Test
    fun `inline cache token and tampered registry dirName cannot escape their roots`(@TempDir tempDir: File) {
        val cacheDir = File(tempDir, "aix_inline").apply { mkdirs() }
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "abc123_0").shouldNotBeNull()
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "").shouldBeNull()
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "../escape").shouldBeNull()
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "..").shouldBeNull()
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "a/b").shouldBeNull()
        AidokuHttpSource.resolveInlineCacheFileOrNull(cacheDir, "a\\b").shouldBeNull()

        // Tampered registry.json pointing outside rootDir must not be loaded or deleted
        val rootDir = File(tempDir, "aix_sources").apply { mkdirs() }
        val outsideDir = File(tempDir, "precious_outside").apply { mkdirs() }
        val sentinel = File(outsideDir, "keep.txt").apply { writeText("do-not-delete") }
        File(rootDir, "registry.json").writeText(
            """{"entries":[{"sourceId":123,"aidokuId":"evil.src",""" +
                """"dirName":"../precious_outside","sha256":"00","installedAt":1}]}""",
        )

        val mockHttp = OkHttpClient.Builder().build()
        val netHelper = mockk<NetworkHelper> { every { client } returns mockHttp }
        val context = mockk<Context>(relaxed = true)
        val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
        try {
            val manager = AixSourceManager(
                context = context,
                networkHelper = netHelper,
                sourcePreferences = SourcePreferences(InMemoryPreferenceStore()),
                rootDir = rootDir,
                inlineCacheDir = cacheDir,
                prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
                canvasBackend = JvmAidokuCanvasBackend(),
                baseHttpClient = mockHttp,
            )
            manager.installedPackagesFlow.value.shouldBeEmpty()
            sentinel.exists() shouldBe true
        } finally {
            mockHttp.dispatcher.executorService.shutdownNow()
            mockHttp.connectionPool.evictAll()
        }
    }

    @Test
    fun `share stream uri policy blocks aix_sources network_cache and aix_inline`() {
        val context = mockk<Context>()
        every { context.packageName } returns "app.yomitori.yakuyomi"

        fun mockUri(path: String): Uri = mockk {
            every { scheme } returns "content"
            every { authority } returns "app.yomitori.yakuyomi.provider"
            every { encodedPath } returns path
            every { this@mockk.path } returns path
        }

        isAllowedShareStreamUri(context, mockUri("/int_files/aix_sources/registry.json")) shouldBe false
        isAllowedShareStreamUri(context, mockUri("/int_files/code_cache/file")) shouldBe false
        isAllowedShareStreamUri(context, mockUri("/cache_files/network_cache/entry")) shouldBe false
        isAllowedShareStreamUri(context, mockUri("/cache_files/aix_inline/123/tok.png")) shouldBe false
        isAllowedShareStreamUri(context, mockUri("/cache_files/shared_image/share-1/page.png")) shouldBe true
        isAllowedShareStreamUri(context, mockUri("/int_files/diagnostics/yakuyomi-trace-share.log")) shouldBe true
    }

    @Test
    fun `host store releases rejected items tracks request body and response memory and caps headers`() {
        val store = AidokuHostStore(
            httpClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            okhttp3.ResponseBody.Companion.run {
                                ByteArray(700).toResponseBody(null)
                            },
                        )
                        .build()
                }
                .build(),
            defaultUserAgent = { "TestUA/1.0" },
            defaults = AidokuDefaultsStore(
                backend = InMemoryAidokuDefaultsBackend(),
                manifest = AixSourceJson(info = AixSourceInfo(id = "test.mem", name = "Mem")),
                settings = emptyList(),
            ),
            canvasBackend = JvmAidokuCanvasBackend(),
            maxTotalMemoryBytes = 1_000L,
        )
        try {
            // 1. Over-budget ImageItem must be released before put() throws
            var released = false
            val hugeImage = object : AidokuCanvasImage {
                override val width: Float = 100f
                override val height: Float = 100f
                override fun encodePng(): ByteArray? = null
                override fun release() {
                    released = true
                }
            }
            val thrown = runCatching { store.put(AidokuStoreItem.ImageItem(hugeImage)) }.exceptionOrNull()
            thrown.shouldNotBeNull()
            released shouldBe true

            // 2. setRequestBody updates tracked memory and rejects over-budget body
            val req = AidokuStoreItem.HttpRequestItem(method = 1, url = "https://example.invalid/post")
            val rid = store.put(req)
            store.setRequestBody(req, ByteArray(400)) shouldBe true
            store.trackedMemoryBytes() shouldBe 400L
            store.setRequestBody(req, ByteArray(1_200)) shouldBe false
            store.trackedMemoryBytes() shouldBe 400L

            // 3. setRequestHeader caps header count per request
            for (i in 0 until AidokuHostStore.MAX_HEADERS_PER_REQUEST) {
                store.setRequestHeader(req, "X-H-$i", "v") shouldBe true
            }
            store.setRequestHeader(req, "X-H-Overflow", "v") shouldBe false
            // Updating existing key still succeeds
            store.setRequestHeader(req, "X-H-0", "v2") shouldBe true

            // 4. executeHttpRequest accounts response bytes against budget and rejects second 700-byte response
            val req1 = AidokuStoreItem.HttpRequestItem(method = 0, url = "https://example.invalid/1")
            val req2 = AidokuStoreItem.HttpRequestItem(method = 0, url = "https://example.invalid/2")
            store.remove(rid)
            store.trackedMemoryBytes() shouldBe 0L
            val r1 = store.put(req1)
            val r2 = store.put(req2)
            store.executeHttpRequest(req1) shouldBe 0
            store.trackedMemoryBytes() shouldBe 700L
            store.executeHttpRequest(req2) shouldBe AidokuHostStore.NET_ERR_REQUEST
            store.remove(r1)
            store.remove(r2)
            store.trackedMemoryBytes() shouldBe 0L
        } finally {
            store.clearAll()
        }
    }

    @Test
    fun `search suggestions blocks forbidden headers and strips sensitive headers on cross-origin redirect`() {
        val capturedHeaders = AtomicReference<String>("")
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val origin = req.tag(AidokuRequestOrigin::class.java)
                if (origin == null || origin.matches(req.url)) {
                    chain.proceed(req)
                } else {
                    val stripped = req.newBuilder()
                    for (sensitive in AidokuHostStore.CROSS_ORIGIN_STRIPPED_HEADERS) {
                        stripped.removeHeader(sensitive)
                    }
                    chain.proceed(stripped.build())
                }
            }
            .build()
        try {
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { target ->
                val targetThread = thread(isDaemon = true) {
                    runCatching {
                        target.soTimeout = 5_000
                        target.accept().use { sock ->
                            val reader = sock.getInputStream().bufferedReader()
                            val headerLines = StringBuilder()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                headerLines.append(line).append('\n')
                            }
                            capturedHeaders.set(headerLines.toString())
                            val body = """[["tag_a",10,"artist"]]"""
                            val resp = "HTTP/1.1 200 OK\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "Connection: close\r\n\r\n$body"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                        }
                    }
                }
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { origin ->
                    val originThread = thread(isDaemon = true) {
                        runCatching {
                            origin.soTimeout = 5_000
                            origin.accept().use { sock ->
                                val reader = sock.getInputStream().bufferedReader()
                                while (!reader.readLine().isNullOrEmpty()) { }
                                val loc = "http://127.0.0.1:${target.localPort}/suggest"
                                val resp = "HTTP/1.1 302 Found\r\n" +
                                    "Location: $loc\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                                sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                                sock.getOutputStream().flush()
                            }
                        }
                    }
                    val suggestions = AidokuSearchSuggestions(
                        config = AixSearchSuggestionsConfig(
                            urlTemplate = "http://127.0.0.1:${origin.localPort}/s/{query}",
                            headers = mapOf(
                                "Host" to "evil.example",
                                "Proxy-Authorization" to "Basic leaked",
                                "X-Api-Key" to "secret-suggest-key",
                                "X-Benign" to "kept",
                            ),
                        ),
                        client = client,
                        baseHeaders = { okhttp3.Headers.headersOf("User-Agent", "TestUA") },
                    )
                    val results = kotlinx.coroutines.runBlocking { suggestions.get("abc") }
                    results shouldHaveSize 1
                    originThread.join(5_000)
                }
                targetThread.join(5_000)
            }
            val forwarded = capturedHeaders.get()
            forwarded.contains("evil.example", ignoreCase = true) shouldBe false
            forwarded.contains("Basic leaked", ignoreCase = true) shouldBe false
            forwarded.contains("secret-suggest-key", ignoreCase = true) shouldBe false
            forwarded.contains("X-Benign: kept", ignoreCase = true) shouldBe true
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
