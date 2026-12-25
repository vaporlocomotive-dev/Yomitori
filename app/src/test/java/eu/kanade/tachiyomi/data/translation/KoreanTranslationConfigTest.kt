package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TranslationContext
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences

class KoreanTranslationConfigTest {
    @Test
    fun `Korean defaults use Aidoku V2 without legacy few-shot examples`() {
        val prefs = TranslationPreferences(InMemoryPreferenceStore())
        val config = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
        config.translator.aidokuProtocol shouldBe true
        config.translator.sendPageImage shouldBe false
        config.translator.fromLangName shouldBe "Japanese"
        config.translator.toLangName shouldBe "Korean"
        config.translator.sampleSource shouldBe ""
        config.translator.sampleTarget shouldBe ""
        config.render.orientation shouldBe TextOrientation.HORIZONTAL
        prefs.keepMaterials.get() shouldBe true
        prefs.provider.get() shouldBe "custom"
    }

    @Test
    fun `legacy Korean protocol keeps Japanese to Korean examples and never includes Chinese examples`() {
        val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
            aidokuProtocol.set(false)
        }
        val config = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
        config.translator.aidokuProtocol shouldBe false
        config.translator.fromLangName shouldBe "Japanese"
        config.translator.toLangName shouldBe "Korean"
        config.translator.sampleSource shouldBe
            "<|1|>今日は寒いです。外出する予定なので、出かける前に上着を忘れずに持っていきます。\n<|2|>今日は寒いです。外出する予定なので、出かける前に上着を忘れずに持っていってください。"
        config.translator.sampleTarget shouldBe
            "<|1|>오늘은 춥습니다. 외출할 예정이니, 나가기 전에 외투를 잊지 말고 챙겨 가겠습니다.\n<|2|>오늘은 춥습니다. 외출할 예정이니, 나가기 전에 외투를 잊지 말고 챙겨 가세요."
        val withoutExample = config.translator.copy(sampleSource = "", sampleTarget = "")
        TranslationContext.fromTranslator(config.translator) shouldNotBe
            TranslationContext.fromTranslator(withoutExample)
    }

    @Test
    fun `local servers accept an empty key but cloud providers require one`() {
        val prefs = TranslationPreferences(InMemoryPreferenceStore())
        prefs.hasCredentials() shouldBe true
        prefs.provider.set("openai")
        prefs.hasCredentials() shouldBe false
        prefs.apiKeyFor("openai").set("test-only")
        prefs.hasCredentials() shouldBe true
        prefs.provider.set("custom")
        prefs.activeApiKey() shouldBe ""
    }

    @Test
    fun `Korean examples only apply to Japanese source in legacy mode`() {
        val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
            aidokuProtocol.set(false)
            sourceLangName.set("English")
        }
        val translator = EngineConfigMapping.buildEngineConfig(prefs, "boxfill").translator
        translator.sampleSource shouldBe ""
        translator.sampleTarget shouldBe ""
    }

    @Test
    fun `Chinese examples only apply to their own target language in legacy mode`() {
        val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
            aidokuProtocol.set(false)
            targetLangName.set(TranslationPreferences.TRAD_CHINESE_LANG)
        }
        EngineConfigMapping.buildEngineConfig(prefs, "boxfill").translator.sampleTarget.isNotBlank() shouldBe true
        prefs.targetLangName.set("English")
        EngineConfigMapping.buildEngineConfig(prefs, "boxfill").translator.sampleTarget shouldBe ""
    }
}
