package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.manga.ChapterList
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class BatchChapterTranslatePlannerTest {

    private fun chapter(id: Long, url: String = "/ch/$id"): Chapter = Chapter.create().copy(
        id = id,
        mangaId = 10L,
        url = url,
        name = "Ch $id",
    )

    private fun item(
        id: Long,
        url: String = "/ch/$id",
        downloadState: Download.State = Download.State.NOT_DOWNLOADED,
        translationStatus: TranslationItem.Status? = null,
        isTranslated: Boolean = false,
        failureKind: TranslationItem.Kind? = null,
    ): ChapterList.Item = ChapterList.Item(
        chapter = chapter(id, url),
        downloadState = downloadState,
        downloadProgress = if (downloadState == Download.State.DOWNLOADED) 100 else 0,
        translationStatus = translationStatus,
        isTranslated = isTranslated,
        translationFailureKind = failureKind,
    )

    @Test
    fun `partitions downloaded, failed, queued, already translated, and undownloaded chapters`() {
        val items = listOf(
            item(1, downloadState = Download.State.DOWNLOADED, failureKind = TranslationItem.Kind.RERENDER),
            item(2, downloadState = Download.State.DOWNLOADED, failureKind = TranslationItem.Kind.TRANSLATE),
            item(3, downloadState = Download.State.DOWNLOADED),
            item(4, downloadState = Download.State.DOWNLOADED, isTranslated = true),
            item(5, downloadState = Download.State.NOT_DOWNLOADED, translationStatus = TranslationItem.Status.QUEUE),
            item(6, downloadState = Download.State.DOWNLOADED, translationStatus = TranslationItem.Status.TRANSLATING),
            item(7, downloadState = Download.State.ERROR),
            item(8, downloadState = Download.State.NOT_DOWNLOADED),
            item(8, downloadState = Download.State.NOT_DOWNLOADED),
        )

        val plan = planBatchChapterTranslation(
            items = items,
            isLocal = false,
            canDownload = true,
            skipAlreadyTranslated = true,
        )

        plan.retryReRenderIds shouldContainExactly listOf(1L)
        plan.retryTranslateIds shouldContainExactly listOf(2L)
        plan.immediateTranslateChapters.map { it.id } shouldContainExactly listOf(3L)
        plan.retryDownloadChapters.map { it.id } shouldContainExactly listOf(7L)
        plan.newDownloadChapters.map { it.id } shouldContainExactly listOf(8L)
        plan.downloadAndTranslateChapters.map { it.id } shouldContainExactly listOf(7L, 8L)
        plan.skippedEpubCount shouldBe 0
        plan.skippedInQueueCount shouldBe 2
        plan.skippedAlreadyTranslatedCount shouldBe 1
        plan.skippedUndownloadedCount shouldBe 0
        plan.totalQueuedCount shouldBe 5
        plan.requiresTranslationEngine shouldBe true
    }

    @Test
    fun `includes already translated chapters when explicitly selected`() {
        val items = listOf(
            item(1, downloadState = Download.State.DOWNLOADED, isTranslated = true),
            item(2, downloadState = Download.State.NOT_DOWNLOADED),
        )

        val plan = planBatchChapterTranslation(
            items = items,
            isLocal = false,
            canDownload = true,
            skipAlreadyTranslated = false,
        )

        plan.immediateTranslateChapters.map { it.id } shouldContainExactly listOf(1L)
        plan.newDownloadChapters.map { it.id } shouldContainExactly listOf(2L)
        plan.skippedAlreadyTranslatedCount shouldBe 0
        plan.totalQueuedCount shouldBe 2
    }

    @Test
    fun `skips local epub and undownloaded chapters when downloading is unavailable`() {
        val items = listOf(
            item(1, url = "/books/vol1.EPUB", downloadState = Download.State.DOWNLOADED),
            item(2, url = "/books/vol2.cbz", downloadState = Download.State.DOWNLOADED),
            item(3, url = "/books/vol3.cbz", downloadState = Download.State.NOT_DOWNLOADED),
        )

        val plan = planBatchChapterTranslation(
            items = items,
            isLocal = true,
            canDownload = false,
            skipAlreadyTranslated = true,
        )

        plan.skippedEpubCount shouldBe 1
        plan.immediateTranslateChapters.map { it.id } shouldContainExactly listOf(2L)
        plan.skippedUndownloadedCount shouldBe 1
        plan.downloadAndTranslateChapters shouldBe emptyList()
        plan.totalQueuedCount shouldBe 1
    }

    @Test
    fun `rerender-only retry does not require translation engine`() {
        val plan = planBatchChapterTranslation(
            items = listOf(
                item(1, downloadState = Download.State.DOWNLOADED, failureKind = TranslationItem.Kind.RERENDER),
            ),
            isLocal = false,
            canDownload = true,
            skipAlreadyTranslated = true,
        )

        plan.totalQueuedCount shouldBe 1
        plan.requiresTranslationEngine shouldBe false
    }

    @Test
    fun `feedback distinguishes re-render-only, mixed, download, and empty results`() {
        batchChapterTranslateFeedback(
            queued = 1,
            actuallyDownloading = 0,
            retriedReRender = 1,
            retriedTranslate = 0,
            immediateTranslateCount = 0,
            reconciledTranslated = 0,
        ) shouldBe BatchChapterTranslateFeedback.RE_RENDER_QUEUED
        batchChapterTranslateFeedback(
            queued = 2,
            actuallyDownloading = 0,
            retriedReRender = 1,
            retriedTranslate = 1,
            immediateTranslateCount = 0,
            reconciledTranslated = 0,
        ) shouldBe BatchChapterTranslateFeedback.TRANSLATE_QUEUED
        batchChapterTranslateFeedback(
            queued = 2,
            actuallyDownloading = 1,
            retriedReRender = 0,
            retriedTranslate = 0,
            immediateTranslateCount = 0,
            reconciledTranslated = 1,
        ) shouldBe BatchChapterTranslateFeedback.TRANSLATE_QUEUED_WITH_DOWNLOAD
        batchChapterTranslateFeedback(
            queued = 0,
            actuallyDownloading = 0,
            retriedReRender = 0,
            retriedTranslate = 0,
            immediateTranslateCount = 0,
            reconciledTranslated = 0,
        ) shouldBe BatchChapterTranslateFeedback.NONE_ELIGIBLE
    }

    @Test
    fun `isLocalEpubChapter matches local epubs case-insensitively and ignores remote or cbz`() {
        isLocalEpubChapter(isLocal = true, chapterUrl = "/books/vol1.epub") shouldBe true
        isLocalEpubChapter(isLocal = true, chapterUrl = "/books/vol1.EPUB") shouldBe true
        isLocalEpubChapter(isLocal = true, chapterUrl = "/books/vol1.cbz") shouldBe false
        isLocalEpubChapter(isLocal = false, chapterUrl = "/books/vol1.epub") shouldBe false
    }
}
