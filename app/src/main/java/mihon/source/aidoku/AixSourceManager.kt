package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import logcat.LogPriority
import okhttp3.OkHttpClient
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal data class BundledAixAsset(
    val fileName: String,
    val openStream: () -> InputStream,
)

data class AixImportPreview(
    val aidokuId: String,
    val sourceId: Long,
    val name: String,
    val version: Int,
    val sha256: String,
    val existingPackage: AixInstalledPackage?,
)

class AixSourceManager internal constructor(
    private val context: Context,
    private val networkHelper: NetworkHelper,
    private val sourcePreferences: SourcePreferences,
    private val rootDir: File = File(context.filesDir, "aix_sources"),
    private val inlineCacheDir: File = File(context.cacheDir, "aix_inline"),
    private val prefsProvider: (String) -> SharedPreferences = { key ->
        context.getSharedPreferences(key, Context.MODE_PRIVATE)
    },
    private val canvasBackend: AidokuCanvasBackend = AndroidAidokuCanvasBackend(),
    private val baseHttpClient: OkHttpClient = networkHelper.client,
    private val bundledAssetsProvider: () -> List<BundledAixAsset> = { emptyList() },
) {
    constructor(
        context: Context,
        networkHelper: NetworkHelper,
        sourcePreferences: SourcePreferences,
    ) : this(
        context = context,
        networkHelper = networkHelper,
        sourcePreferences = sourcePreferences,
        rootDir = File(context.filesDir, "aix_sources"),
        bundledAssetsProvider = { listBundledAssets(context) },
    )
    private val lock = Any()
    private val sourcesById = LinkedHashMap<Long, AidokuHttpSource>()
    private val iconCache = ConcurrentHashMap<Long, ImageBitmap>()

    private val _installedPackagesFlow = MutableStateFlow<List<AixInstalledPackage>>(emptyList())
    val installedPackagesFlow: StateFlow<List<AixInstalledPackage>> = _installedPackagesFlow.asStateFlow()

    private val sourcesFlow = MutableStateFlow<List<AidokuHttpSource>>(emptyList())
    internal val installedSourcesFlow: StateFlow<List<AidokuHttpSource>> = sourcesFlow.asStateFlow()

    init {
        loadPersistedPackages()
    }

    fun getIconForSource(sourceId: Long): ImageBitmap? {
        iconCache[sourceId]?.let { return it }
        val pkg = synchronized(lock) { sourcesById[sourceId]?.pkg } ?: return null
        val iconFile = pkg.iconFile?.takeIf { it.isFile } ?: return null
        val expectedSha = pkg.sha256
        val bitmap = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(iconFile.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w !in 1..4096 || h !in 1..4096 || w.toLong() * h.toLong() > 16_000_000L) {
                return null
            }
            var sampleSize = 1
            while ((w / sampleSize) > 256 || (h / sampleSize) > 256) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(iconFile.absolutePath, opts)?.asImageBitmap()
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        } ?: return null
        synchronized(lock) {
            val currentSha = sourcesById[sourceId]?.pkg?.sha256
            if (currentSha == expectedSha) {
                iconCache[sourceId] = bitmap
            }
        }
        return bitmap
    }

    internal fun getSource(sourceId: Long): AidokuHttpSource? = synchronized(lock) { sourcesById[sourceId] }

    fun inspectFromUri(uri: Uri): AixImportPreview {
        val stream = openAixInputStream(uri)
        return stream.use(::inspectFromStream)
    }

    fun inspectFromStream(input: InputStream): AixImportPreview {
        ensureRootDirs()
        val inspectDir = File(rootDir, "inspect_${System.nanoTime()}")
        if (!inspectDir.mkdirs()) {
            throw IOException("Failed to create inspection directory: $inspectDir")
        }
        try {
            val extracted = AixArchiveExtractor.extractToStagingDir(input, inspectDir)
            val existingPkg = synchronized(lock) { sourcesById[extracted.sourceId]?.pkg }
            return AixImportPreview(
                aidokuId = extracted.aidokuId,
                sourceId = extracted.sourceId,
                name = extracted.manifest.info.name,
                version = extracted.manifest.info.version,
                sha256 = extracted.sha256,
                existingPackage = existingPkg,
            )
        } finally {
            inspectDir.deleteRecursively()
        }
    }

    fun importFromUri(
        uri: Uri,
        clearExistingPreferences: Boolean = false,
        expectedSha256: String? = null,
    ): AixInstalledPackage {
        val stream = openAixInputStream(uri)
        return stream.use { importFromStream(it, clearExistingPreferences, expectedSha256) }
    }

    private fun openAixInputStream(uri: Uri): InputStream {
        if (!AixUriPolicy.isAllowedAixSourceUri(context, uri)) {
            throw IOException("Refusing unsafe .aix URI")
        }
        val scheme = runCatching { uri.scheme }.getOrNull()
        return if (scheme.equals("file", ignoreCase = true)) {
            openFileInputStreamNoFollow(uri.path)
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to open .aix stream")
        }
    }

    fun importFromStream(
        input: InputStream,
        clearExistingPreferences: Boolean = false,
        expectedSha256: String? = null,
    ): AixInstalledPackage {
        synchronized(lock) {
            return importFromStreamLocked(
                input = input,
                clearExistingPreferences = clearExistingPreferences,
                expectedSha256 = expectedSha256,
                enableLanguage = true,
                seededBundledUpdate = null,
            )
        }
    }

    private fun importFromStreamLocked(
        input: InputStream,
        clearExistingPreferences: Boolean,
        expectedSha256: String?,
        enableLanguage: Boolean,
        seededBundledUpdate: Pair<String, String>?,
    ): AixInstalledPackage {
        ensureRootDirs()
        val stagingDir = File(rootDir, "staging_${System.nanoTime()}")
        if (!stagingDir.mkdirs()) {
            throw IOException("Failed to create staging directory: $stagingDir")
        }
        var stagedMoved = false
        var registryWritten = false
        var targetBackupDir: File? = null
        var targetDir: File? = null
        var targetSourceId: Long? = null
        var previousSource: AidokuHttpSource? = null
        var previousRecord: RegistryEntry? = null
        var previousRegistry = RegistryFile()

        try {
            val extracted = AixArchiveExtractor.extractToStagingDir(input, stagingDir)
            if (expectedSha256 != null && extracted.sha256 != expectedSha256) {
                throw AixValidationException("Package contents changed after confirmation")
            }
            targetSourceId = extracted.sourceId
            val targetName = "pkg_${extracted.sourceId}"
            val destDir = File(rootDir, targetName)
            targetDir = destDir
            val now = System.currentTimeMillis()
            val newPkg = AixInstalledPackage(
                aidokuId = extracted.aidokuId,
                sourceId = extracted.sourceId,
                directory = destDir,
                manifest = extracted.manifest,
                filters = extracted.filters,
                settings = extracted.settings,
                wasmFile = File(destDir, "main.wasm"),
                iconFile = extracted.iconFile?.let { File(destDir, "icon.png") },
                sha256 = extracted.sha256,
                installedAt = now,
                effectiveLang = extracted.effectiveLang,
                baseUrl = extracted.baseUrl,
            )

            previousRegistry = readRegistryFile()
            val records = previousRegistry.entries.toMutableList()
            previousRecord = records.firstOrNull { it.sourceId == extracted.sourceId }

            previousSource = sourcesById.remove(newPkg.sourceId)
            previousSource?.close()
            iconCache.remove(newPkg.sourceId)

            if (destDir.exists()) {
                val backup = File(rootDir, "bak_${extracted.sourceId}_${System.nanoTime()}")
                if (!destDir.renameTo(backup)) {
                    throw IOException("Failed to move existing package to backup before upgrade")
                }
                targetBackupDir = backup
            }

            File(stagingDir, INSTALLED_SHA_FILE).writeText(extracted.sha256, Charsets.UTF_8)
            if (!stagingDir.renameTo(destDir)) {
                throw IOException("Failed to activate staged package directory")
            }
            stagedMoved = true

            val newEntry = RegistryEntry(
                sourceId = newPkg.sourceId,
                aidokuId = newPkg.aidokuId,
                dirName = targetName,
                sha256 = newPkg.sha256,
                installedAt = now,
            )
            records.removeAll { it.sourceId == newPkg.sourceId }
            records.add(newEntry)
            val updatedSeeded = if (seededBundledUpdate != null) {
                previousRegistry.seededBundled + seededBundledUpdate
            } else {
                previousRegistry.seededBundled
            }
            writeRegistryAtomic(records, updatedSeeded)
            registryWritten = true

            if (clearExistingPreferences && previousRecord != null) {
                runCatching {
                    prefsProvider("source_${newPkg.sourceId}").edit().clear().apply()
                }
            }

            val source = createHttpSource(newPkg)
            sourcesById[newPkg.sourceId] = source

            // Explicit user import or fresh bundled seed auto-enables language & removes disabled entry
            if (enableLanguage) {
                enableImportedSource(newPkg.sourceId, newPkg.effectiveLang)
            }

            publishFlowsLocked()
            targetBackupDir?.deleteRecursively()
            return newPkg
        } catch (t: Throwable) {
            targetSourceId?.let { id ->
                runCatching { sourcesById.remove(id)?.close() }
                iconCache.remove(id)
            }
            val target = targetDir
            if (stagedMoved && target != null && target.exists()) {
                if (!target.deleteRecursively()) {
                    val displaced = File(rootDir, "staging_failed_${System.nanoTime()}")
                    if (target.renameTo(displaced)) {
                        displaced.deleteRecursively()
                    }
                }
            }
            val backup = targetBackupDir
            if (backup != null && target != null) {
                if (target.exists() && !target.deleteRecursively()) {
                    val displaced = File(rootDir, "staging_displaced_${System.nanoTime()}")
                    if (target.renameTo(displaced)) {
                        displaced.deleteRecursively()
                    }
                }
                if (backup.exists() && !target.exists()) {
                    if (!backup.renameTo(target)) {
                        logcat(LogPriority.ERROR, t) { "Failed to restore .aix backup during rollback" }
                    }
                } else if (backup.exists()) {
                    logcat(LogPriority.ERROR, t) { "Previous .aix backup retained because target path is occupied" }
                }
            }
            if (registryWritten) {
                runCatching { writeRegistryAtomic(previousRegistry.entries, previousRegistry.seededBundled) }
                    .onFailure { err -> logcat(LogPriority.ERROR, err) { "Failed to roll back .aix registry" } }
            }
            if (previousRecord != null && target != null) {
                runCatching {
                    val restored = AixArchiveExtractor.loadFromDirectory(target, previousRecord.sha256)
                    val pkg = toInstalledPackage(restored, target, previousRecord.installedAt)
                    sourcesById[pkg.sourceId] = createHttpSource(pkg)
                }.onFailure { err ->
                    logcat(LogPriority.ERROR, err) { "Failed to restore previous .aix package after import failure" }
                }
            }
            publishFlowsLocked()
            throw t
        } finally {
            if (!stagedMoved && stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
        }
    }

    fun uninstall(sourceId: Long): Boolean {
        synchronized(lock) {
            val removed = sourcesById.remove(sourceId) ?: return false
            removed.close()
            iconCache.remove(sourceId)

            val registry = readRegistryFile()
            val records = registry.entries.toMutableList()
            val entry = records.firstOrNull { it.sourceId == sourceId }
            records.removeAll { it.sourceId == sourceId }
            writeRegistryAtomic(records, registry.seededBundled)

            val pkgDir = resolveSafePackageDir(entry?.dirName ?: "pkg_$sourceId")
            if (pkgDir != null && pkgDir.exists()) {
                pkgDir.deleteRecursively()
            }

            // Clean source-specific preferences & disabled source entry
            runCatching {
                prefsProvider("source_$sourceId").edit().clear().apply()
            }
            runCatching {
                sourcePreferences.disabledSources.getAndSet { it - sourceId.toString() }
            }

            val pkgInlineDir = File(inlineCacheDir, sourceId.toString())
            if (pkgInlineDir.exists()) {
                pkgInlineDir.deleteRecursively()
            }
            if (sourcesById.isEmpty() && inlineCacheDir.exists()) {
                inlineCacheDir.deleteRecursively()
            }

            publishFlowsLocked()
            return true
        }
    }

    private fun enableImportedSource(sourceId: Long, effectiveLang: String) {
        sourcePreferences.enabledLanguages.getAndSet { current ->
            if (effectiveLang in current) current else current + effectiveLang
        }
        sourcePreferences.disabledSources.getAndSet { current ->
            current - sourceId.toString()
        }
    }

    private fun loadPersistedPackages() {
        synchronized(lock) {
            ensureRootDirs()
            val registry = readRegistryFile()
            reconcileInterruptedUpgradeBackups(registry.entries)
            cleanupStrayStagingDirs()
            val records = registry.entries
            for (entry in records) {
                val pkgDir = resolveSafePackageDir(entry.dirName)
                if (pkgDir == null || !pkgDir.isDirectory) {
                    logcat(LogPriority.WARN) { "Rejected or missing persisted .aix directory: ${entry.dirName}" }
                    continue
                }
                runCatching {
                    val loaded = AixArchiveExtractor.loadFromDirectory(pkgDir, entry.sha256)
                    val pkg = toInstalledPackage(loaded, pkgDir, entry.installedAt)
                    sourcesById[pkg.sourceId] = createHttpSource(pkg)
                }.onFailure { err ->
                    logcat(LogPriority.ERROR, err) { "Failed loading persisted .aix package ${entry.aidokuId}" }
                }
            }
            publishFlowsLocked()
            seedBundledPackagesLocked()
        }
    }

    private fun seedBundledPackagesLocked() {
        val bundledAssets = runCatching { bundledAssetsProvider() }.getOrElse { err ->
            logcat(LogPriority.ERROR, err) { "Failed to list bundled .aix assets" }
            return
        }
        if (bundledAssets.isEmpty()) return

        var registry = readRegistryFile()
        var records = registry.entries.toMutableList()
        var seeded = registry.seededBundled.toMutableMap()
        var registryDirty = false

        for (asset in bundledAssets) {
            runCatching {
                val assetSha256 = asset.openStream().use(::computeStreamSha256)
                val previouslySeededSha = seeded[asset.fileName]
                if (previouslySeededSha == assetSha256) {
                    return@runCatching
                }

                val preview = asset.openStream().use(::inspectFromStream)
                val existing = sourcesById[preview.sourceId]?.pkg
                val shouldInstall = when {
                    previouslySeededSha != null -> existing != null && existing.version < preview.version
                    existing != null -> existing.version < preview.version
                    else -> true
                }

                if (shouldInstall) {
                    if (registryDirty) {
                        writeRegistryAtomic(records, seeded)
                        registryDirty = false
                    }
                    asset.openStream().use { stream ->
                        importFromStreamLocked(
                            input = stream,
                            clearExistingPreferences = false,
                            expectedSha256 = assetSha256,
                            enableLanguage = existing == null,
                            seededBundledUpdate = asset.fileName to assetSha256,
                        )
                    }
                    registry = readRegistryFile()
                    records = registry.entries.toMutableList()
                    seeded = registry.seededBundled.toMutableMap()
                    registryDirty = false
                } else {
                    seeded[asset.fileName] = assetSha256
                    registryDirty = true
                }
            }.onFailure { err ->
                logcat(LogPriority.ERROR, err) { "Failed seeding bundled .aix asset ${asset.fileName}" }
            }
        }

        if (registryDirty) {
            runCatching { writeRegistryAtomic(records, seeded) }.onFailure { err ->
                logcat(LogPriority.ERROR, err) { "Failed persisting bundled .aix seed markers" }
            }
        }
    }

    private fun computeStreamSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun createHttpSource(pkg: AixInstalledPackage): AidokuHttpSource {
        return AidokuHttpSource(
            pkg = pkg,
            networkHelper = networkHelper,
            inlineCacheDir = File(inlineCacheDir, pkg.sourceId.toString()),
            prefsProvider = prefsProvider,
            canvasBackend = canvasBackend,
            baseHttpClient = baseHttpClient,
        )
    }

    private fun toInstalledPackage(
        extracted: AixExtractedArchive,
        dir: File,
        installedAt: Long,
    ): AixInstalledPackage {
        return AixInstalledPackage(
            aidokuId = extracted.aidokuId,
            sourceId = extracted.sourceId,
            directory = dir,
            manifest = extracted.manifest,
            filters = extracted.filters,
            settings = extracted.settings,
            wasmFile = extracted.wasmFile,
            iconFile = extracted.iconFile,
            sha256 = extracted.sha256,
            installedAt = installedAt,
            effectiveLang = extracted.effectiveLang,
            baseUrl = extracted.baseUrl,
        )
    }

    private fun publishFlowsLocked() {
        val list = sourcesById.values.toList()
        sourcesFlow.value = list
        _installedPackagesFlow.value = list.map { it.pkg }
    }

    private fun ensureRootDirs() {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
    }

    private fun reconcileInterruptedUpgradeBackups(records: List<RegistryEntry>) {
        val byId = records.associateBy { it.sourceId }
        val backups = rootDir.listFiles()
            ?.filter { it.isDirectory && BACKUP_DIR_REGEX.matches(it.name) }
            ?: return
        val groups = backups.groupBy { BACKUP_DIR_REGEX.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() }
        for ((sourceId, dirs) in groups) {
            val entry = sourceId?.let { byId[it] }
            if (entry == null) {
                dirs.forEach { it.deleteRecursively() }
                continue
            }
            val destDir = resolveSafePackageDir(entry.dirName)
            if (destDir == null) continue
            val destValid = isDirectoryForRegistryEntry(destDir, entry)
            if (destValid) {
                dirs.forEach { it.deleteRecursively() }
                continue
            }
            var restored = false
            for (backup in dirs.sortedByDescending { it.lastModified() }) {
                if (!backup.isDirectory) continue
                if (!isDirectoryForRegistryEntry(backup, entry)) continue
                if (destDir.exists()) {
                    val displaced = File(rootDir, "staging_displaced_${System.nanoTime()}")
                    if (!destDir.renameTo(displaced)) {
                        if (!destDir.deleteRecursively()) continue
                    } else {
                        displaced.deleteRecursively()
                    }
                }
                if (backup.renameTo(destDir)) {
                    restored = true
                    break
                }
            }
            if (restored) {
                dirs.forEach { if (it.exists()) it.deleteRecursively() }
            }
        }
    }

    private fun isDirectoryForRegistryEntry(dir: File, entry: RegistryEntry): Boolean {
        if (!dir.isDirectory) return false
        val installedSha = File(dir, INSTALLED_SHA_FILE).takeIf { it.isFile }?.let { file ->
            runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()
        }
        if (installedSha != null && installedSha != entry.sha256) return false
        return runCatching { AixArchiveExtractor.loadFromDirectory(dir, entry.sha256) }.isSuccess
    }

    private fun cleanupStrayStagingDirs() {
        rootDir.listFiles()?.forEach { child ->
            if (child.isDirectory &&
                (
                    child.name.startsWith(
                        "staging_",
                    ) || child.name.startsWith("inspect_")
                    )
            ) {
                child.deleteRecursively()
            }
        }
    }

    private fun readRegistryFile(): RegistryFile {
        val regFile = File(rootDir, REGISTRY_FILE)
        val tmpFile = File(rootDir, "$REGISTRY_FILE.tmp")
        val sourceFile = when {
            regFile.isFile -> regFile
            tmpFile.isFile -> tmpFile
            else -> return RegistryFile()
        }
        return runCatching {
            aixJson.decodeFromString<RegistryFile>(sourceFile.readText(Charsets.UTF_8))
        }.getOrElse { err ->
            logcat(LogPriority.ERROR, err) { "Failed to read .aix ${sourceFile.name}" }
            RegistryFile()
        }
    }

    private fun writeRegistryAtomic(
        entries: List<RegistryEntry>,
        seededBundled: Map<String, String>,
    ) {
        ensureRootDirs()
        val regFile = File(rootDir, REGISTRY_FILE)
        val tmpFile = File(rootDir, "$REGISTRY_FILE.tmp")
        val content = aixJson.encodeToString(
            RegistryFile.serializer(),
            RegistryFile(entries = entries, seededBundled = seededBundled),
        )
        FileOutputStream(tmpFile).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        try {
            Files.move(
                tmpFile.toPath(),
                regFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(
                tmpFile.toPath(),
                regFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    @Serializable
    private data class RegistryFile(
        val entries: List<RegistryEntry> = emptyList(),
        val seededBundled: Map<String, String> = emptyMap(),
    )

    @Serializable
    private data class RegistryEntry(
        val sourceId: Long,
        val aidokuId: String,
        val dirName: String,
        val sha256: String,
        val installedAt: Long,
    )

    private fun resolveSafePackageDir(dirName: String): File? {
        if (!SAFE_PKG_DIR_REGEX.matches(dirName)) return null
        val canonicalRoot = rootDir.canonicalFile
        val candidate = File(canonicalRoot, dirName).canonicalFile
        val prefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separatorChar
        return candidate.takeIf { it.path.startsWith(prefix) }
    }

    companion object {
        private const val REGISTRY_FILE = "registry.json"
        internal const val INSTALLED_SHA_FILE = "installed.sha256"
        private val SAFE_PKG_DIR_REGEX = Regex("^pkg_-?[0-9]+$")
        private val BACKUP_DIR_REGEX = Regex("^bak_(-?[0-9]+)_[0-9]+$")

        internal fun openFileInputStreamNoFollow(rawPath: String?): InputStream {
            val pathStr = rawPath?.takeIf { it.isNotBlank() && '\u0000' !in it }
                ?: throw IOException("Invalid .aix file path")
            return try {
                val path = Paths.get(pathStr)
                if (Files.isSymbolicLink(path)) {
                    throw IOException("Refusing symlink .aix file")
                }
                Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            } catch (e: IOException) {
                throw e
            } catch (e: SecurityException) {
                throw IOException("Unable to open .aix file", e)
            } catch (e: InvalidPathException) {
                throw IOException("Invalid .aix file path", e)
            } catch (e: UnsupportedOperationException) {
                throw IOException("Unable to open .aix file safely", e)
            }
        }

        internal const val BUNDLED_ASSETS_DIR = "bundled_aix"

        internal fun listBundledAssets(context: Context): List<BundledAixAsset> {
            val names = runCatching { context.assets.list(BUNDLED_ASSETS_DIR).orEmpty().toList() }
                .getOrDefault(emptyList())
                .filter { it.endsWith(".aix", ignoreCase = true) }
                .sorted()
            return names.map { fileName ->
                BundledAixAsset(
                    fileName = fileName,
                    openStream = { context.assets.open("$BUNDLED_ASSETS_DIR/$fileName") },
                )
            }
        }
    }
}
