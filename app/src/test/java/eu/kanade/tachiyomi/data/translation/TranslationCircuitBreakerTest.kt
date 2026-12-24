package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * 章內 회로 차단기 간격 정책: 실기기(메달리스트)에서 번역 서버 HTTP 530 다운타임 동안
 * 챕터 전체 페이지가 소진되던 문제를 간격 지연으로 완화한다.
 */
class TranslationCircuitBreakerTest {
    @Test
    fun noWaitUntilTwoConsecutiveTransientFailures() {
        translationCircuitBreakerWaitMs(0) shouldBe 0L
        translationCircuitBreakerWaitMs(1) shouldBe 0L
        translationCircuitBreakerWaitMs(-3) shouldBe 0L
    }

    @Test
    fun waitGrowsExponentiallyAndCapsAtFiveMinutes() {
        translationCircuitBreakerWaitMs(2) shouldBe 30_000L
        translationCircuitBreakerWaitMs(3) shouldBe 60_000L
        translationCircuitBreakerWaitMs(4) shouldBe 120_000L
        translationCircuitBreakerWaitMs(5) shouldBe 240_000L
        translationCircuitBreakerWaitMs(6) shouldBe 300_000L
        translationCircuitBreakerWaitMs(7) shouldBe 300_000L
    }

    @Test
    fun waitNeverOverflowsForLongStreaks() {
        val wait = translationCircuitBreakerWaitMs(500)
        wait shouldBe 300_000L
        (wait in 1L..300_000L) shouldBe true
    }

    @Test
    fun transientSetCoversServerOutageCodesOnly() {
        (TranslationFailureCode.SERVER_HTTP in TRANSIENT_SERVER_FAILURES) shouldBe true
        (TranslationFailureCode.SERVER_DNS in TRANSIENT_SERVER_FAILURES) shouldBe true
        (TranslationFailureCode.SERVER_CONNECTION in TRANSIENT_SERVER_FAILURES) shouldBe true
        (TranslationFailureCode.SERVER_TIMEOUT in TRANSIENT_SERVER_FAILURES) shouldBe true
        (TranslationFailureCode.SERVER_TLS in TRANSIENT_SERVER_FAILURES) shouldBe true
        (TranslationFailureCode.SERVER_RATE_LIMIT in TRANSIENT_SERVER_FAILURES) shouldBe true
        // 로컬·형식·인증 문제와 반응 없으면 차단기가 간격만 늘려도 못 고친다 → 즉시 진행 유지.
        (TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT in TRANSIENT_SERVER_FAILURES) shouldBe false
        (TranslationFailureCode.STORAGE in TRANSIENT_SERVER_FAILURES) shouldBe false
        (TranslationFailureCode.SERVER_AUTH in TRANSIENT_SERVER_FAILURES) shouldBe false
        (TranslationFailureCode.OCR in TRANSIENT_SERVER_FAILURES) shouldBe false
    }
}
