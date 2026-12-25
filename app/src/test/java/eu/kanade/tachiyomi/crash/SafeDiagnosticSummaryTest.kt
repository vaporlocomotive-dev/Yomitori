package eu.kanade.tachiyomi.crash

import eu.kanade.tachiyomi.util.safeCrashSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SafeDiagnosticSummaryTest {
    @Test
    fun `shareable summaries contain only fixed metadata`() {
        assertEquals(
            "App version: 1.0\nAndroid SDK: 35\nException reported: true\n" +
                "Raw logs, exception messages, and diagnostic attachments are excluded.\n",
            safeCrashSummary("1.0", 35, true),
        )
        assertEquals(
            "Current trace available: true\nPrevious trace available: false\n" +
                "Native crash record available: true\nRaw traces and tombstones are excluded.\n",
            safeTraceSummary(true, false, true),
        )
    }
}
