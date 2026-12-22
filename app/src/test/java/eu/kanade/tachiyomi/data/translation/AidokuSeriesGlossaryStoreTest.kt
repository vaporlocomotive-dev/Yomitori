package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.AidokuTerm
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class AidokuSeriesGlossaryStoreTest {

    @TempDir
    lateinit var tempDir: Path

    private fun key(source: Long, url: String, mangaId: Long = 1L) =
        MangaGlossaryKey(mangaId, glossaryOwner(source, url))

    @Test
    fun `persists terms and ruby 2x votes across store instances`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val seriesKey = key(100L, "/manga/a")
        val store1 = AidokuSeriesGlossaryStore(root)

        val g1 = store1.get(seriesKey)
        val g1Again = store1.get(seriesKey)
        g1Again shouldBeSameInstanceAs g1

        // Ruby-confirmed term (read = true -> 2 votes) settles immediately on one page.
        g1.record(listOf(AidokuTerm(source = "霧島", target = "키리시마", read = true)))
        store1.save(seriesKey, g1)

        val store2 = AidokuSeriesGlossaryStore(root)
        val loaded = store2.get(seriesKey)
        loaded.pages shouldBe 1
        loaded.page(listOf("霧島くんが来た")) shouldContainExactly listOf(AidokuTerm("霧島", "키리시마"))
    }

    @Test
    fun `isolates series keys and recovers cleanly from corrupt json`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val keyA = key(100L, "/manga/a", mangaId = 1L)
        val keyB = key(100L, "/manga/b", mangaId = 2L)
        val store = AidokuSeriesGlossaryStore(root)

        val gA = store.get(keyA)
        gA.record(listOf(AidokuTerm("神崎", "칸자키", read = true)))
        store.save(keyA, gA)

        val gB = store.get(keyB)
        gB.entries.isEmpty() shouldBe true

        val corruptKey = key(100L, "/manga/corrupt", mangaId = 3L)
        val dir = File(root, AidokuSeriesGlossaryStore.DIR_NAME).apply { mkdirs() }
        File(dir, "${corruptKey.ownerSha256}.json").writeText("{not valid json")

        val recovered = store.get(corruptKey)
        recovered.entries.isEmpty() shouldBe true
        recovered.pages shouldBe 0

        store.clear(keyA) shouldBe true
        AidokuSeriesGlossaryStore(root).get(keyA).entries.isEmpty() shouldBe true
        File(dir, "${keyA.ownerSha256}.json").exists() shouldBe false
    }

    @Test
    fun `invalid utf8 glossary bytes are treated as corrupt instead of crashing load`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val seriesKey = key(100L, "/manga/bad-utf8", mangaId = 7L)
        val dir = File(root, AidokuSeriesGlossaryStore.DIR_NAME).apply { mkdirs() }
        File(dir, "${seriesKey.ownerSha256}.json").writeBytes(byteArrayOf(0x7B, 0xFF.toByte(), 0xFE.toByte(), 0x7D))

        val loaded = AidokuSeriesGlossaryStore(root).get(seriesKey)
        loaded.entries.isEmpty() shouldBe true
        loaded.pages shouldBe 0

        // Invalid UTF-8 bytes inside an otherwise valid JSON string must also be rejected strictly.
        val stringKey = key(100L, "/manga/bad-utf8-in-string", mangaId = 8L)
        val prefix = """{"pages":1,"entries":{"a""".toByteArray(Charsets.UTF_8)
        val suffix = """":{"votes":{"k":2},"lastPage":1}}}""".toByteArray(Charsets.UTF_8)
        File(
            dir,
            "${stringKey.ownerSha256}.json",
        ).writeBytes(prefix + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + suffix)

        val loadedString = AidokuSeriesGlossaryStore(root).get(stringKey)
        loadedString.entries.isEmpty() shouldBe true
        loadedString.pages shouldBe 0
    }

    @Test
    fun `clear blocks stale save resurrection and concurrent saves preserve final state`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val seriesKey = key(100L, "/manga/race", mangaId = 4L)
        val store = AidokuSeriesGlossaryStore(root)

        val stale = store.get(seriesKey)
        stale.record(listOf(AidokuTerm("黒崎", "쿠로사키", read = true)))
        store.save(seriesKey, stale)
        store.clear(seriesKey) shouldBe true

        // Saving the cleared instance must NOT resurrect the deleted file or re-populate cache.
        store.save(seriesKey, stale)
        val targetFile = File(File(root, AidokuSeriesGlossaryStore.DIR_NAME), "${seriesKey.ownerSha256}.json")
        targetFile.exists() shouldBe false

        // Fresh instance after clear persists concurrent mutations consistently.
        val fresh = store.get(seriesKey)
        coroutineScope {
            (0 until 16).map { idx ->
                async(Dispatchers.Default) {
                    val c = ('あ' + (idx % 20))
                    fresh.record(listOf(AidokuTerm("人物$c", "인물$idx", read = true)))
                    store.save(seriesKey, fresh)
                }
            }.awaitAll()
        }
        val reloaded = AidokuSeriesGlossaryStore(root).get(seriesKey)
        reloaded.pages shouldBe 16
        reloaded.entries.size shouldBe 16
    }

    @Test
    fun `oversized glossary prunes lowest priority entries to stay under max file bytes`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val seriesKey = key(100L, "/manga/oversized", mangaId = 5L)
        val store = AidokuSeriesGlossaryStore(root)
        val glossary = store.get(seriesKey)

        // Pin one important term, then add > 512 KiB worth of valid low-priority single-vote terms.
        glossary.pin("主人公", "주인공")
        val sourcePrefix = "用語用語用語"
        val targetPrefix = "가나다라마바사아자차카타파하가나다라마"
        for (start in 0 until 4_999 step 250) {
            val end = minOf(4_999, start + 250)
            val terms = (start until end).map { id ->
                AidokuTerm(source = "$sourcePrefix$id", target = "$targetPrefix$id", read = false)
            }
            glossary.record(terms)
        }
        glossary.entries.size shouldBe 5_000

        store.save(seriesKey, glossary)
        val targetFile = File(File(root, AidokuSeriesGlossaryStore.DIR_NAME), "${seriesKey.ownerSha256}.json")
        targetFile.isFile shouldBe true
        targetFile.length().toInt() shouldBeLessThanOrEqual AidokuSeriesGlossaryStore.MAX_FILE_BYTES

        val reloaded = AidokuSeriesGlossaryStore(root).get(seriesKey)
        reloaded.page(listOf("主人公")) shouldContainExactly listOf(AidokuTerm("主人公", "주인공"))
        (reloaded.entries.size in 1 until 5_000) shouldBe true
    }

    @Test
    fun `pruning does not evict an entry promoted concurrently after snapshot`(): Unit = runBlocking {
        val root = tempDir.toFile()
        val seriesKey = key(100L, "/manga/prune-race", mangaId = 6L)
        val store = AidokuSeriesGlossaryStore(root)
        val glossary = store.get(seriesKey)
        val sourcePrefix = "用語用語用語"
        val targetPrefix = "가나다라마바사아자차카타파하가나다라마"
        for (start in 0 until 5_000 step 250) {
            val end = minOf(5_000, start + 250)
            val terms = (start until end).map { id ->
                AidokuTerm(source = "$sourcePrefix$id", target = "$targetPrefix$id", read = false)
            }
            glossary.record(terms)
        }
        glossary.entries.size shouldBe 5_000

        val candidateSource = "${sourcePrefix}0"
        val promotedTarget = "${targetPrefix}0"
        val promotedOnce = AtomicBoolean(false)
        val racingStore = AidokuSeriesGlossaryStore(root) {
            if (promotedOnce.compareAndSet(false, true)) {
                glossary.record(listOf(AidokuTerm(candidateSource, promotedTarget, read = true)))
            }
        }

        // Hook runs after save() took its snapshot and selected prunedKeys, right before pruning live entries.
        racingStore.save(seriesKey, glossary)
        promotedOnce.get() shouldBe true
        (glossary.entries.size < 5_000) shouldBe true
        glossary.entries[candidateSource]?.votes?.get(promotedTarget) shouldBe 3

        val targetFile = File(File(root, AidokuSeriesGlossaryStore.DIR_NAME), "${seriesKey.ownerSha256}.json")
        targetFile.length().toInt() shouldBeLessThanOrEqual AidokuSeriesGlossaryStore.MAX_FILE_BYTES
        val reloadedImmediately = AidokuSeriesGlossaryStore(root).get(seriesKey)
        reloadedImmediately.page(listOf(candidateSource)) shouldContainExactly
            listOf(AidokuTerm(candidateSource, promotedTarget))
    }
}
