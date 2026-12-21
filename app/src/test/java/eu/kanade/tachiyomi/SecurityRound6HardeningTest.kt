package eu.kanade.tachiyomi

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.track.bangumi.BangumiApi
import eu.kanade.tachiyomi.data.track.kitsu.KitsuApi
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import mihon.source.aidoku.AixSourceManager
import mihon.source.aidoku.AixUriPolicy
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SecurityRound6HardeningTest {

    @Test
    fun `AixSourceManager openFileInputStreamNoFollow rejects symlink and invalid paths`() {
        val tempRoot = Files.createTempDirectory("aix_nofollow_test_").toFile()
        try {
            val regular = File(tempRoot, "sample.aix").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
            val symlink = File(tempRoot, "link.aix")
            Files.createSymbolicLink(symlink.toPath(), regular.toPath())

            AixSourceManager.openFileInputStreamNoFollow(regular.absolutePath).use { stream ->
                stream.readBytes().contentEquals(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) shouldBe true
            }

            shouldThrow<IOException> {
                AixSourceManager.openFileInputStreamNoFollow(symlink.absolutePath)
            }
            shouldThrow<IOException> {
                AixSourceManager.openFileInputStreamNoFollow(null)
            }
            shouldThrow<IOException> {
                AixSourceManager.openFileInputStreamNoFollow("   ")
            }
            shouldThrow<IOException> {
                AixSourceManager.openFileInputStreamNoFollow("${regular.absolutePath}\u0000.aix")
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `AixUriPolicy isAllowedAixSourceUri enforces SAF content and safe file boundaries`() {
        val tempRoot = Files.createTempDirectory("aix_uri_policy_test_").toFile()
        try {
            val appDataDir = File(tempRoot, "app_data").apply { mkdirs() }
            val appPrivateAix = File(appDataDir, "private.aix").apply { writeText("secret") }
            val publicDir = File(tempRoot, "public").apply { mkdirs() }
            val publicAix = File(publicDir, "ok.aix").apply { writeText("ok") }
            val symlinkAix = File(publicDir, "evil.aix")
            Files.createSymbolicLink(symlinkAix.toPath(), appPrivateAix.toPath())

            val context = mockk<Context>(relaxed = true)
            every { context.packageName } returns "app.yomitori.yakuyomi"
            every { context.dataDir } returns appDataDir
            every { context.filesDir } returns File(appDataDir, "files")
            every { context.cacheDir } returns File(appDataDir, "cache")
            every { context.noBackupFilesDir } returns File(appDataDir, "no_backup")
            every { context.codeCacheDir } returns File(appDataDir, "code_cache")
            every { context.getExternalFilesDirs(null) } returns emptyArray()
            every { context.externalCacheDirs } returns emptyArray()

            fun mockUri(scheme: String, authority: String? = null, path: String? = null): Uri {
                return mockk<Uri>().apply {
                    every { this@apply.scheme } returns scheme
                    every { this@apply.authority } returns authority
                    every { this@apply.path } returns path
                }
            }

            // External SAF document URI (no .aix path suffix) is allowed for picker/import flow
            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("content", "com.android.externalstorage.documents", "/document/1234"),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { AixUriPolicy.ProviderOwnership("com.android.externalstorage", 10020) },
            ) shouldBe true

            // Own FileProvider and same-UID providers are rejected
            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("content", "app.yomitori.yakuyomi.provider", "/files/a.aix"),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { AixUriPolicy.ProviderOwnership("app.yomitori.yakuyomi", 10001) },
            ) shouldBe false

            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("content", "custom.same.uid", "/doc/a.aix"),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { AixUriPolicy.ProviderOwnership("other.pkg", 10001) },
            ) shouldBe false

            // Sensitive system providers are rejected
            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("content", "contacts", "/people/1"),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { null },
            ) shouldBe false

            // Public regular .aix file is allowed; private dir, non-.aix, and symlink .aix files are rejected
            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("file", null, publicAix.absolutePath),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { null },
            ) shouldBe true

            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("file", null, appPrivateAix.absolutePath),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { null },
            ) shouldBe false

            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("file", null, symlinkAix.absolutePath),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { null },
            ) shouldBe false

            AixUriPolicy.isAllowedAixSourceUri(
                context = context,
                uri = mockUri("https", "example.invalid", "/source.aix"),
                myUidProvider = { 10001 },
                providerOwnershipResolver = { null },
            ) shouldBe false
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `BangumiApi buildUserCollectionUrl validates and encodes username segment`() {
        val valid = BangumiApi.buildUserCollectionUrl("alice_01", 42L)
        valid.toString() shouldBe "https://api.bgm.tv/v0/users/alice_01/collections/42"

        val dash = BangumiApi.buildUserCollectionUrl("-", 99L)
        dash.toString() shouldBe "https://api.bgm.tv/v0/users/-/collections/99"

        val invalidUsernames = listOf(
            "",
            "   ",
            ".",
            "..",
            "../me",
            "alice/admin",
            "alice\\admin",
            "alice?role=admin",
            "alice#frag",
            "alice\r\nX-Injected: 1",
        )
        for (bad in invalidUsernames) {
            shouldThrow<IOException> {
                BangumiApi.buildUserCollectionUrl(bad, 42L)
            }
        }
    }

    @Test
    fun `KitsuApi buildFindLibMangaUrl encodes userId and prevents parameter injection`() {
        val clean = KitsuApi.buildFindLibMangaUrl(123L, "456")
        clean.queryParameter("filter[manga_id]") shouldBe "123"
        clean.queryParameter("filter[user_id]") shouldBe "456"
        clean.queryParameter("include") shouldBe "manga"

        val injected = KitsuApi.buildFindLibMangaUrl(123L, "456&filter[admin]=true#frag")
        injected.queryParameter("filter[user_id]") shouldBe "456&filter[admin]=true#frag"
        injected.queryParameter("filter[admin]") shouldBe null
        injected.fragment shouldBe null

        shouldThrow<IOException> {
            KitsuApi.buildFindLibMangaUrl(123L, "   ")
        }
        shouldThrow<IOException> {
            KitsuApi.buildFindLibMangaUrl(123L, "456\n789")
        }
    }
}
