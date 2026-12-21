package eu.kanade.tachiyomi.ui.main

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotificationEntryPolicyTest {
    @Test
    fun `only the private notification entry can dismiss notifications`() {
        assertTrue(isNotificationEntryComponent("app.example", "app.example.NotificationMainActivity"))
        assertFalse(isNotificationEntryComponent("app.example", "app.example.ui.main.MainActivity"))
        assertFalse(isNotificationEntryComponent("app.example", null))
    }
}
