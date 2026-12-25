package eu.kanade.tachiyomi.data.download

import eu.kanade.domain.manga.interactor.UpdateManga
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Adds a manga to the library (and its configured default category, if any) when a chapter
 * finishes downloading and [DownloadPreferences.addToLibraryOnDownload] is enabled.
 */
internal class DownloadLibraryAdder(
    private val downloadPreferences: DownloadPreferences,
    private val getManga: suspend (Long) -> Manga?,
    private val updateFavorite: suspend (Long, Boolean) -> Boolean,
    private val defaultCategoryId: () -> Long,
    private val getCategories: suspend () -> List<Category>,
    private val setMangaCategories: suspend (Long, List<Long>) -> Unit,
) {
    suspend fun onChapterDownloaded(mangaId: Long): Boolean {
        if (!downloadPreferences.addToLibraryOnDownload.get()) return false
        val manga = getManga(mangaId) ?: return false
        if (manga.favorite) return false
        if (!updateFavorite(manga.id, true)) return false
        val categoryId = defaultCategoryId()
        if (categoryId > 0L) {
            val categories = getCategories()
            if (categories.any { it.id == categoryId }) {
                setMangaCategories(manga.id, listOf(categoryId))
            }
        }
        return true
    }

    companion object {
        fun fromInjekt(
            downloadPreferences: DownloadPreferences,
            getCategories: GetCategories,
        ): DownloadLibraryAdder {
            val getManga: GetManga by lazy { Injekt.get() }
            val updateManga: UpdateManga by lazy { Injekt.get() }
            val libraryPreferences: LibraryPreferences by lazy { Injekt.get() }
            val setMangaCategories: SetMangaCategories by lazy { Injekt.get() }
            return DownloadLibraryAdder(
                downloadPreferences = downloadPreferences,
                getManga = { mangaId -> getManga.await(mangaId) },
                updateFavorite = { mangaId, favorite -> updateManga.awaitUpdateFavorite(mangaId, favorite) },
                defaultCategoryId = { libraryPreferences.defaultCategory.get().toLong() },
                getCategories = { getCategories.await() },
                setMangaCategories = { mangaId, categoryIds -> setMangaCategories.await(mangaId, categoryIds) },
            )
        }
    }
}
