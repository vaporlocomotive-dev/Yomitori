package eu.kanade.tachiyomi.data.track.komga

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.io.IOException

class KomgaApi(
    private val trackId: Long,
    private val client: OkHttpClient,
) {

    private val headers: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", "Yakuyomi v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
            .build()
    }

    private val json: Json by injectLazy()

    suspend fun getTrackSearch(url: String): TrackSearch =
        withIOContext {
            try {
                val validatedHttpUrl = requireValidKomgaUrl(url)
                val validatedUrl = validatedHttpUrl.toString().trimEnd('/')
                val track = with(json) {
                    if (isReadListApiUrl(validatedHttpUrl)) {
                        client.newCall(GET(validatedHttpUrl, headers))
                            .awaitSuccess()
                            .parseAs<ReadListDto>()
                            .toTrack()
                    } else {
                        client.newCall(GET(validatedHttpUrl, headers))
                            .awaitSuccess()
                            .parseAs<SeriesDto>()
                            .toTrack()
                    }
                }

                val progress = client
                    .newCall(
                        GET(
                            buildReadProgressUrl(validatedHttpUrl),
                            headers,
                        ),
                    )
                    .awaitSuccess().let {
                        with(json) {
                            if (isSeriesApiUrl(validatedHttpUrl)) {
                                it.parseAs<ReadProgressV2Dto>()
                            } else {
                                it.parseAs<ReadProgressDto>().toV2()
                            }
                        }
                    }

                track.apply {
                    cover_url = buildThumbnailUrl(validatedHttpUrl).toString()
                    tracking_url = validatedUrl
                    total_chapters = progress.maxNumberSort.toLong()
                    status = when (progress.booksCount) {
                        progress.booksUnreadCount -> Komga.UNREAD
                        progress.booksReadCount -> Komga.COMPLETED
                        else -> Komga.READING
                    }
                    last_chapter_read = progress.lastReadContinuousNumberSort
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Could not get item: ${redactUrl(url)}" }
                throw e
            }
        }

    suspend fun updateProgress(track: Track): Track {
        val validatedHttpUrl = requireValidKomgaUrl(track.tracking_url)
        val validatedUrl = validatedHttpUrl.toString().trimEnd('/')
        val payload = if (isSeriesApiUrl(validatedHttpUrl)) {
            json.encodeToString(ReadProgressUpdateV2Dto(track.last_chapter_read))
        } else {
            json.encodeToString(ReadProgressUpdateDto(track.last_chapter_read.toInt()))
        }
        client.newCall(
            Request.Builder()
                .url(buildReadProgressUrl(validatedHttpUrl))
                .headers(headers)
                .put(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        )
            .awaitSuccess()
        return getTrackSearch(validatedUrl)
    }

    private fun SeriesDto.toTrack(): TrackSearch = TrackSearch.create(trackId).also {
        it.title = metadata.title
        it.summary = metadata.summary
        it.publishing_status = metadata.status
    }

    private fun ReadListDto.toTrack(): TrackSearch = TrackSearch.create(trackId).also {
        it.title = name
    }

    companion object {
        internal fun requireValidKomgaUrl(rawUrl: String): HttpUrl {
            if (rawUrl.any(Char::isISOControl)) {
                throw IOException("Invalid Komga URL")
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                throw IOException("Invalid Komga URL")
            }
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IOException("Invalid Komga URL")
            if (
                (parsed.scheme != "http" && parsed.scheme != "https") ||
                parsed.host.isBlank() ||
                parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty() ||
                parsed.encodedQuery != null ||
                parsed.fragment != null
            ) {
                throw IOException("Invalid Komga URL")
            }
            val segments = parsed.pathSegments.filter { it.isNotEmpty() }
            if (segments.isEmpty()) {
                throw IOException("Invalid Komga URL")
            }
            return HttpUrl.Builder()
                .scheme(parsed.scheme)
                .host(parsed.host)
                .port(parsed.port)
                .apply {
                    segments.forEach { addPathSegment(it) }
                }
                .build()
        }

        internal fun isReadListApiUrl(url: HttpUrl): Boolean =
            findPathSequenceIndex(url.pathSegments.filter { it.isNotEmpty() }, listOf("api", "v1", "readlists")) >= 0

        internal fun isSeriesApiUrl(url: HttpUrl): Boolean {
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            val idx = findPathSequenceIndex(segments, listOf("api", "v1", "series"))
            return idx >= 0 && idx + 3 < segments.size
        }

        internal fun buildReadProgressUrl(url: HttpUrl): HttpUrl {
            val segments = url.pathSegments.filter { it.isNotEmpty() }.toMutableList()
            val idx = findPathSequenceIndex(segments, listOf("api", "v1", "series"))
            if (idx >= 0 && idx + 3 < segments.size) {
                segments[idx + 1] = "v2"
            }
            return HttpUrl.Builder()
                .scheme(url.scheme)
                .host(url.host)
                .port(url.port)
                .apply {
                    segments.forEach { addPathSegment(it) }
                    addPathSegment("read-progress")
                    addPathSegment("tachiyomi")
                }
                .build()
        }

        internal fun buildThumbnailUrl(url: HttpUrl): HttpUrl {
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            return HttpUrl.Builder()
                .scheme(url.scheme)
                .host(url.host)
                .port(url.port)
                .apply {
                    segments.forEach { addPathSegment(it) }
                    addPathSegment("thumbnail")
                }
                .build()
        }

        private fun findPathSequenceIndex(segments: List<String>, sequence: List<String>): Int {
            if (segments.size < sequence.size) return -1
            for (i in 0..(segments.size - sequence.size)) {
                if (sequence.indices.all { offset -> segments[i + offset] == sequence[offset] }) {
                    return i
                }
            }
            return -1
        }

        internal fun redactUrl(rawUrl: String): String {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return "<invalid-url>"
            return parsed.newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }
    }
}
