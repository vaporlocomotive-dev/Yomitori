package mihon.translation

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationEntryManifestTest {
    @Test
    fun notificationAliasIsPrivateAndTargetsMainActivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val alias = ComponentName(context.packageName, "${context.packageName}.NotificationMainActivity")

        @Suppress("DEPRECATION")
        val info = context.packageManager.getActivityInfo(alias, PackageManager.GET_META_DATA)
        assertFalse(info.exported)
        assertEquals("eu.kanade.tachiyomi.ui.main.MainActivity", info.targetActivity)
    }
}
