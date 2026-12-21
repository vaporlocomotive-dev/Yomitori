package eu.kanade.tachiyomi

import eu.kanade.tachiyomi.data.track.komga.KomgaApi
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import mihon.source.aidoku.AidokuHttpSource
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException

class SecurityRound7HardeningTest {

    @Test
    fun `KomgaApi requireValidKomgaUrl rejects query strings, userinfo, fragments, and root-only paths`() {
        val validSeries = KomgaApi.requireValidKomgaUrl("https://komga.example/api/v1/series/12345/")
        validSeries.toString() shouldBe "https://komga.example/api/v1/series/12345"
        KomgaApi.isSeriesApiUrl(validSeries) shouldBe true
        KomgaApi.isReadListApiUrl(validSeries) shouldBe false
        KomgaApi.buildReadProgressUrl(validSeries).toString() shouldBe
            "https://komga.example/api/v2/series/12345/read-progress/tachiyomi"
        KomgaApi.buildThumbnailUrl(validSeries).toString() shouldBe
            "https://komga.example/api/v1/series/12345/thumbnail"

        val validReadList = KomgaApi.requireValidKomgaUrl("https://komga.example/sub/api/v1/readlists/rl-1")
        KomgaApi.isReadListApiUrl(validReadList) shouldBe true
        KomgaApi.isSeriesApiUrl(validReadList) shouldBe false
        KomgaApi.buildReadProgressUrl(validReadList).toString() shouldBe
            "https://komga.example/sub/api/v1/readlists/rl-1/read-progress/tachiyomi"

        shouldThrow<IOException> {
            KomgaApi.requireValidKomgaUrl("https://komga.example/api/v1/series/123?spoof=/api/v1/readlists")
        }
        shouldThrow<IOException> {
            KomgaApi.requireValidKomgaUrl("https://user:pass@komga.example/api/v1/series/123")
        }
        shouldThrow<IOException> {
            KomgaApi.requireValidKomgaUrl("https://komga.example/api/v1/series/123#frag")
        }
        shouldThrow<IOException> {
            KomgaApi.requireValidKomgaUrl("https://komga.example/")
        }
        shouldThrow<IOException> {
            KomgaApi.requireValidKomgaUrl("https://komga.example/api/v1/series/123\r\nX-Inject: 1")
        }
    }

    @Test
    fun `AidokuHttpSource sanitizeBaseUrl and resolvePublicWebUrl reject non-HTTP schemes, userinfo, and queries`() {
        AidokuHttpSource.sanitizeBaseUrl("https://manga.example/sub/") shouldBe "https://manga.example/sub"
        AidokuHttpSource.sanitizeBaseUrl("http://192.168.1.5:8080/") shouldBe "http://192.168.1.5:8080"

        AidokuHttpSource.sanitizeBaseUrl("javascript:alert(1)") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("file:///etc/passwd") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("intent://scan/#Intent;end") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("https://user:pass@manga.example") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("https://manga.example/path?a=1") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("https://manga.example/path#frag") shouldBe null
        AidokuHttpSource.sanitizeBaseUrl("https://manga.example/\r\n") shouldBe null

        AidokuHttpSource.resolvePublicWebUrl("javascript:alert(1)", "/series/1") shouldBe
            "https://localhost.invalid/series/1"
        AidokuHttpSource.resolvePublicWebUrl("https://manga.example", "/series/1") shouldBe
            "https://manga.example/series/1"
        AidokuHttpSource.resolvePublicWebUrl("https://manga.example", "https://user:pass@evil.example/a") shouldBe
            "https://manga.example"
        AidokuHttpSource.resolvePublicWebUrl("https://manga.example", "https://cdn.example/series/1") shouldBe
            "https://cdn.example/series/1"
        AidokuHttpSource.resolvePublicWebUrl("https://manga.example", "bad\u0000/path") shouldBe
            "https://manga.example"
    }

    @Test
    fun `network_security_config enforces HTTPS for all active tracker domains`() {
        val configFile = listOf(
            File("src/main/res/xml/network_security_config.xml"),
            File("app/src/main/res/xml/network_security_config.xml"),
        ).first { it.isFile }
        val xml = configFile.readText(Charsets.UTF_8)
        val httpsBlock = xml.substringAfter("""<domain-config cleartextTrafficPermitted="false">""")
            .substringBefore("</domain-config>")

        httpsBlock shouldContain ">mangabaka.org<"
        httpsBlock shouldContain ">shikimori.io<"
        httpsBlock shouldContain ">bangumi.tv<"
        httpsBlock shouldContain ">bgm.tv<"
        httpsBlock shouldContain ">hikka.io<"
        httpsBlock shouldContain ">kitsu.app<"
        httpsBlock shouldContain ">anilist.co<"
        httpsBlock shouldContain ">myanimelist.net<"
    }
}
