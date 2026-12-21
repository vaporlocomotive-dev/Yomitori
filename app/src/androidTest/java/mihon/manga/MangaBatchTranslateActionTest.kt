package mihon.manga

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.manga.BatchTranslateAction
import eu.kanade.presentation.manga.components.MangaToolbar
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

@RunWith(AndroidJUnit4::class)
class MangaBatchTranslateActionTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun toolbarBatchTranslateMenuExposesAllActionsAndInvokesCallbacks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val triggered = mutableListOf<BatchTranslateAction>()

        compose.setContent {
            MaterialTheme {
                MangaToolbar(
                    title = "Sample",
                    hasFilters = false,
                    navigateUp = {},
                    onClickFilter = {},
                    onClickShare = null,
                    onClickBatchTranslate = { triggered.add(it) },
                    onClickDownload = null,
                    onClickEditCategory = null,
                    onClickRefresh = {},
                    onClickMigrate = null,
                    onClickReRenderAll = null,
                    onClickEditNotes = {},
                    onTranslationGlossary = {},
                    glossarySummary = null,
                    actionModeCounter = 0,
                    onCancelActionMode = {},
                    onSelectAll = {},
                    onInvertSelection = {},
                    titleAlphaProvider = { 1f },
                    backgroundAlphaProvider = { 1f },
                )
            }
        }

        val batchLabel = context.stringResource(MR.strings.manga_batch_translate)
        val expected = listOf(
            BatchTranslateAction.NEXT_1_CHAPTER to context.pluralStringResource(
                MR.plurals.batch_translate_amount,
                1,
                1,
            ),
            BatchTranslateAction.NEXT_5_CHAPTERS to
                context.pluralStringResource(MR.plurals.batch_translate_amount, 5, 5),
            BatchTranslateAction.NEXT_10_CHAPTERS to
                context.pluralStringResource(MR.plurals.batch_translate_amount, 10, 10),
            BatchTranslateAction.NEXT_25_CHAPTERS to
                context.pluralStringResource(MR.plurals.batch_translate_amount, 25, 25),
            BatchTranslateAction.UNREAD_CHAPTERS to context.stringResource(MR.strings.download_unread),
            BatchTranslateAction.BOOKMARKED_CHAPTERS to context.stringResource(MR.strings.download_bookmarked),
            BatchTranslateAction.ALL_CHAPTERS to context.stringResource(MR.strings.batch_translate_all),
        )

        expected.forEach { (_, label) ->
            compose.onNodeWithContentDescription(batchLabel).assertIsDisplayed().performClick()
            compose.onNodeWithText(label).assertIsDisplayed().performClick()
        }

        assertEquals(expected.map { it.first }, triggered)
    }
}
