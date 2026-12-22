package mihon.source.aidoku

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class AixUpgradeRecoveryTest {

    private fun zipFor(version: Int): ByteArray {
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        return AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.recovery","name":"Recovery Source","version":$version,"languages":["en"]}}"""
                        .toByteArray(),
                "Payload/main.wasm" to validWasm,
            ),
        )
    }

    private class Fixture(tempDir: File) {
        val rootDir = File(tempDir, "aix_sources")
        val cacheDir = File(tempDir, "aix_inline")
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val prefsMap = ConcurrentHashMap<String, android.content.SharedPreferences>()
        val httpClient = OkHttpClient()
        val context = mockk<android.content.Context>(relaxed = true)
        val netHelper = mockk<NetworkHelper> { every { client } returns httpClient }

        fun manager(): AixSourceManager = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = cacheDir,
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = httpClient,
        )
    }

    @Test
    fun `restores backup when process dies after moving live package aside`(@TempDir tempDir: File) {
        val fixture = Fixture(tempDir)
        val first = fixture.manager()
        val installed = first.importFromStream(zipFor(1).inputStream())
        val pkgDir = File(fixture.rootDir, "pkg_${installed.sourceId}")
        val backup = File(fixture.rootDir, "bak_${installed.sourceId}_1")
        pkgDir.renameTo(backup) shouldBe true

        val reloaded = fixture.manager()
        reloaded.installedPackagesFlow.value.single().version shouldBe 1
        File(fixture.rootDir, "pkg_${installed.sourceId}").isDirectory shouldBe true
        backup.exists() shouldBe false
    }

    @Test
    fun `restores previous package when process dies after staging rename before registry write`(
        @TempDir tempDir: File,
    ) {
        val fixture = Fixture(tempDir)
        val first = fixture.manager()
        val installed = first.importFromStream(zipFor(1).inputStream())
        val pkgDir = File(fixture.rootDir, "pkg_${installed.sourceId}")
        val backup = File(fixture.rootDir, "bak_${installed.sourceId}_2")
        pkgDir.copyRecursively(backup, overwrite = true)

        val newStage = File(fixture.rootDir, "staging_new")
        newStage.mkdirs()
        zipFor(2).inputStream().use { AixArchiveExtractor.extractToStagingDir(it, newStage) }
        File(newStage, AixSourceManager.INSTALLED_SHA_FILE).writeText("new-sha-not-in-registry")
        pkgDir.deleteRecursively() shouldBe true
        newStage.renameTo(pkgDir) shouldBe true

        val reloaded = fixture.manager()
        reloaded.installedPackagesFlow.value.single().version shouldBe 1
        backup.exists() shouldBe false
        File(pkgDir, AixSourceManager.INSTALLED_SHA_FILE).isFile shouldBe true
    }

    @Test
    fun `keeps current package and removes stale backup when registry already points to new version`(
        @TempDir tempDir: File,
    ) {
        val fixture = Fixture(tempDir)
        val first = fixture.manager()
        val installed = first.importFromStream(zipFor(1).inputStream())
        val pkgDir = File(fixture.rootDir, "pkg_${installed.sourceId}")
        val v1Copy = File(tempDir, "v1-copy")
        pkgDir.copyRecursively(v1Copy, overwrite = true)

        val updated = first.importFromStream(zipFor(2).inputStream())
        updated.version shouldBe 2
        first.installedPackagesFlow.value shouldHaveSize 1
        val backup = File(fixture.rootDir, "bak_${installed.sourceId}_3")
        v1Copy.copyRecursively(backup, overwrite = true)

        val reloaded = fixture.manager()
        reloaded.installedPackagesFlow.value.single().version shouldBe 2
        backup.exists() shouldBe false
    }
}
