package mihon.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.AidokuSeriesGlossaryStore
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.MangaGlossaryKey
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.glossaryOwner
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.AidokuGlossary
import li.joye.yakuyomi.engine.AidokuReadingDirection
import li.joye.yakuyomi.engine.AidokuRenderer
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.Yakuyomi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Real Android runtime & ARM64 verification for the full Aidoku V2 protocol + S0–S10 pipeline:
 * - Strict Aidoku JSON Schema `chat_completions` wire request/response (`aidokuProtocol = true`)
 * - S8 style + S9 layout + S10 `AidokuPainter` via real Android `Paint` / `Canvas`
 * - `Bitmap.density` invariance (320 vs 160)
 * - Unmasked alpha & RGB preservation on non-opaque pixels
 * - Real `android.media.ExifInterface` 90°/270° rotation decoding in [PageTranslator.applyExifOrientation]
 */
@RunWith(AndroidJUnit4::class)
class AidokuFullPipelineParityTest {

    @Test(timeout = 240_000)
    fun aidokuProtocolFullPipelinePreservesDensityAlphaAndUntouchedPixels(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))

        AidokuSchemaMockServer("aidoku-full-parity").use { server ->
            val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                provider.set("custom")
                apiBase.set(server.base)
                model.set("aidoku-full-parity")
                aidokuProtocol.set(true)
                sendPageImage.set(false)
                apiProtocol.set("chat_completions")
            }
            val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
            assertTrue(cfg.translator.aidokuProtocol)

            val page320 = buildMangaPageWithAlphaCorner(density = 320)
            val page160 = buildMangaPageWithAlphaCorner(density = 160)
            try {
                Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
                    val res320 = engine.translatePage(page320)
                    check(res320 is PageResult.Translated) { "Expected Translated (320 dpi), got $res320" }
                    try {
                        val out320 = res320.page
                        assertEquals(1, server.receipts.get())
                        assertTrue("Expected json_schema response_format", server.sawJsonSchema)
                        assertEquals(page320.width, out320.width)
                        assertEquals(page320.height, out320.height)
                        assertEquals(320, out320.density)
                        assertEquals(320, page320.density)
                        assertFalse(page320.isRecycled)

                        // Unmasked non-opaque corner pixel must preserve original alpha (128) and RGB verbatim.
                        val expectedAlphaCorner = Color.argb(128, 12, 34, 56)
                        assertEquals(expectedAlphaCorner, out320.getPixel(8, 8))
                        assertEquals(expectedAlphaCorner, out320.getPixel(16, 16))
                        // Top-left white margin outside balloons stays untouched.
                        assertEquals(page320.getPixel(36, 36), out320.getPixel(36, 36))

                        val changed320 = countChangedPixels(page320, out320)
                        assertTrue(
                            "Expected visible translated balloon pixels > 100, got $changed320",
                            changed320 > 100,
                        )

                        val res160 = engine.translatePage(page160)
                        check(res160 is PageResult.Translated) { "Expected Translated (160 dpi), got $res160" }
                        try {
                            val out160 = res160.page
                            assertEquals(2, server.receipts.get())
                            assertEquals(page160.width, out160.width)
                            assertEquals(page160.height, out160.height)
                            assertEquals(160, out160.density)
                            assertEquals(160, page160.density)
                            assertEquals(expectedAlphaCorner, out160.getPixel(8, 8))

                            val changed160 = countChangedPixels(page160, out160)
                            assertTrue(
                                "Expected density-invariant rendered footprint (320=$changed320, 160=$changed160)",
                                abs(changed320 - changed160) <= maxOf(50, changed320 / 20),
                            )
                        } finally {
                            res160.page.recycle()
                            res160.analysis?.mask?.recycle()
                        }
                    } finally {
                        res320.page.recycle()
                        res320.analysis?.mask?.recycle()
                    }
                }
            } finally {
                page320.recycle()
                page160.recycle()
            }
            server.failure?.let { throw it }
        }
    }

    @Test
    fun exifOrientationDecodeRotates90And270PreservingDensity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tmp90 = File(context.cacheDir, "exif_rot90.jpg")
        val tmp270 = File(context.cacheDir, "exif_rot270.jpg")
        val tmpNormal = File(context.cacheDir, "exif_normal.jpg")
        val src = buildQuadrantBitmap(120, 80)
        try {
            writeJpegWithOrientation(src, tmp90, ExifInterface.ORIENTATION_ROTATE_90)
            val bytes90 = tmp90.readBytes()
            val decoded90 = checkNotNull(BitmapFactory.decodeByteArray(bytes90, 0, bytes90.size)).apply {
                density = 320
            }
            val oriented90 = PageTranslator.applyExifOrientation(bytes90, decoded90)
            try {
                assertTrue("Original bitmap should be recycled after rotation", decoded90.isRecycled)
                assertEquals(80, oriented90.width)
                assertEquals(120, oriented90.height)
                assertEquals(320, oriented90.density)
                assertTrue("Top-right after 90° CW must be red", isRedDominant(oriented90.getPixel(68, 12)))
                assertTrue("Top-left after 90° CW must be blue", isBlueDominant(oriented90.getPixel(12, 12)))
            } finally {
                oriented90.recycle()
            }

            writeJpegWithOrientation(src, tmp270, ExifInterface.ORIENTATION_ROTATE_270)
            val bytes270 = tmp270.readBytes()
            val decoded270 = checkNotNull(BitmapFactory.decodeByteArray(bytes270, 0, bytes270.size)).apply {
                density = 240
            }
            val oriented270 = PageTranslator.applyExifOrientation(bytes270, decoded270)
            try {
                assertTrue("Original bitmap should be recycled after rotation", decoded270.isRecycled)
                assertEquals(80, oriented270.width)
                assertEquals(120, oriented270.height)
                assertEquals(240, oriented270.density)
                assertTrue("Bottom-left after 270° CW must be red", isRedDominant(oriented270.getPixel(12, 108)))
                assertTrue("Top-left after 270° CW must be green", isGreenDominant(oriented270.getPixel(12, 12)))
            } finally {
                oriented270.recycle()
            }

            writeJpegWithOrientation(src, tmpNormal, ExifInterface.ORIENTATION_NORMAL)
            val bytesNormal = tmpNormal.readBytes()
            val decodedNormal = checkNotNull(BitmapFactory.decodeByteArray(bytesNormal, 0, bytesNormal.size))
            try {
                val same = PageTranslator.applyExifOrientation(bytesNormal, decodedNormal)
                assertSame("ORIENTATION_NORMAL must return the exact decoded bitmap", decodedNormal, same)
                assertFalse(decodedNormal.isRecycled)
            } finally {
                decodedNormal.recycle()
            }
        } finally {
            src.recycle()
            tmp90.delete()
            tmp270.delete()
            tmpNormal.delete()
        }
    }

    @Test(timeout = 240_000)
    fun verticalOrientationResponsesProtocolGlossaryAndAidokuRendererWorkOnArm64(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))
        val tmpRoot = File(context.cacheDir, "aidoku-glossary-parity-${System.nanoTime()}").apply { mkdirs() }
        try {
            AidokuSchemaMockServer(
                model = "aidoku-responses-parity",
                apiProtocol = "responses",
                termsToEmit = listOf("約束" to "약속"),
            ).use { server ->
                val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                    provider.set("custom")
                    apiBase.set(server.base)
                    model.set("aidoku-responses-parity")
                    aidokuProtocol.set(true)
                    sendPageImage.set(false)
                    apiProtocol.set("responses")
                    orientation.set("vertical")
                }
                val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
                assertEquals("responses", cfg.translator.apiProtocol)
                assertEquals(TextOrientation.VERTICAL, cfg.render.orientation)
                assertTrue(cfg.translator.apiBase.endsWith("/v1/responses"))

                val glossaryStore = AidokuSeriesGlossaryStore(tmpRoot)
                val seriesKey = MangaGlossaryKey(1L, glossaryOwner(999L, "/parity-series"))
                val glossary = glossaryStore.get(seriesKey)

                val page = buildMangaPageWithAlphaCorner(density = 240)
                try {
                    Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
                        val pipeline = engine as Pipeline
                        val res = pipeline.translatePageWithReadingDirection(
                            page = page,
                            readingDirection = AidokuReadingDirection.RIGHT_TO_LEFT,
                            glossary = glossary,
                        )
                        check(res is PageResult.Translated) { "Expected Translated (responses+vertical), got $res" }
                        try {
                            assertEquals(1, server.receipts.get())
                            assertTrue("Expected /v1/responses wire path", server.sawResponsesPath)
                            assertTrue("Expected strict json_schema format", server.sawJsonSchema)
                            assertEquals(240, res.page.density)
                            assertEquals(Color.argb(128, 12, 34, 56), res.page.getPixel(8, 8))
                            assertTrue(
                                "Expected visible translated pixels under VERTICAL",
                                countChangedPixels(page, res.page) > 100,
                            )

                            // Persist recorded terms and verify fresh store reload.
                            assertTrue(glossary.entries.isNotEmpty())
                            glossaryStore.save(seriesKey, glossary)
                            val reloaded = AidokuSeriesGlossaryStore(tmpRoot).get(seriesKey)
                            assertTrue(reloaded.entries.containsKey("約束"))

                            // Verify AidokuRenderer S8-S10 re-render path without touching inputs.
                            val analysis = checkNotNull(res.analysis)
                            val cleaned = page.copy(Bitmap.Config.ARGB_8888, true).apply {
                                eraseColor(Color.WHITE)
                                density = 320
                            }
                            try {
                                val reRendered = AidokuRenderer.renderFromRegions(
                                    cleaned = cleaned,
                                    original = page,
                                    regions = analysis.regions,
                                    renderConfig = RenderConfig(orientation = TextOrientation.VERTICAL),
                                    typeface = null,
                                    readingDirection = AidokuReadingDirection.RIGHT_TO_LEFT,
                                )
                                try {
                                    assertEquals(320, reRendered.density)
                                    assertEquals(page.width, reRendered.width)
                                    assertEquals(page.height, reRendered.height)
                                    assertTrue(countChangedPixels(cleaned, reRendered) > 100)
                                } finally {
                                    reRendered.recycle()
                                }
                            } finally {
                                cleaned.recycle()
                            }
                        } finally {
                            res.page.recycle()
                            res.analysis?.mask?.recycle()
                        }
                    }
                } finally {
                    page.recycle()
                }
                server.failure?.let { throw it }
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test(timeout = 240_000)
    fun failedPageDoesNotMutateGlossaryAndBandedS6S7PreservesCallerBitmaps(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))

        // 1) A page that fails validation (blank translated text) must not record glossary terms.
        AidokuSchemaMockServer(
            model = "aidoku-glossary-fail",
            apiProtocol = "chat_completions",
            termsToEmit = listOf("禁句" to "금구"),
            overrideTranslationText = "   ",
        ).use { server ->
            val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                provider.set("custom")
                apiBase.set(server.base)
                model.set("aidoku-glossary-fail")
                aidokuProtocol.set(true)
                sendPageImage.set(false)
                apiProtocol.set("chat_completions")
            }
            val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
            val glossary = AidokuGlossary()
            val page = buildMangaPageWithAlphaCorner(density = 240)
            try {
                Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
                    val pipeline = engine as Pipeline
                    val res = pipeline.translatePageWithReadingDirection(
                        page = page,
                        readingDirection = AidokuReadingDirection.RIGHT_TO_LEFT,
                        glossary = glossary,
                    )
                    assertTrue("Expected Failed for blank translation, got $res", res is PageResult.Failed)
                    assertTrue("Failed page must not mutate glossary entries", glossary.isEmpty())
                    assertEquals("Failed page must not increment glossary pages", 0, glossary.currentPages())
                }
            } finally {
                page.recycle()
            }
        }

        // 2) Tall page (aspect 2.90 > 2.5) exercises AidokuTallPage.bands + runAidokuS6S7Banded end-to-end.
        val half = buildMangaPageWithAlphaCorner(density = 320)
        val gutter = 100
        val tallPage = Bitmap.createBitmap(half.width, half.height * 2 + gutter, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            val c = Canvas(this).apply { density = Bitmap.DENSITY_NONE }
            val srcRect = Rect(0, 0, half.width, half.height)
            c.drawBitmap(half, srcRect, Rect(0, 0, half.width, half.height), null)
            c.drawBitmap(half, srcRect, Rect(0, half.height + gutter, half.width, half.height * 2 + gutter), null)
            density = 320
            // Stamp the non-opaque corner directly so SRC_OVER above does not flatten alpha=128 over white.
            val semi = Color.argb(128, 12, 34, 56)
            for (y in 4 until 24) {
                for (x in 4 until 24) {
                    setPixel(x, y, semi)
                }
            }
        }
        half.recycle()
        try {
            AidokuSchemaMockServer(model = "aidoku-tall-band", apiProtocol = "chat_completions").use { server ->
                val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                    provider.set("custom")
                    apiBase.set(server.base)
                    model.set("aidoku-tall-band")
                    aidokuProtocol.set(true)
                    sendPageImage.set(false)
                    apiProtocol.set("chat_completions")
                }
                val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
                Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
                    val res = engine.translatePage(tallPage)
                    check(res is PageResult.Translated) { "Expected Translated (tall 2-band), got $res" }
                    try {
                        assertFalse("Caller tallPage must not be recycled", tallPage.isRecycled)
                        assertEquals(320, tallPage.density)
                        assertEquals(tallPage.width, res.page.width)
                        assertEquals(tallPage.height, res.page.height)
                        assertEquals(320, res.page.density)
                        assertEquals(Color.argb(128, 12, 34, 56), res.page.getPixel(8, 8))
                        assertTrue(
                            "Expected visible translated pixels on tall page",
                            countChangedPixels(tallPage, res.page) > 200,
                        )
                    } finally {
                        res.page.recycle()
                        res.analysis?.mask?.recycle()
                    }
                }
                server.failure?.let { throw it }
            }
        } finally {
            tallPage.recycle()
        }
    }

    private class AidokuSchemaMockServer(
        private val model: String,
        private val apiProtocol: String = "chat_completions",
        private val termsToEmit: List<Pair<String, String>> = emptyList(),
        private val overrideTranslationText: String? = null,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val receipts = AtomicInteger()
        val seenSegments = CopyOnWriteArrayList<String>()

        @Volatile
        var sawJsonSchema = false

        @Volatile
        var sawResponsesPath = false

        @Volatile
        var failure: Throwable? = null

        val base: String get() = "http://127.0.0.1:${server.localPort}/v1"

        private val worker = thread(name = "aidoku-schema-mock", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream().buffered()
                        fun readLine(): String {
                            val out = java.io.ByteArrayOutputStream()
                            while (true) {
                                val b = input.read()
                                check(b >= 0)
                                if (b == 10) return out.toString("UTF-8").trimEnd('\r')
                                out.write(b)
                            }
                        }
                        val reqLine = readLine()
                        val expectedPath = if (apiProtocol == "responses") {
                            "POST /v1/responses HTTP/1.1"
                        } else {
                            "POST /v1/chat/completions HTTP/1.1"
                        }
                        check(reqLine == expectedPath) { "Unexpected request line: $reqLine (expected $expectedPath)" }
                        if (apiProtocol == "responses") sawResponsesPath = true
                        val headers = buildMap {
                            while (true) {
                                val line = readLine()
                                if (line.isEmpty()) break
                                put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                            }
                        }
                        val contentLength = headers.getValue("content-length").toInt()
                        val bodyBytes = ByteArray(contentLength)
                        DataInputStream(input).readFully(bodyBytes)
                        val body = JSONObject(bodyBytes.toString(Charsets.UTF_8))
                        check(body.getString("model") == model)
                        val schema = if (apiProtocol == "responses") {
                            val textFmt = body.getJSONObject("text").getJSONObject("format")
                            check(textFmt.getString("type") == "json_schema")
                            textFmt.getJSONObject("schema")
                        } else {
                            val responseFormat = body.getJSONObject("response_format")
                            check(responseFormat.getString("type") == "json_schema")
                            responseFormat.getJSONObject("json_schema").getJSONObject("schema")
                        }
                        val requiredRoot = schema.getJSONArray("required")
                        val requiredKeys = (0 until requiredRoot.length()).map { requiredRoot.getString(it) }.toSet()
                        val itemProps = schema.getJSONObject("properties")
                            .getJSONObject("translations")
                            .getJSONObject("items")
                            .getJSONObject("properties")
                        val expectsType = itemProps.has("type")
                        val expectsTerms = "terms" in requiredKeys
                        sawJsonSchema = true

                        val userContent = if (apiProtocol == "responses") {
                            val inp = body.getJSONArray("input")
                            val last = inp.getJSONObject(inp.length() - 1)
                            val contentArr = last.getJSONArray("content")
                            (0 until contentArr.length())
                                .map { contentArr.getJSONObject(it) }
                                .first { part ->
                                    val type = part.optString("type")
                                    (type == "input_text" || type == "output_text" || type == "text") &&
                                        part.has("text")
                                }
                                .getString("text")
                        } else {
                            val messages = body.getJSONArray("messages")
                            messages.getJSONObject(messages.length() - 1).getString("content")
                        }
                        val data = JSONObject(userContent)
                        val segments = data.getJSONArray("segments")
                        val translations = JSONArray()
                        for (i in 0 until segments.length()) {
                            val seg = segments.getJSONObject(i)
                            val id = seg.getString("id")
                            val source = seg.getString("source")
                            seenSegments += source
                            val item = JSONObject()
                                .put("id", id)
                                .put("text", overrideTranslationText ?: "번역된 대사 ${i + 1}")
                            if (expectsType) item.put("type", "dialogue")
                            translations.put(item)
                        }
                        val envelope = JSONObject().put("translations", translations)
                        if (expectsTerms) {
                            val termsArr = JSONArray()
                            for ((src, dst) in termsToEmit) {
                                termsArr.put(JSONObject().put("source", src).put("target", dst))
                            }
                            envelope.put("terms", termsArr)
                        }

                        val responseObj = if (apiProtocol == "responses") {
                            JSONObject()
                                .put("id", "resp-${receipts.incrementAndGet()}")
                                .put("status", "completed")
                                .put(
                                    "output",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("type", "message")
                                            .put("role", "assistant")
                                            .put(
                                                "content",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("type", "output_text")
                                                        .put("text", envelope.toString()),
                                                ),
                                            ),
                                    ),
                                )
                                .put(
                                    "usage",
                                    JSONObject()
                                        .put("input_tokens", 120)
                                        .put("output_tokens", 48),
                                )
                        } else {
                            JSONObject()
                                .put("id", "mock-${receipts.incrementAndGet()}")
                                .put(
                                    "choices",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("index", 0)
                                            .put("finish_reason", "stop")
                                            .put(
                                                "message",
                                                JSONObject()
                                                    .put("role", "assistant")
                                                    .put("content", envelope.toString()),
                                            ),
                                    ),
                                )
                                .put(
                                    "usage",
                                    JSONObject()
                                        .put("prompt_tokens", 120)
                                        .put("completion_tokens", 48),
                                )
                        }
                        val response = responseObj.toString().toByteArray(Charsets.UTF_8)

                        val output = socket.getOutputStream()
                        output.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: ${response.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.UTF_8),
                        )
                        output.write(response)
                        output.flush()
                    }
                }
            } catch (t: Throwable) {
                if (!server.isClosed) failure = t
            }
        }

        override fun close() {
            server.close()
            worker.join(2_000)
        }
    }

    companion object {
        private fun requireIsolatedArm64Context() =
            InstrumentationRegistry.getInstrumentation().targetContext.also { ctx ->
                check(ctx.packageName == "app.yomitori.yakuyomi.audit") {
                    "Isolated audit target required, got ${ctx.packageName}"
                }
                check(Process.is64Bit()) { "ARM64 64-bit process required" }
            }

        private fun buildMangaPageWithAlphaCorner(density: Int): Bitmap {
            val w = 960
            val h = 1344
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                this.density = density
                eraseColor(Color.WHITE)
            }
            val canvas = Canvas(bmp)

            val panelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.rgb(228, 232, 238)
            }
            val frameBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 6f
                color = Color.BLACK
            }
            val rightPanel = RectF(504f, 64f, 912f, 1260f)
            val leftPanel = RectF(48f, 64f, 456f, 1260f)
            canvas.drawRect(rightPanel, panelFill)
            canvas.drawRect(leftPanel, panelFill)
            canvas.drawRect(rightPanel, frameBorder)
            canvas.drawRect(leftPanel, frameBorder)

            val balloonFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }
            val balloonStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = Color.BLACK
            }
            val rightBalloon = RectF(580f, 140f, 850f, 760f)
            val leftBalloon = RectF(110f, 200f, 390f, 820f)
            canvas.drawOval(rightBalloon, balloonFill)
            canvas.drawOval(rightBalloon, balloonStroke)
            canvas.drawOval(leftBalloon, balloonFill)
            canvas.drawOval(leftBalloon, balloonStroke)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 44f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            drawVerticalColumn(canvas, textPaint, "約束の場所へ", cx = 755f, topY = 265f, stepY = 54f)
            drawVerticalColumn(canvas, textPaint, "急ごう", cx = 675f, topY = 290f, stepY = 54f)
            drawVerticalColumn(canvas, textPaint, "待っていたよ", cx = 250f, topY = 325f, stepY = 54f)

            // Non-opaque ARGB patch in unmasked top-left margin to verify alpha preservation.
            val semi = Color.argb(128, 12, 34, 56)
            for (y in 4 until 24) {
                for (x in 4 until 24) {
                    bmp.setPixel(x, y, semi)
                }
            }
            return bmp
        }

        private fun drawVerticalColumn(
            canvas: Canvas,
            paint: Paint,
            text: String,
            cx: Float,
            topY: Float,
            stepY: Float,
        ) {
            for ((idx, ch) in text.withIndex()) {
                canvas.drawText(ch.toString(), cx, topY + idx * stepY, paint)
            }
        }

        private fun countChangedPixels(before: Bitmap, after: Bitmap): Int {
            val w = before.width
            val h = before.height
            val p0 = IntArray(w * h)
            val p1 = IntArray(w * h)
            before.getPixels(p0, 0, w, 0, 0, w, h)
            after.getPixels(p1, 0, w, 0, 0, w, h)
            var count = 0
            for (i in p0.indices) {
                if (p0[i] != p1[i]) count++
            }
            return count
        }

        private fun buildQuadrantBitmap(width: Int, height: Int): Bitmap {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val halfW = width / 2
            val halfH = height / 2
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val color = when {
                        x < halfW && y < halfH -> Color.RED
                        x >= halfW && y < halfH -> Color.GREEN
                        x < halfW && y >= halfH -> Color.BLUE
                        else -> Color.YELLOW
                    }
                    bmp.setPixel(x, y, color)
                }
            }
            return bmp
        }

        private fun writeJpegWithOrientation(bitmap: Bitmap, file: File, orientation: Int) {
            file.outputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out))
            }
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                saveAttributes()
            }
        }

        private fun isRedDominant(color: Int): Boolean =
            Color.red(color) > 180 && Color.green(color) < 80 && Color.blue(color) < 80

        private fun isGreenDominant(color: Int): Boolean =
            Color.green(color) > 180 && Color.red(color) < 80 && Color.blue(color) < 80

        private fun isBlueDominant(color: Int): Boolean =
            Color.blue(color) > 180 && Color.red(color) < 80 && Color.green(color) < 80
    }
}
