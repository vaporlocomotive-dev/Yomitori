package eu.kanade.tachiyomi

import android.app.SearchManager
import android.content.Intent
import eu.kanade.tachiyomi.data.track.hikka.HikkaApi
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.ui.deeplink.DeepLinkActivity
import eu.kanade.tachiyomi.ui.main.MainActivity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class SecurityRound5HardeningTest {

    @Test
    fun `HikkaApi client disables SSL redirects and blocks untrusted network hops`() {
        val baseClient = OkHttpClient()
        val hikkaClient = HikkaApi.createHikkaClient(baseClient)
        try {
            hikkaClient.followSslRedirects shouldBe false
            val guard = hikkaClient.networkInterceptors.last()

            val blockedUrls = listOf(
                "http://api.hikka.io/user/me",
                "https://attacker.invalid/user/me",
                "https://api.hikka.io.attacker.invalid/user/me",
            )
            for (url in blockedUrls) {
                val proceeded = AtomicInteger(0)
                val req = Request.Builder()
                    .url(url.toHttpUrl())
                    .header("auth", "secret-token")
                    .build()
                val chain = mockk<Interceptor.Chain>()
                every { chain.request() } returns req
                every { chain.proceed(any()) } answers {
                    proceeded.incrementAndGet()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody())
                        .build()
                }
                shouldThrow<IOException> {
                    guard.intercept(chain)
                }
                proceeded.get() shouldBe 0
            }

            val allowedProceeded = AtomicInteger(0)
            val allowedReq = Request.Builder()
                .url("https://api.hikka.io/user/me".toHttpUrl())
                .header("auth", "secret-token")
                .build()
            val allowedChain = mockk<Interceptor.Chain>()
            every { allowedChain.request() } returns allowedReq
            every { allowedChain.proceed(any()) } answers {
                allowedProceeded.incrementAndGet()
                Response.Builder()
                    .request(allowedReq)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("".toResponseBody())
                    .build()
            }
            guard.intercept(allowedChain).close()
            allowedProceeded.get() shouldBe 1
        } finally {
            baseClient.dispatcher.executorService.shutdown()
            baseClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `HikkaApi extractMangaSlug validates origin and rejects traversal or injection`() {
        HikkaApi.extractMangaSlug("https://hikka.io/manga/chainsaw-man-abc123") shouldBe "chainsaw-man-abc123"
        HikkaApi.extractMangaSlug("https://www.hikka.io/manga/berserk-1989/") shouldBe "berserk-1989"
        HikkaApi.buildReadMangaUrl("chainsaw-man-abc123").toString() shouldBe
            "https://api.hikka.io/read/manga/chainsaw-man-abc123"
        HikkaApi.buildMangaUrl("chainsaw-man-abc123").toString() shouldBe
            "https://api.hikka.io/manga/chainsaw-man-abc123"

        val invalidUrls = listOf(
            "",
            "http://hikka.io/manga/insecure",
            "https://attacker.invalid/manga/valid-slug",
            "https://user:pass@hikka.io/manga/valid-slug",
            "https://hikka.io/manga/..",
            "https://hikka.io/manga/.",
            "https://hikka.io/manga/foo/bar",
            "https://hikka.io/manga/..%2F..%2Fuser",
            "https://hikka.io/anime/wrong-section",
            "https://hikka.io/manga/bad\nslug",
        )
        for (invalid in invalidUrls) {
            shouldThrow<IOException> {
                HikkaApi.extractMangaSlug(invalid)
            }
        }
    }

    @Test
    fun `ExtensionLoader resolvePrivateExtensionFile blocks traversal and symlinks`() {
        val root = Files.createTempDirectory("ext-loader-sec").toFile()
        try {
            val extsDir = File(root, "exts").apply { mkdirs() }
            val resolved = ExtensionLoader.resolvePrivateExtensionFile(
                extsDir,
                "eu.kanade.tachiyomi.extension.en.sample",
            )
            resolved?.parentFile shouldBe extsDir.canonicalFile
            resolved?.name shouldBe "eu.kanade.tachiyomi.extension.en.sample.ext"

            val invalidPkgNames = listOf(
                "",
                "singleSegment",
                "../escape",
                "../../escape.pkg",
                "eu.kanade/evil",
                "eu.kanade\\evil",
                "eu.kanade..evil",
                "eu.kanade.evil\u0000",
                "a." + "b".repeat(260),
            )
            for (pkg in invalidPkgNames) {
                ExtensionLoader.resolvePrivateExtensionFile(extsDir, pkg).shouldBeNull()
            }

            val outside = File(root, "outside.ext").apply { writeText("secret") }
            val symlink = File(extsDir, "com.example.symlink.ext")
            Files.createSymbolicLink(symlink.toPath(), outside.toPath())
            ExtensionLoader.resolvePrivateExtensionFile(extsDir, "com.example.symlink").shouldBeNull()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `DeepLinkActivity buildForwardRequest allows only declared actions and expected extras`() {
        val search = DeepLinkActivity.buildForwardRequest(
            action = Intent.ACTION_SEARCH,
            searchQuery = "yotsuba",
            extraText = "fallback",
            intentSearchQuery = "ignored",
            intentSearchFilter = "ignored",
        )
        search shouldBe DeepLinkActivity.ForwardRequest(
            action = Intent.ACTION_SEARCH,
            stringExtras = mapOf(
                SearchManager.QUERY to "yotsuba",
                Intent.EXTRA_TEXT to "fallback",
            ),
        )

        val send = DeepLinkActivity.buildForwardRequest(
            action = Intent.ACTION_SEND,
            searchQuery = "ignored",
            extraText = "shared query",
        )
        send shouldBe DeepLinkActivity.ForwardRequest(
            action = Intent.ACTION_SEND,
            stringExtras = mapOf(Intent.EXTRA_TEXT to "shared query"),
        )

        val customSearch = DeepLinkActivity.buildForwardRequest(
            action = MainActivity.INTENT_SEARCH,
            intentSearchQuery = "aria",
            intentSearchFilter = "mangadex",
        )
        customSearch shouldBe DeepLinkActivity.ForwardRequest(
            action = MainActivity.INTENT_SEARCH,
            stringExtras = mapOf(
                MainActivity.INTENT_SEARCH_QUERY to "aria",
                MainActivity.INTENT_SEARCH_FILTER to "mangadex",
            ),
        )

        val prefs = DeepLinkActivity.buildForwardRequest(
            action = Intent.ACTION_APPLICATION_PREFERENCES,
            searchQuery = "ignored",
        )
        prefs shouldBe DeepLinkActivity.ForwardRequest(
            action = Intent.ACTION_APPLICATION_PREFERENCES,
            stringExtras = emptyMap(),
        )

        val blockedActions = listOf(
            null,
            "",
            Intent.ACTION_VIEW,
            "eu.kanade.tachiyomi.SHOW_MANGA",
            "eu.kanade.tachiyomi.SHOW_LIBRARY",
            "arbitrary.action",
        )
        for (blocked in blockedActions) {
            DeepLinkActivity.buildForwardRequest(
                action = blocked,
                searchQuery = "x",
                extraText = "y",
            ).shouldBeNull()
        }
    }
}
