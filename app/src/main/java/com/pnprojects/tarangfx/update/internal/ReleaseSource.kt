package com.pnprojects.tarangfx.update.internal

import com.pnprojects.tarangfx.update.Outcome
import com.pnprojects.tarangfx.update.UpdateError
import com.pnprojects.tarangfx.update.flatMap
import com.pnprojects.tarangfx.update.outcomeOf
import com.pnprojects.tarangfx.update.rules.GitHubHosts
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * SECURITY: added as a NETWORK interceptor, so it sees every hop, including redirects from
 * github.com to the asset CDN. Anything that is not HTTPS on a GitHub release host is refused
 * before a single byte is sent.
 */
internal class ReleaseHostInterceptor(
    private val allowed: (String) -> Boolean = GitHubHosts::isReleaseHost,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps || !allowed(url.host)) throw IOException("Blocked update host: ${url.host}")
        return chain.proceed(chain.request())
    }
}

internal class HttpStatusException(val code: Int) : IOException("HTTP $code")

/** Suspends on an OkHttp call; cancelling the coroutine cancels the call and closes late responses. */
internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }
    })
}

internal fun updateErrorOf(e: Throwable, orElse: (String) -> UpdateError): UpdateError = when (e) {
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> UpdateError.NoNetwork(e.javaClass.simpleName)
    is InterruptedIOException -> UpdateError.NoNetwork("timed out")
    is HttpStatusException -> orElse(if (e.code == 403 || e.code == 429) "GitHub rate limit (HTTP ${e.code})" else "HTTP ${e.code}")
    else -> orElse(e.message?.take(200) ?: e.javaClass.simpleName)
}

/** The parts of /releases/latest the updater uses. */
internal data class LatestRelease(val tag: String, val pageUrl: String, val notes: String, val assets: List<Asset>) {
    data class Asset(val name: String, val url: String, val size: Long, val digest: String?)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Refuses drafts and pre-releases; drops assets without a name, an HTTPS URL or a positive size. O(n). */
        fun parse(text: String): Outcome<LatestRelease, UpdateError> {
            val root = try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (e: SerializationException) {
                return Outcome.Err(UpdateError.CheckFailed("metadata unreadable"))
            } catch (e: IllegalArgumentException) {
                return Outcome.Err(UpdateError.CheckFailed("metadata unreadable"))
            } ?: return Outcome.Err(UpdateError.CheckFailed("metadata is not an object"))

            fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val tag = root.str("tag_name")?.takeIf { it.isNotBlank() }
            val page = root.str("html_url")?.takeIf { it.startsWith("https://") }
            val preRelease = (root["draft"] as? JsonPrimitive)?.booleanOrNull == true ||
                (root["prerelease"] as? JsonPrimitive)?.booleanOrNull == true
            if (tag == null || page == null || preRelease) return Outcome.Err(UpdateError.CheckFailed("unusable release"))
            val assets = (root["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { a ->
                val name = a.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = a.str("browser_download_url")?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
                val size = (a["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
                Asset(name, url, size, a.str("digest"))
            }
            return Outcome.Ok(LatestRelease(tag, page, root.str("body").orEmpty().take(4_000), assets))
        }
    }
}

internal interface ReleaseSource {
    /** Ok(null) means the repository has no release yet (HTTP 404). */
    suspend fun latest(): Outcome<LatestRelease?, UpdateError>

    /** Small text files such as SHA256SUMS.txt. */
    suspend fun text(url: String): Outcome<String, UpdateError>
}

internal class GitHubReleaseSource(
    private val client: OkHttpClient,
    private val repo: String,
    /** e.g. "TarangFX-Android/1.2.0": names only the app and version, nothing personal. */
    private val userAgent: String,
    private val apiBase: String = "https://api.github.com",
) : ReleaseSource {

    override suspend fun latest(): Outcome<LatestRelease?, UpdateError> =
        fetch("$apiBase/repos/$repo/releases/latest", MAX_METADATA_BYTES, allowNotFound = true)
            .flatMap { body -> if (body == null) Outcome.Ok(null) else LatestRelease.parse(body) }

    override suspend fun text(url: String): Outcome<String, UpdateError> =
        fetch(url, MAX_CHECKSUMS_BYTES, allowNotFound = false)
            .flatMap { body -> body?.let { Outcome.Ok(it) } ?: Outcome.Err(UpdateError.VerifyFailed("checksum list missing")) }

    private suspend fun fetch(url: String, limit: Long, allowNotFound: Boolean): Outcome<String?, UpdateError> =
        outcomeOf({ updateErrorOf(it) { d -> UpdateError.CheckFailed(d) } }) {
            val request = Request.Builder().url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", userAgent)
                .build()
            client.newCall(request).awaitResponse().use { r ->
                when {
                    r.code == 404 && allowNotFound -> null
                    !r.isSuccessful -> throw HttpStatusException(r.code)
                    else -> runInterruptible {
                        val source = r.body.source()
                        // Buffers at most limit + 1 bytes, so an oversized body never fills memory.
                        if (source.request(limit + 1)) throw IOException("response larger than $limit bytes")
                        Buffer().also { source.readAll(it) }.readUtf8()
                    }
                }
            }
        }

    companion object {
        const val MAX_METADATA_BYTES = 512L * 1024
        const val MAX_CHECKSUMS_BYTES = 64L * 1024
    }
}
