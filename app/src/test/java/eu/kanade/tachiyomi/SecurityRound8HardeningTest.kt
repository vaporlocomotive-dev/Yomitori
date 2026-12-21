package eu.kanade.tachiyomi

import eu.kanade.tachiyomi.data.track.kavita.KavitaApi
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import mihon.source.aidoku.AidokuHostStore
import mihon.source.aidoku.AidokuSettingsMapper
import org.junit.jupiter.api.Test
import java.io.IOException

class SecurityRound8HardeningTest {

    @Test
    fun `KavitaApi rejects query injection, userinfo, fragments, root paths, and non-finite chapters`() {
        val validSeries = KavitaApi.requireValidKavitaUrl("https://kavita.example/api/Series/123/")
        validSeries.toString() shouldBe "https://kavita.example/api/Series/123"

        KavitaApi.buildVolumesUrl(validSeries.toString()).toString() shouldBe
            "https://kavita.example/api/Series/volumes?seriesId=123"
        KavitaApi.buildLatestChapterUrl(validSeries.toString()).toString() shouldBe
            "https://kavita.example/api/Tachiyomi/latest-chapter?seriesId=123"
        KavitaApi.buildMarkChapterUntilAsReadUrl(validSeries.toString(), 4.5).toString() shouldBe
            "https://kavita.example/api/Tachiyomi/mark-chapter-until-as-read?seriesId=123&chapterNumber=4.5"

        shouldThrow<IOException> {
            KavitaApi.requireValidKavitaUrl("https://kavita.example/api/Series/123?spoof=1")
        }
        shouldThrow<IOException> {
            KavitaApi.requireValidKavitaUrl("https://user:pass@kavita.example/api/Series/123")
        }
        shouldThrow<IOException> {
            KavitaApi.requireValidKavitaUrl("https://kavita.example/api/Series/123#frag")
        }
        shouldThrow<IOException> {
            KavitaApi.requireValidKavitaUrl("https://kavita.example/")
        }
        shouldThrow<IOException> {
            KavitaApi.buildMarkChapterUntilAsReadUrl(validSeries.toString(), Double.NaN)
        }
        shouldThrow<IOException> {
            KavitaApi.buildMarkChapterUntilAsReadUrl(validSeries.toString(), Double.POSITIVE_INFINITY)
        }

        KavitaApi.canonicalKavitaApiBase("https://kavita.example/sub/Series/123?spoof=1") shouldBe null
        KavitaApi.canonicalKavitaApiBase("https://user:pass@kavita.example/api") shouldBe null
        KavitaApi.canonicalKavitaApiBase("https://kavita.example/sub") shouldBe "https://kavita.example/sub/api"

        KavitaApi.sanitizeThumbnailUrl(null) shouldBe ""
        KavitaApi.sanitizeThumbnailUrl("javascript:alert(1)") shouldBe ""
        KavitaApi.sanitizeThumbnailUrl("https://user:pass@kavita.example/cover.png") shouldBe ""
        KavitaApi.sanitizeThumbnailUrl("https://kavita.example/api/image/cover?seriesId=1") shouldBe
            "https://kavita.example/api/image/cover?seriesId=1"
    }

    @Test
    fun `AidokuSettingsMapper sanitizeExternalHttpUrl rejects credentials, control chars, and non-HTTP schemes`() {
        AidokuSettingsMapper.sanitizeExternalHttpUrl("https://manga.example/login") shouldBe
            "https://manga.example/login"
        AidokuSettingsMapper.sanitizeExternalHttpUrl("https://user:pass@manga.example/login") shouldBe null
        AidokuSettingsMapper.sanitizeExternalHttpUrl("javascript:alert(1)") shouldBe null
        AidokuSettingsMapper.sanitizeExternalHttpUrl("file:///etc/passwd") shouldBe null
        AidokuSettingsMapper.sanitizeExternalHttpUrl("intent://scan/#Intent;end") shouldBe null
        AidokuSettingsMapper.sanitizeExternalHttpUrl("https://manga.example/\r\n") shouldBe null
    }

    @Test
    fun `AidokuHostStore strips expanded credential and CSRF headers on cross-origin redirects`() {
        AidokuHostStore.CROSS_ORIGIN_STRIPPED_HEADERS.shouldContainAll(
            "Authorization",
            "Proxy-Authorization",
            "Cookie",
            "Auth",
            "Api-Key",
            "X-Api-Key",
            "X-Auth",
            "X-Auth-Token",
            "X-Access-Token",
            "X-Session-Token",
            "X-Csrf-Token",
            "X-Xsrf-Token",
            "X-Algolia-API-Key",
            "X-Goog-Api-Key",
        )
    }
}
