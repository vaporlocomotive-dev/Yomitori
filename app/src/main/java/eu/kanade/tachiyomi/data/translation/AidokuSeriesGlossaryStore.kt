package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.AidokuGlossary
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent per-series [AidokuGlossary] store under `filesDir/aidoku-glossaries/<ownerSha256>.json`.
 *
 * Concurrent pages in the same series share the cached [AidokuGlossary] instance (whose mutating
 * and serializing methods are `@Synchronized`), so cross-page votes and ruby 2x-weight terms
 * accumulate consistently before atomic `.tmp` + rename persistence.
 */
internal class AidokuSeriesGlossaryStore(
    filesDir: File,
    private val onBeforePruneApply: (() -> Unit)? = null,
) {
    private val rootDir = File(filesDir, DIR_NAME)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val cache = ConcurrentHashMap<String, AidokuGlossary>()
    private val invalidated = WeakHashMap<AidokuGlossary, Boolean>()

    private fun lockFor(ownerSha256: String): Mutex = locks.computeIfAbsent(ownerSha256) { Mutex() }

    private fun fileFor(ownerSha256: String): File = File(rootDir, "$ownerSha256.json")

    private fun markInvalidated(glossary: AidokuGlossary?) {
        if (glossary == null) return
        synchronized(invalidated) { invalidated[glossary] = true }
    }

    private fun isInvalidated(glossary: AidokuGlossary): Boolean =
        synchronized(invalidated) { invalidated.containsKey(glossary) }

    suspend fun get(key: MangaGlossaryKey): AidokuGlossary = withContext(Dispatchers.IO) {
        cache[key.ownerSha256]?.let { return@withContext it }
        lockFor(key.ownerSha256).withLock {
            cache[key.ownerSha256]?.let { return@withLock it }
            val loaded = loadLocked(key.ownerSha256)
            cache[key.ownerSha256] = loaded
            loaded
        }
    }

    suspend fun save(key: MangaGlossaryKey, glossary: AidokuGlossary) = withContext(Dispatchers.IO) {
        lockFor(key.ownerSha256).withLock {
            val current = cache[key.ownerSha256]
            if (isInvalidated(glossary) || (current != null && current !== glossary)) {
                return@withLock
            }
            cache.putIfAbsent(key.ownerSha256, glossary)

            var bytes: ByteArray? = null
            for (attempt in 0 until MAX_PRUNE_ATTEMPTS) {
                val (snapPages, snapEntries) = glossary.snapshotEntries()
                val mutableEntries = LinkedHashMap<String, StoredEntry>(snapEntries.size).apply {
                    for ((term, entry) in snapEntries) {
                        put(
                            term,
                            StoredEntry(
                                votes = LinkedHashMap(entry.votes),
                                lastPage = entry.lastPage,
                                pinned = entry.pinned,
                                hidden = entry.hidden,
                                display = entry.display,
                            ),
                        )
                    }
                }
                var encoded = JSON_CODEC.encodeToString(StoredGlossary(pages = snapPages, entries = mutableEntries))
                    .toByteArray(Charsets.UTF_8)
                val prunedKeys = ArrayList<String>()
                if (encoded.size > MAX_FILE_BYTES && mutableEntries.isNotEmpty()) {
                    val order = snapEntries.entries.sortedWith(
                        compareBy(
                            {
                                val e = it.value
                                if (e.votes.values.any { v -> v >= 2 } || e.pinned != null || e.hidden) 1 else 0
                            },
                            { it.value.lastPage },
                            { it.key },
                        ),
                    )
                    var cursor = 0
                    while (encoded.size > MAX_FILE_BYTES && cursor < order.size) {
                        val remaining = order.size - cursor
                        val dropCount = maxOf(1, remaining / 5)
                        val end = minOf(order.size, cursor + dropCount)
                        for (i in cursor until end) {
                            val dropped = order[i].key
                            mutableEntries.remove(dropped)
                            prunedKeys.add(dropped)
                        }
                        cursor = end
                        encoded = JSON_CODEC.encodeToString(StoredGlossary(pages = snapPages, entries = mutableEntries))
                            .toByteArray(Charsets.UTF_8)
                    }
                }
                if (encoded.size > MAX_FILE_BYTES) {
                    logcat(LogPriority.WARN) { "Skipping oversized Aidoku series glossary (${encoded.size} bytes)" }
                    return@withLock
                }
                if (prunedKeys.isNotEmpty()) {
                    onBeforePruneApply?.invoke()
                    var keptModified = false
                    synchronized(glossary) {
                        for (dropped in prunedKeys) {
                            val snap = snapEntries[dropped] ?: continue
                            val live = glossary.entries[dropped] ?: continue
                            val promotedOrModified =
                                live.pinned != snap.pinned ||
                                    live.hidden != snap.hidden ||
                                    live.display != snap.display ||
                                    live.lastPage != snap.lastPage ||
                                    live.votes != snap.votes
                            if (promotedOrModified) {
                                keptModified = true
                            } else {
                                glossary.entries.remove(dropped)
                            }
                        }
                    }
                    if (keptModified) continue
                }
                bytes = encoded
                break
            }
            val payload = bytes
            if (payload == null) {
                logcat(LogPriority.WARN) {
                    "Skipping Aidoku series glossary save after repeated concurrent modifications"
                }
                return@withLock
            }
            if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
                throw IOException("Cannot create $rootDir")
            }
            val target = fileFor(key.ownerSha256)
            val tmp = File(rootDir, "${key.ownerSha256}.json.tmp")
            try {
                tmp.outputStream().use { out ->
                    out.write(payload)
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    if (target.exists() && !target.delete()) {
                        throw IOException("Cannot replace ${target.name}")
                    }
                    if (!tmp.renameTo(target)) {
                        throw IOException("Cannot rename ${tmp.name} to ${target.name}")
                    }
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    suspend fun clear(key: MangaGlossaryKey): Boolean = withContext(Dispatchers.IO) {
        lockFor(key.ownerSha256).withLock {
            markInvalidated(cache.remove(key.ownerSha256))
            val target = fileFor(key.ownerSha256)
            val tmp = File(rootDir, "${key.ownerSha256}.json.tmp")
            if (tmp.exists()) tmp.delete()
            !target.exists() || target.delete()
        }
    }

    suspend fun clearAll(): Unit = withContext(Dispatchers.IO) {
        val diskOwners = if (rootDir.isDirectory) {
            rootDir.listFiles()?.mapNotNull { child ->
                if (!child.isFile) return@mapNotNull null
                when {
                    child.name.endsWith(".json.tmp") -> child.name.removeSuffix(".json.tmp")
                    child.name.endsWith(".json") -> child.name.removeSuffix(".json")
                    else -> null
                }
            }.orEmpty()
        } else {
            emptyList()
        }
        val keys = (cache.keys + locks.keys + diskOwners).toSet()
        for (owner in keys) {
            lockFor(owner).withLock {
                markInvalidated(cache.remove(owner))
                val target = fileFor(owner)
                val tmp = File(rootDir, "$owner.json.tmp")
                if (tmp.exists()) tmp.delete()
                if (target.exists()) target.delete()
            }
        }
        if (rootDir.isDirectory) {
            rootDir.listFiles()?.forEach { child ->
                if (child.isFile && !child.name.endsWith(".json") && !child.name.endsWith(".json.tmp")) {
                    child.delete()
                }
            }
        }
    }

    private fun loadLocked(ownerSha256: String): AidokuGlossary {
        val file = fileFor(ownerSha256)
        if (!file.isFile) return AidokuGlossary()
        return try {
            val length = file.length()
            if (length <= 0L || length > MAX_FILE_BYTES) {
                logcat(LogPriority.WARN) { "Ignoring invalid Aidoku glossary size=$length; starting fresh" }
                return AidokuGlossary()
            }
            val stored = try {
                val raw = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(file.readBytes()))
                    .toString()
                JSON_CODEC.decodeFromString<StoredGlossary>(raw)
            } catch (e: kotlinx.serialization.SerializationException) {
                logcat(LogPriority.WARN, e) { "Corrupt Aidoku series glossary; starting fresh" }
                return AidokuGlossary()
            } catch (e: IllegalArgumentException) {
                logcat(LogPriority.WARN, e) { "Corrupt Aidoku series glossary; starting fresh" }
                return AidokuGlossary()
            } catch (e: CharacterCodingException) {
                logcat(LogPriority.WARN, e) { "Corrupt Aidoku series glossary; starting fresh" }
                return AidokuGlossary()
            }
            val entries = LinkedHashMap<String, AidokuGlossary.Entry>(stored.entries.size).apply {
                for ((term, entry) in stored.entries) {
                    put(
                        term,
                        AidokuGlossary.Entry(
                            votes = LinkedHashMap(entry.votes),
                            lastPage = entry.lastPage,
                            pinned = entry.pinned,
                            hidden = entry.hidden,
                            display = entry.display,
                        ),
                    )
                }
            }
            AidokuGlossary(entries, stored.pages)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        }
    }

    @Serializable
    private data class StoredGlossary(
        val pages: Int = 0,
        val entries: Map<String, StoredEntry> = emptyMap(),
    )

    @Serializable
    private data class StoredEntry(
        val votes: Map<String, Int> = emptyMap(),
        val lastPage: Int = 0,
        val pinned: String? = null,
        val hidden: Boolean = false,
        val display: String? = null,
    )

    companion object {
        const val DIR_NAME = "aidoku-glossaries"
        const val MAX_FILE_BYTES = 512 * 1024
        private const val MAX_PRUNE_ATTEMPTS = 8
        private val JSON_CODEC = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }
    }
}
