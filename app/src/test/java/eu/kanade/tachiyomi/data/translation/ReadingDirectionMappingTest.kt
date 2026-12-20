package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import li.joye.yakuyomi.engine.AidokuReadingDirection
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences

class ReadingDirectionMappingTest {

    @Test
    fun `maps every reading mode and resolves DEFAULT from reader preference`() {
        val rtl = ReadingMode.RIGHT_TO_LEFT.flagValue
        val ltr = ReadingMode.LEFT_TO_RIGHT.flagValue
        val webtoon = ReadingMode.WEBTOON.flagValue

        ReadingDirectionMapping.fromFlags(ReadingMode.RIGHT_TO_LEFT.flagValue, ltr) shouldBe
            AidokuReadingDirection.RIGHT_TO_LEFT
        ReadingDirectionMapping.fromFlags(ReadingMode.DOUBLE_PAGE_RTL.flagValue, ltr) shouldBe
            AidokuReadingDirection.RIGHT_TO_LEFT
        ReadingDirectionMapping.fromFlags(ReadingMode.LEFT_TO_RIGHT.flagValue, rtl) shouldBe
            AidokuReadingDirection.LEFT_TO_RIGHT
        ReadingDirectionMapping.fromFlags(ReadingMode.DOUBLE_PAGE_LTR.flagValue, rtl) shouldBe
            AidokuReadingDirection.LEFT_TO_RIGHT
        ReadingDirectionMapping.fromFlags(ReadingMode.VERTICAL.flagValue, rtl) shouldBe
            AidokuReadingDirection.TOP_TO_BOTTOM
        ReadingDirectionMapping.fromFlags(ReadingMode.WEBTOON.flagValue, rtl) shouldBe
            AidokuReadingDirection.TOP_TO_BOTTOM
        ReadingDirectionMapping.fromFlags(ReadingMode.CONTINUOUS_VERTICAL.flagValue, rtl) shouldBe
            AidokuReadingDirection.TOP_TO_BOTTOM

        ReadingDirectionMapping.fromFlags(ReadingMode.DEFAULT.flagValue, rtl) shouldBe
            AidokuReadingDirection.RIGHT_TO_LEFT
        ReadingDirectionMapping.fromFlags(ReadingMode.DEFAULT.flagValue, ltr) shouldBe
            AidokuReadingDirection.LEFT_TO_RIGHT
        ReadingDirectionMapping.fromFlags(ReadingMode.DEFAULT.flagValue, webtoon) shouldBe
            AidokuReadingDirection.TOP_TO_BOTTOM
        ReadingDirectionMapping.fromFlags(ReadingMode.DEFAULT.flagValue, ReadingMode.DEFAULT.flagValue) shouldBe
            AidokuReadingDirection.RIGHT_TO_LEFT
    }

    @Test
    fun `maps Aidoku protocol retry and fallback preferences into TranslatorConfig and signature`() {
        val store = InMemoryPreferenceStore()
        val prefs = TranslationPreferences(store)
        val baseConfig = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
        val baseSig = EngineConfigMapping.signatureFields(prefs)

        baseConfig.translator.aidokuProtocol shouldBe false
        baseConfig.translator.sendPageImage shouldBe false
        baseConfig.translator.apiProtocol shouldBe "chat_completions"
        baseConfig.translator.retryCount shouldBe 0
        baseConfig.translator.fallback shouldBe null

        prefs.aidokuProtocol.set(true)
        prefs.sendPageImage.set(true)
        prefs.apiProtocol.set("responses")
        prefs.retryCount.set(2)
        prefs.fallbackEnabled.set(true)
        prefs.fallbackProvider.set("openai")
        prefs.fallbackModel.set("gpt-4o-mini")
        prefs.fallbackApiBase.set("https://example.invalid/v1")
        prefs.fallbackRetryCount.set(1)

        val updated = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
        val updatedSig = EngineConfigMapping.signatureFields(prefs)

        updated.translator.aidokuProtocol shouldBe true
        updated.translator.sendPageImage shouldBe true
        updated.translator.apiProtocol shouldBe "responses"
        updated.translator.retryCount shouldBe 2
        updated.translator.fallback shouldNotBe null
        updated.translator.fallback?.provider shouldBe "openai"
        updated.translator.fallback?.model shouldBe "gpt-4o-mini"
        updated.translator.fallback?.retryCount shouldBe 1
        updatedSig shouldNotBe baseSig
    }
}
