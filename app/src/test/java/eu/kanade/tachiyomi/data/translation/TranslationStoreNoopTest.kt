package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TranslationStoreNoopTest {

    @Test
    fun `unchanged full snapshot still applies an empty editor`() {
        val fixture = Fixture()
        val items = listOf(item(11), item(12))
        val marks = TranslationStore.PendingMarks(
            translate = linkedMapOf(11L to 100L, 12L to 200L),
            night = mapOf(13L to 300L),
        )
        fixture.store.save(items, paused = true, nightPaused = false, marks = marks)
        fixture.written["paused"] shouldBe true
        fixture.written["paused_night"] shouldBe false
        fixture.written["pending_translate"] shouldBe setOf("11:100", "12:200")
        fixture.written["pending_night"] shouldBe setOf("13:300")
        fixture.useWrittenSnapshot()

        fixture.store.save(
            items,
            paused = true,
            nightPaused = false,
            marks = marks.copy(translate = linkedMapOf(12L to 200L, 11L to 100L)),
        )

        // This checks the apply emission, not Android's asynchronous disk implementation.
        verifySequence {
            fixture.preferences.all
            fixture.preferences.edit()
            fixture.editor.apply()
        }
        fixture.written shouldBe emptyMap()
    }

    @Test
    fun `missing changed legacy and mistyped values require the whole snapshot`() {
        val emptyQueue = emptyQueueSnapshot()
        val cases = listOf(
            "first save" to emptyMap(),
            "translation pause changed" to (emptyQueue + ("paused" to true)),
            "night pause changed" to (emptyQueue + ("paused_night" to true)),
            "translation marks changed" to (emptyQueue + ("pending_translate" to setOf("11:100"))),
            "night marks changed" to (emptyQueue + ("pending_night" to setOf("12:200"))),
            "wrong Boolean type" to (emptyQueue + ("paused" to "false")),
            "wrong set type" to (emptyQueue + ("pending_translate" to "")),
            "missing required key" to (emptyQueue - "paused_night"),
            "unknown legacy key" to (emptyQueue + ("legacy" to false)),
            "same size with unknown replacement" to ((emptyQueue - "paused") + ("legacy" to false)),
            "stale queue entry" to (emptyQueue + ("7" to "stale")),
        )

        for ((name, stored) in cases) {
            withClue(name) {
                val fixture = Fixture(stored)
                fixture.store.save(emptyList(), paused = false, nightPaused = false)

                verify(exactly = 1) { fixture.editor.clear() }
                verify(exactly = 1) { fixture.editor.apply() }
                verify(exactly = 0) { fixture.editor.commit() }
                fixture.written shouldBe emptyQueue
            }
        }
    }

    @Test
    fun `reordering the same items persists the new order`() {
        val fixture = Fixture()
        val items = listOf(item(11), item(12))
        fixture.store.save(items, paused = false, nightPaused = false)
        fixture.useWrittenSnapshot()

        fixture.store.save(items.reversed(), paused = false, nightPaused = false)

        verify(exactly = 1) { fixture.editor.clear() }
        verify(exactly = 1) { fixture.editor.apply() }
        val first = fixture.json.parseToJsonElement(fixture.written.getValue("0") as String).jsonObject
        val second = fixture.json.parseToJsonElement(fixture.written.getValue("1") as String).jsonObject
        first.getValue("chapterId").jsonPrimitive.long shouldBe 12L
        first.getValue("order").jsonPrimitive.int shouldBe 0
        second.getValue("chapterId").jsonPrimitive.long shouldBe 11L
        second.getValue("order").jsonPrimitive.int shouldBe 1
    }

    @Test
    fun `clearing an error writes the item without its old failure code`() {
        val fixture = Fixture()
        val errored = item(11).copy(errored = true, failureCode = TranslationFailureCode.OCR_PENDING)
        fixture.store.save(listOf(errored), paused = false, nightPaused = false)
        fixture.useWrittenSnapshot()

        fixture.store.save(listOf(errored.copy(errored = false)), paused = false, nightPaused = false)

        verify(exactly = 1) { fixture.editor.clear() }
        verify(exactly = 1) { fixture.editor.apply() }
        val saved = fixture.json.parseToJsonElement(fixture.written.getValue("0") as String).jsonObject
        saved.getValue("errored").jsonPrimitive.content shouldBe "false"
        saved.getValue("failureCode") shouldBe JsonNull
    }

    @Test
    fun `removing the final item clears numeric keys and retains pause and marks`() {
        val fixture = Fixture()
        val marks = TranslationStore.PendingMarks(night = mapOf(12L to 200L))
        fixture.store.save(listOf(item(11)), paused = true, nightPaused = true, marks = marks)
        fixture.useWrittenSnapshot()

        fixture.store.save(emptyList(), paused = true, nightPaused = true, marks = marks)

        verify(exactly = 1) { fixture.editor.clear() }
        verify(exactly = 1) { fixture.editor.apply() }
        verify(exactly = 0) { fixture.editor.putString(any(), any()) }
        fixture.written shouldBe mapOf(
            "paused" to true,
            "paused_night" to true,
            "pending_translate" to emptySet<String>(),
            "pending_night" to setOf("12:200"),
        )
    }

    @Test
    fun `fatal flush still commits after an unchanged save`() {
        val fixture = Fixture(emptyQueueSnapshot())

        fixture.store.save(emptyList(), paused = false, nightPaused = false)
        fixture.store.flushPendingWrites()

        verifySequence {
            fixture.preferences.all
            fixture.preferences.edit()
            fixture.editor.apply()
            fixture.preferences.edit()
            fixture.editor.commit()
        }
        fixture.written shouldBe emptyMap()
    }

    @Test
    fun `batch translate marks are omitted when empty and persisted with noop support when present`() {
        val fixture = Fixture()
        val marks = TranslationStore.PendingMarks(
            batchTranslate = linkedMapOf(21L to 1_000L, 22L to 2_000L),
        )
        fixture.store.save(emptyList(), paused = false, nightPaused = false, marks = marks)
        fixture.written["pending_batch_translate"] shouldBe setOf("21:1000", "22:2000")
        fixture.written.size shouldBe 5
        fixture.useWrittenSnapshot()

        // Unchanged snapshot with batchTranslate should take the empty apply() fast path.
        fixture.store.save(
            emptyList(),
            paused = false,
            nightPaused = false,
            marks = marks.copy(batchTranslate = linkedMapOf(22L to 2_000L, 21L to 1_000L)),
        )
        verifySequence {
            fixture.preferences.all
            fixture.preferences.edit()
            fixture.editor.apply()
        }
        fixture.written shouldBe emptyMap()

        // Clearing batchTranslate removes the optional key and returns to the 4-key layout.
        fixture.store.save(emptyList(), paused = false, nightPaused = false, marks = TranslationStore.PendingMarks())
        fixture.written.size shouldBe 4
        ("pending_batch_translate" in fixture.written) shouldBe false
    }

    @Test
    fun `pre-restore pending mark removal reports presence and persists remaining ids`() {
        val fixture = Fixture(
            emptyQueueSnapshot() + (
                "pending_batch_translate" to setOf("21:1000", "22:2000")
                ),
        )
        fixture.store.hasPendingMark(TranslationStore.PendingMarkKind.BATCH_TRANSLATE, 21L) shouldBe true
        fixture.store.hasPendingMark(TranslationStore.PendingMarkKind.BATCH_TRANSLATE, 23L) shouldBe false

        fixture.store.removePendingMark(TranslationStore.PendingMarkKind.BATCH_TRANSLATE, 21L)
        fixture.written["pending_batch_translate"] shouldBe setOf("22:2000")

        fixture.useWrittenSnapshot()
        fixture.store.removePendingMark(TranslationStore.PendingMarkKind.BATCH_TRANSLATE, 22L)
        ("pending_batch_translate" in fixture.written) shouldBe true
        fixture.written["pending_batch_translate"] shouldBe null
    }

    @Test
    fun `fatal flush preserves a failed commit`() {
        val fixture = Fixture(emptyQueueSnapshot(), commitSucceeds = false)
        fixture.store.save(emptyList(), paused = false, nightPaused = false)

        assertThrows<IllegalStateException> { fixture.store.flushPendingWrites() }

        verify(exactly = 1) { fixture.editor.apply() }
        verify(exactly = 1) { fixture.editor.commit() }
        verify(exactly = 0) { fixture.editor.clear() }
    }

    private fun item(chapterId: Long) = TranslationStore.Saved(
        mangaId = 1,
        chapterId = chapterId,
        method = "neutral",
        reRenderMethod = null,
        errored = false,
    )

    private fun emptyQueueSnapshot(): Map<String, Any?> = mapOf(
        "paused" to false,
        "paused_night" to false,
        "pending_translate" to emptySet<String>(),
        "pending_night" to emptySet<String>(),
    )

    private class Fixture(initial: Map<String, Any?> = emptyMap(), commitSucceeds: Boolean = true) {
        val json = Json { encodeDefaults = true }
        val preferences = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>()
        val written = mutableMapOf<String, Any?>()
        private var stored = initial.toMap()
        val store: TranslationStore

        init {
            val context = mockk<Context>()
            every { context.getSharedPreferences("active_translations", Context.MODE_PRIVATE) } returns preferences
            every { preferences.all } answers { stored.toMutableMap() }
            every { preferences.getStringSet(any(), any()) } answers {
                stored[firstArg<String>()] as? Set<String>
            }
            every { preferences.edit() } returns editor
            every { editor.remove(any()) } answers {
                written[firstArg<String>()] = null
                editor
            }
            every { editor.clear() } returns editor
            every { editor.putBoolean(any(), any()) } answers {
                written[firstArg<String>()] = secondArg<Boolean>()
                editor
            }
            every { editor.putString(any(), any()) } answers {
                written[firstArg<String>()] = secondArg<String?>()
                editor
            }
            every { editor.putStringSet(any(), any()) } answers {
                written[firstArg<String>()] = secondArg<Set<String>?>()?.toSet()
                editor
            }
            every { editor.apply() } answers { Unit }
            every { editor.commit() } returns commitSucceeds
            store = TranslationStore(context, json, getManga = mockk(), getChapter = mockk())
        }

        fun useWrittenSnapshot() {
            stored = written.toMap()
            written.clear()
            clearMocks(preferences, editor, answers = false)
        }
    }
}
