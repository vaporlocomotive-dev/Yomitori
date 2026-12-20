package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import li.joye.yakuyomi.engine.AidokuReadingDirection

/** Maps reader [ReadingMode] flags to Aidoku V2 S4 panel/band reading direction. */
internal object ReadingDirectionMapping {

    fun fromFlags(
        mangaReadingModeFlag: Int,
        defaultReadingModeFlag: Int,
    ): AidokuReadingDirection {
        val mangaMode = ReadingMode.fromPreference(mangaReadingModeFlag)
        val effective = if (mangaMode == ReadingMode.DEFAULT) {
            ReadingMode.fromPreference(defaultReadingModeFlag)
        } else {
            mangaMode
        }
        return when (effective) {
            ReadingMode.LEFT_TO_RIGHT,
            ReadingMode.DOUBLE_PAGE_LTR,
            -> AidokuReadingDirection.LEFT_TO_RIGHT
            ReadingMode.VERTICAL,
            ReadingMode.WEBTOON,
            ReadingMode.CONTINUOUS_VERTICAL,
            -> AidokuReadingDirection.TOP_TO_BOTTOM
            ReadingMode.RIGHT_TO_LEFT,
            ReadingMode.DOUBLE_PAGE_RTL,
            ReadingMode.DEFAULT,
            -> AidokuReadingDirection.RIGHT_TO_LEFT
        }
    }
}
