package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga

class DownloadLibraryAdderTest {

    private fun sampleManga(id: Long = 10L, favorite: Boolean = false): Manga = Manga.create().copy(
        id = id,
        source = 1L,
        url = "/manga/$id",
        title = "Sample Manga $id",
        favorite = favorite,
    )

    @Test
    fun `disabled by default does not touch repository`() = runTest {
        val prefs = DownloadPreferences(InMemoryPreferenceStore())
        var getCalled = false
        var updateCalled = false
        val adder = DownloadLibraryAdder(
            downloadPreferences = prefs,
            getManga = {
                getCalled = true
                sampleManga()
            },
            updateFavorite = { _, _ ->
                updateCalled = true
                true
            },
            defaultCategoryId = { 0L },
            getCategories = { emptyList() },
            setMangaCategories = { _, _ -> },
        )

        prefs.addToLibraryOnDownload.get() shouldBe false
        adder.onChapterDownloaded(10L) shouldBe false
        getCalled shouldBe false
        updateCalled shouldBe false
    }

    @Test
    fun `enabled adds non-favorite manga and assigns valid default category`() = runTest {
        val prefs = DownloadPreferences(InMemoryPreferenceStore())
        prefs.addToLibraryOnDownload.set(true)
        var favoritedId: Long? = null
        var assignedCategories: Pair<Long, List<Long>>? = null
        val adder = DownloadLibraryAdder(
            downloadPreferences = prefs,
            getManga = { sampleManga(id = it, favorite = false) },
            updateFavorite = { id, fav ->
                if (fav) favoritedId = id
                true
            },
            defaultCategoryId = { 42L },
            getCategories = {
                listOf(Category(id = 42L, name = "Downloaded", order = 0L, flags = 0L))
            },
            setMangaCategories = { id, cats -> assignedCategories = id to cats },
        )

        adder.onChapterDownloaded(10L) shouldBe true
        favoritedId shouldBe 10L
        assignedCategories shouldBe (10L to listOf(42L))
    }

    @Test
    fun `enabled with always-ask or default category adds favorite without assigning category`() = runTest {
        val prefs = DownloadPreferences(InMemoryPreferenceStore())
        prefs.addToLibraryOnDownload.set(true)
        var favoritedCount = 0
        var setCategoriesCalled = false

        for (defaultCat in listOf(-1L, 0L, 99L)) {
            val adder = DownloadLibraryAdder(
                downloadPreferences = prefs,
                getManga = { sampleManga(id = it, favorite = false) },
                updateFavorite = { _, fav ->
                    if (fav) favoritedCount++
                    true
                },
                defaultCategoryId = { defaultCat },
                getCategories = {
                    listOf(Category(id = 42L, name = "Other", order = 0L, flags = 0L))
                },
                setMangaCategories = { _, _ -> setCategoriesCalled = true },
            )

            adder.onChapterDownloaded(10L) shouldBe true
        }

        favoritedCount shouldBe 3
        setCategoriesCalled shouldBe false
    }

    @Test
    fun `already favorite manga is not updated and categories are preserved`() = runTest {
        val prefs = DownloadPreferences(InMemoryPreferenceStore())
        prefs.addToLibraryOnDownload.set(true)
        var updateCalled = false
        var setCategoriesCalled = false
        val adder = DownloadLibraryAdder(
            downloadPreferences = prefs,
            getManga = { sampleManga(id = it, favorite = true) },
            updateFavorite = { _, _ ->
                updateCalled = true
                true
            },
            defaultCategoryId = { 42L },
            getCategories = { listOf(Category(id = 42L, name = "Downloaded", order = 0L, flags = 0L)) },
            setMangaCategories = { _, _ -> setCategoriesCalled = true },
        )

        adder.onChapterDownloaded(10L) shouldBe false
        updateCalled shouldBe false
        setCategoriesCalled shouldBe false
    }

    @Test
    fun `failed favorite update skips category assignment`() = runTest {
        val prefs = DownloadPreferences(InMemoryPreferenceStore())
        prefs.addToLibraryOnDownload.set(true)
        var setCategoriesCalled = false
        val adder = DownloadLibraryAdder(
            downloadPreferences = prefs,
            getManga = { sampleManga(id = it, favorite = false) },
            updateFavorite = { _, _ -> false },
            defaultCategoryId = { 42L },
            getCategories = { listOf(Category(id = 42L, name = "Downloaded", order = 0L, flags = 0L)) },
            setMangaCategories = { _, _ -> setCategoriesCalled = true },
        )

        adder.onChapterDownloaded(10L) shouldBe false
        setCategoriesCalled shouldBe false
    }
}
