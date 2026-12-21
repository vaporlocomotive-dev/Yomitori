package eu.kanade.tachiyomi.data.track.hikka

import android.net.Uri
import androidx.core.net.toUri
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.hikka.dto.HKManga
import eu.kanade.tachiyomi.data.track.hikka.dto.HKMangaPagination
import eu.kanade.tachiyomi.data.track.hikka.dto.HKOAuth
import eu.kanade.tachiyomi.data.track.hikka.dto.HKRead
import eu.kanade.tachiyomi.data.track.hikka.dto.HKUser
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.DELETE
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.PUT
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import tachiyomi.domain.track.model.Track as DomainTrack

class HikkaApi(
    private val trackId: Long,
    baseClient: OkHttpClient,
    interceptor: HikkaInterceptor,
) {
    private val client = createHikkaClient(baseClient)
    suspend fun getCurrentUser(accessToken: String? = null): HKUser {
        return withIOContext {
            val request = Request.Builder()
                .url("${BASE_API_URL}/user/me")
                .apply {
                    if (accessToken != null) {
                        header("auth", accessToken)
                        header("accept", "application/json")
                    }
                }
                .get()
                .build()
            val callClient = if (accessToken != null) client else authClient
            with(json) {
                callClient.newCall(request)
                    .awaitSuccess()
                    .parseAs<HKUser>()
            }
        }
    }

    suspend fun accessToken(reference: String): HKOAuth {
        return withIOContext {
            with(json) {
                client.newCall(authTokenCreate(reference))
                    .awaitSuccess()
                    .parseAs<HKOAuth>()
            }
        }
    }

    suspend fun searchManga(query: String): List<TrackSearch> {
        return withIOContext {
            val url = "$BASE_API_URL/manga".toUri().buildUpon()
                .appendQueryParameter("page", "1")
                .appendQueryParameter("size", "50")
                .build()

            val payload = buildJsonObject {
                put("media_type", buildJsonArray { })
                put("status", buildJsonArray { })
                put("only_translated", false)
                put("magazines", buildJsonArray { })
                put("genres", buildJsonArray { })
                put(
                    "score",
                    buildJsonArray {
                        add(0)
                        add(10)
                    },
                )
                put("query", query)
                put(
                    "sort",
                    buildJsonArray {
                        add("score:desc")
                        add("scored_by:desc")
                    },
                )
            }

            with(json) {
                authClient.newCall(POST(url.toString(), body = payload.toString().toRequestBody(jsonMime)))
                    .awaitSuccess()
                    .parseAs<HKMangaPagination>()
                    .list
                    .map { it.toTrack(trackId) }
            }
        }
    }

    suspend fun getRead(track: Track): HKRead? {
        return withIOContext {
            val url = buildReadMangaUrl(extractMangaSlug(track.tracking_url))
            with(json) {
                try {
                    authClient.newCall(GET(url.toString()))
                        .awaitSuccess()
                        .parseAs<HKRead>()
                } catch (e: HttpException) {
                    if (e.code == 404) {
                        null
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    suspend fun getManga(track: Track): TrackSearch {
        return withIOContext {
            val url = buildMangaUrl(extractMangaSlug(track.tracking_url))

            with(json) {
                authClient.newCall(GET(url.toString()))
                    .awaitSuccess()
                    .parseAs<HKManga>()
                    .toTrack(trackId)
            }
        }
    }

    suspend fun deleteUserManga(track: DomainTrack) {
        return withIOContext {
            val url = buildReadMangaUrl(extractMangaSlug(track.remoteUrl))

            authClient.newCall(DELETE(url.toString()))
                .awaitSuccess()
        }
    }

    suspend fun addUserManga(track: Track): Track {
        return withIOContext {
            val url = buildReadMangaUrl(extractMangaSlug(track.tracking_url))

            var rereads = getRead(track)?.rereads ?: 0
            if (track.status == Hikka.REREADING && rereads == 0) {
                rereads = 1
            }

            val payload = buildJsonObject {
                put("note", "")
                put("chapters", track.last_chapter_read.toInt())
                put("volumes", 0)
                put("rereads", rereads)
                put("score", track.score.toInt())
                put("status", track.toApiStatus())
                put("start_date", if (track.started_reading_date > 0L) track.started_reading_date / 1000 else null)
                put("end_date", if (track.finished_reading_date > 0L) track.finished_reading_date / 1000 else null)
            }

            with(json) {
                authClient.newCall(PUT(url.toString(), body = payload.toString().toRequestBody(jsonMime)))
                    .awaitSuccess()
                    .parseAs<HKRead>()
                    .toTrack(trackId)
            }
        }
    }

    suspend fun updateUserManga(track: Track): Track = addUserManga(track)

    private val json: Json by injectLazy()
    private val authClient = client.newBuilder().addInterceptor(interceptor).build()

    fun consumePendingLogin(): Boolean = Companion.consumePendingLogin()

    companion object {
        const val BASE_API_URL = "https://api.hikka.io"
        const val BASE_URL = "https://hikka.io"
        private const val SCOPE = "readlist,read:user-details"
        private const val CLIENT_REFERENCE = BuildConfig.HIKKA_CLIENT_ID
        private const val CLIENT_SECRET = BuildConfig.HIKKA_CLIENT_SECRET

        private const val LOGIN_WINDOW_NANOS = 10L * 60L * 1_000_000_000L
        private const val MAX_SLUG_LENGTH = 256

        internal fun createHikkaClient(baseClient: OkHttpClient): OkHttpClient {
            return baseClient.newBuilder()
                .followSslRedirects(false)
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    if (!HikkaInterceptor.isAllowedHikkaApiUrl(request.url)) {
                        throw IOException("Refusing to send Hikka API request to untrusted URL")
                    }
                    chain.proceed(request)
                }
                .build()
        }

        internal fun extractMangaSlug(trackingUrl: String): String {
            if (trackingUrl.any(Char::isISOControl)) {
                throw IOException("Invalid Hikka tracking URL")
            }
            val parsed = trackingUrl.trim().toHttpUrlOrNull()
                ?: throw IOException("Invalid Hikka tracking URL")
            val hostAllowed = parsed.host.equals("hikka.io", ignoreCase = true) ||
                parsed.host.equals("www.hikka.io", ignoreCase = true)
            if (
                !parsed.isHttps ||
                !hostAllowed ||
                parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty()
            ) {
                throw IOException("Invalid Hikka tracking URL")
            }
            val segments = parsed.pathSegments.filter { it.isNotEmpty() }
            if (segments.size != 2 || !segments[0].equals("manga", ignoreCase = true)) {
                throw IOException("Invalid Hikka manga path")
            }
            val slug = segments[1]
            if (
                slug.isBlank() ||
                slug.length > MAX_SLUG_LENGTH ||
                slug == "." ||
                slug == ".." ||
                '/' in slug ||
                '\\' in slug ||
                '?' in slug ||
                '#' in slug ||
                slug.any(Char::isISOControl)
            ) {
                throw IOException("Invalid Hikka manga slug")
            }
            return slug
        }

        internal fun buildMangaUrl(slug: String): HttpUrl = BASE_API_URL.toHttpUrl()
            .newBuilder()
            .addPathSegment("manga")
            .addPathSegment(slug)
            .build()

        internal fun buildReadMangaUrl(slug: String): HttpUrl = BASE_API_URL.toHttpUrl()
            .newBuilder()
            .addPathSegment("read")
            .addPathSegment("manga")
            .addPathSegment(slug)
            .build()

        // shortcut: Hikka does not echo OAuth state; replace this gate if the provider adds state or PKCE.
        private val pendingLoginLock = Any()
        private var pendingLoginStartedAtNanos: Long? = null

        internal fun authUrlParameters(): Map<String, String> = authUrlParametersAt(System.nanoTime())

        internal fun authUrlParametersAt(nowNanos: Long): Map<String, String> {
            synchronized(pendingLoginLock) {
                pendingLoginStartedAtNanos = nowNanos
            }
            return linkedMapOf(
                "reference" to CLIENT_REFERENCE,
                "scope" to SCOPE,
            )
        }

        internal fun consumePendingLogin(): Boolean = consumePendingLoginAt(System.nanoTime())

        internal fun consumePendingLoginAt(nowNanos: Long): Boolean = synchronized(pendingLoginLock) {
            val startedAt = pendingLoginStartedAtNanos
            pendingLoginStartedAtNanos = null
            startedAt != null && nowNanos - startedAt in 0..LOGIN_WINDOW_NANOS
        }

        internal fun clearPendingLogin() {
            synchronized(pendingLoginLock) {
                pendingLoginStartedAtNanos = null
            }
        }

        fun authUrl(): Uri = "$BASE_URL/oauth".toUri().buildUpon().apply {
            authUrlParameters().forEach { (key, value) -> appendQueryParameter(key, value) }
        }.build()

        fun refreshTokenRequest(accessToken: String): Request {
            val headers = Headers.Builder()
                .add("auth", accessToken)
                .build()

            return GET("$BASE_API_URL/user/me", headers = headers) // Any request with auth
        }

        fun authTokenCreate(reference: String): Request {
            val payload = buildJsonObject {
                put("request_reference", reference)
                put("client_secret", CLIENT_SECRET)
            }
            return POST("$BASE_API_URL/auth/token", body = payload.toString().toRequestBody(jsonMime))
        }

        fun authTokenInfo(accessToken: String): Request {
            val headers = Headers.Builder()
                .add("auth", accessToken)
                .build()

            return GET("$BASE_API_URL/auth/token/info", headers = headers)
        }
    }
}
