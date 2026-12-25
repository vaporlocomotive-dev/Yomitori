package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.manga.ChapterList
import tachiyomi.domain.chapter.model.Chapter

internal data class BatchChapterTranslatePlan(
    val retryReRenderIds: List<Long>,
    val retryTranslateIds: List<Long>,
    val immediateTranslateChapters: List<Chapter>,
    val retryDownloadChapters: List<Chapter>,
    val newDownloadChapters: List<Chapter>,
    val skippedEpubCount: Int,
    val skippedInQueueCount: Int,
    val skippedAlreadyTranslatedCount: Int,
    val skippedUndownloadedCount: Int,
) {
    val downloadAndTranslateChapters: List<Chapter>
        get() = retryDownloadChapters + newDownloadChapters

    val totalQueuedCount: Int
        get() = retryReRenderIds.size +
            retryTranslateIds.size +
            immediateTranslateChapters.size +
            retryDownloadChapters.size +
            newDownloadChapters.size

    val requiresTranslationEngine: Boolean
        get() = retryTranslateIds.isNotEmpty() ||
            immediateTranslateChapters.isNotEmpty() ||
            retryDownloadChapters.isNotEmpty() ||
            newDownloadChapters.isNotEmpty()
}

internal enum class BatchChapterTranslateFeedback {
    NONE_ELIGIBLE,
    RE_RENDER_QUEUED,
    TRANSLATE_QUEUED_WITH_DOWNLOAD,
    TRANSLATE_QUEUED,
}

internal fun batchChapterTranslateFeedback(
    queued: Int,
    actuallyDownloading: Int,
    retriedReRender: Int,
    retriedTranslate: Int,
    immediateTranslateCount: Int,
    reconciledTranslated: Int,
): BatchChapterTranslateFeedback = when {
    queued <= 0 -> BatchChapterTranslateFeedback.NONE_ELIGIBLE
    actuallyDownloading == 0 &&
        retriedTranslate == 0 &&
        immediateTranslateCount == 0 &&
        reconciledTranslated == 0 &&
        retriedReRender > 0 -> BatchChapterTranslateFeedback.RE_RENDER_QUEUED
    actuallyDownloading > 0 -> BatchChapterTranslateFeedback.TRANSLATE_QUEUED_WITH_DOWNLOAD
    else -> BatchChapterTranslateFeedback.TRANSLATE_QUEUED
}

internal fun isLocalEpubChapter(isLocal: Boolean, chapterUrl: String): Boolean =
    isLocal && chapterUrl.substringAfterLast('.', "").equals("epub", ignoreCase = true)

internal fun planBatchChapterTranslation(
    items: List<ChapterList.Item>,
    isLocal: Boolean,
    canDownload: Boolean,
    skipAlreadyTranslated: Boolean,
): BatchChapterTranslatePlan {
    val retryReRenderIds = mutableListOf<Long>()
    val retryTranslateIds = mutableListOf<Long>()
    val immediateTranslateChapters = mutableListOf<Chapter>()
    val retryDownloadChapters = mutableListOf<Chapter>()
    val newDownloadChapters = mutableListOf<Chapter>()
    var skippedEpubCount = 0
    var skippedInQueueCount = 0
    var skippedAlreadyTranslatedCount = 0
    var skippedUndownloadedCount = 0
    val seenIds = HashSet<Long>(items.size)

    for (item in items) {
        if (!seenIds.add(item.id)) continue
        if (isLocalEpubChapter(isLocal, item.chapter.url)) {
            skippedEpubCount++
            continue
        }
        val activeInQueue = item.translationStatus == TranslationItem.Status.QUEUE ||
            item.translationStatus == TranslationItem.Status.TRANSLATING
        if (activeInQueue) {
            skippedInQueueCount++
            continue
        }
        if (skipAlreadyTranslated && item.isTranslated && item.translationFailureKind == null) {
            skippedAlreadyTranslatedCount++
            continue
        }
        if (item.isDownloaded) {
            when (item.translationFailureKind) {
                TranslationItem.Kind.RERENDER -> retryReRenderIds.add(item.id)
                TranslationItem.Kind.TRANSLATE -> retryTranslateIds.add(item.id)
                else -> immediateTranslateChapters.add(item.chapter)
            }
        } else if (canDownload) {
            if (item.downloadState == Download.State.ERROR) {
                retryDownloadChapters.add(item.chapter)
            } else {
                newDownloadChapters.add(item.chapter)
            }
        } else {
            skippedUndownloadedCount++
        }
    }

    return BatchChapterTranslatePlan(
        retryReRenderIds = retryReRenderIds,
        retryTranslateIds = retryTranslateIds,
        immediateTranslateChapters = immediateTranslateChapters,
        retryDownloadChapters = retryDownloadChapters,
        newDownloadChapters = newDownloadChapters,
        skippedEpubCount = skippedEpubCount,
        skippedInQueueCount = skippedInQueueCount,
        skippedAlreadyTranslatedCount = skippedAlreadyTranslatedCount,
        skippedUndownloadedCount = skippedUndownloadedCount,
    )
}
