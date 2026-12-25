package eu.kanade.presentation.components

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpOffset
import eu.kanade.presentation.manga.BatchTranslateAction
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun TranslateDropdownMenu(
    modifier: Modifier = Modifier,
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onTranslateClicked: (BatchTranslateAction) -> Unit,
    offset: DpOffset? = null,
) {
    if (offset != null) {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            offset = offset,
            content = {
                TranslateDropdownMenuItems(
                    onDismissRequest = onDismissRequest,
                    onTranslateClicked = onTranslateClicked,
                )
            },
        )
    } else {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            content = {
                TranslateDropdownMenuItems(
                    onDismissRequest = onDismissRequest,
                    onTranslateClicked = onTranslateClicked,
                )
            },
        )
    }
}

@Composable
private fun TranslateDropdownMenuItems(
    onDismissRequest: () -> Unit,
    onTranslateClicked: (BatchTranslateAction) -> Unit,
) {
    val options = listOf(
        BatchTranslateAction.NEXT_1_CHAPTER to pluralStringResource(MR.plurals.batch_translate_amount, 1, 1),
        BatchTranslateAction.NEXT_5_CHAPTERS to pluralStringResource(MR.plurals.batch_translate_amount, 5, 5),
        BatchTranslateAction.NEXT_10_CHAPTERS to pluralStringResource(MR.plurals.batch_translate_amount, 10, 10),
        BatchTranslateAction.NEXT_25_CHAPTERS to pluralStringResource(MR.plurals.batch_translate_amount, 25, 25),
        BatchTranslateAction.UNREAD_CHAPTERS to stringResource(MR.strings.download_unread),
        BatchTranslateAction.BOOKMARKED_CHAPTERS to stringResource(MR.strings.download_bookmarked),
        BatchTranslateAction.ALL_CHAPTERS to stringResource(MR.strings.batch_translate_all),
    )

    options.forEach { (action, label) ->
        DropdownMenuItem(
            text = { Text(text = label) },
            onClick = {
                onTranslateClicked(action)
                onDismissRequest()
            },
        )
    }
}
