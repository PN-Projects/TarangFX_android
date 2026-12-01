package com.pnprojects.tarangfx.update

import com.pnprojects.tarangfx.update.internal.GitHubReleaseSource
import com.pnprojects.tarangfx.update.internal.LatestRelease
import com.pnprojects.tarangfx.update.internal.OkHttpApkDownloader
import com.pnprojects.tarangfx.update.internal.ReleaseHostInterceptor
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

/** The GitHub client and the resumable downloader against a local MockWebServer. */
class NetworkTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).build()

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() = server.close()

    private fun source(c: OkHttpClient = client) =
        GitHubReleaseSource(c, "PN-Projects/TarangFX_android", "TarangFX-Android/1.0.0", apiBase = server.url("/").toString().trimEnd('/'))

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).body(body).build()

    private val latestJson = """
        {"tag_name":"v1.0.2","html_url":"https://github.com/PN-Projects/TarangFX_android/releases/tag/v1.0.2",
         "draft":false,"prerelease":false,"body":"* fix: a thing by @u in https://x",
         "assets":[
           {"name":"TarangFX-1.0.2-arm64-v8a.apk","browser_download_url":"https://github.com/a.apk","size":100,"digest":"sha256:${"a".repeat(64)}"},
           {"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/s.txt","size":10},
           {"name":"nourl.apk","size":5},
           {"name":"insecure.apk","browser_download_url":"http://github.com/x.apk","size":5},
           {"name":"empty.apk","browser_download_url":"https://github.com/e.apk","size":0}
         ]}
    """.trimIndent()

    @Test
    fun `latest release - request shape and parsing`() = runTest {
        server.enqueue(json(200, latestJson))
        val r = source().latest()
        val req = server.takeRequest()
        assertEquals("/repos/PN-Projects/TarangFX_android/releases/latest", req.url.encodedPath)
        assertEquals("application/vnd.github+json", req.headers["Accept"])
        assertEquals("TarangFX-Android/1.0.0", req.headers["User-Agent"])
        assertNull("no cookies are sent", req.headers["Cookie"])
        assertNull("no token ships in the app", req.headers["Authorization"])
        val rel = (r as Outcome.Ok).value!!
        assertEquals("v1.0.2", rel.tag)
        assertEquals(listOf("TarangFX-1.0.2-arm64-v8a.apk", "SHA256SUMS.txt"), rel.assets.map { it.name })
    }

    @Test
    fun `latest release - error mapping`() = runTest {
        server.enqueue(json(404, "{}"))
        assertEquals(Outcome.Ok(null), source().latest())
        server.enqueue(json(403, "{}"))
        val rate = (source().latest() as Outcome.Err).error
        assertTrue(rate is UpdateError.CheckFailed && rate.detail!!.contains("rate limit"))
        server.enqueue(json(500, "{}"))
        assertTrue((source().latest() as Outcome.Err).error is UpdateError.CheckFailed)
        server.enqueue(json(200, "x".repeat(512 * 1024 + 10)))
        assertTrue((source().latest() as Outcome.Err).error.detail!!.contains("larger"))
    }

    @Test
    fun `release metadata refuses drafts, pre-releases and garbage`() {
        assertTrue(LatestRelease.parse("not json") is Outcome.Err)
        assertTrue(LatestRelease.parse("[]") is Outcome.Err)
        assertTrue(LatestRelease.parse(latestJson.replace("\"prerelease\":false", "\"prerelease\":true")) is Outcome.Err)
        assertTrue(LatestRelease.parse(latestJson.replace("\"draft\":false", "\"draft\":true")) is Outcome.Err)
        assertTrue(LatestRelease.parse(latestJson.replace("https://github.com/PN-Projects", "http://github.com/PN-Projects")) is Outcome.Err)
    }

    @Test
    fun `unknown host maps to NoNetwork`() = runTest {
        val r = GitHubReleaseSource(client, "a/b", "ua", apiBase = "https://no-such-host.invalid").latest()
        assertTrue((r as Outcome.Err).error is UpdateError.NoNetwork)
    }

    @Test
    fun `interceptor blocks http and foreign hosts before any request is sent`() = runTest {
        val guarded = OkHttpClient.Builder().addNetworkInterceptor(ReleaseHostInterceptor()).build()
        server.enqueue(json(200, latestJson))
        val r = source(guarded).latest()
        assertTrue(r is Outcome.Err)
        assertEquals("nothing reached the server", 0, server.requestCount)
        // Even an HTTPS-looking allow-list that permits the host still refuses plain HTTP.
        val httpOnly = OkHttpClient.Builder().addNetworkInterceptor(ReleaseHostInterceptor { true }).build()
        assertTrue(source(httpOnly).latest() is Outcome.Err)
        assertEquals(0, server.requestCount)
    }

    // ------------------------------------------------------------------------- downloader
    private val payload = ByteArray(200_000) { (it * 31 + 7).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun bytes(code: Int, b: ByteArray, contentRange: String? = null) = MockResponse.Builder().code(code)
        .body(Buffer().write(b)).apply { if (contentRange != null) setHeader("Content-Range", contentRange) }.build()

    @Test
    fun `downloader - full download returns the file's SHA-256`() = runTest {
        server.enqueue(bytes(200, payload))
        val f = tmp.newFile("a.apk.part").apply { delete() }
        var last = 0L
        val r = OkHttpApkDownloader(client).download(server.url("/a.apk").toString(), f, payload.size.toLong()) { last = it }
        assertEquals(Outcome.Ok(sha(payload)), r)
        assertEquals(payload.size.toLong(), last)
        assertTrue(f.readBytes().contentEquals(payload))
    }

    @Test
    fun `downloader - resumes with a Range request and appends`() = runTest {
        val f = tmp.newFile("b.apk.part").apply { writeBytes(payload.copyOfRange(0, 50_000)) }
        server.enqueue(bytes(206, payload.copyOfRange(50_000, payload.size), "bytes 50000-${payload.size - 1}/${payload.size}"))
        val r = OkHttpApkDownloader(client).download(server.url("/b.apk").toString(), f, payload.size.toLong()) {}
        assertEquals("bytes=50000-", server.takeRequest().headers["Range"])
        assertEquals(Outcome.Ok(sha(payload)), r)
    }

    @Test
    fun `downloader - a 200 to a Range request starts over`() = runTest {
        val f = tmp.newFile("c.apk.part").apply { writeBytes(ByteArray(1_000) { 9 }) }
        server.enqueue(bytes(200, payload))
        assertEquals(Outcome.Ok(sha(payload)), OkHttpApkDownloader(client).download(server.url("/c").toString(), f, payload.size.toLong()) {})
    }

    @Test
    fun `downloader - 416 restarts once from zero`() = runTest {
        val f = tmp.newFile("d.apk.part").apply { writeBytes(ByteArray(10) { 1 }) }
        server.enqueue(MockResponse.Builder().code(416).build())
        server.enqueue(bytes(200, payload))
        assertEquals(Outcome.Ok(sha(payload)), OkHttpApkDownloader(client).download(server.url("/d").toString(), f, payload.size.toLong()) {})
        assertEquals("bytes=10-", server.takeRequest().headers["Range"])
        assertNull("restart asks for the whole file", server.takeRequest().headers["Range"])
    }

    @Test
    fun `downloader - mismatched Content-Range, too many or too few bytes all fail`() = runTest {
        val dl = OkHttpApkDownloader(client)
        val f1 = tmp.newFile("e.part").apply { writeBytes(payload.copyOfRange(0, 100)) }
        server.enqueue(bytes(206, payload.copyOfRange(200, payload.size), "bytes 200-${payload.size - 1}/${payload.size}"))
        assertTrue(dl.download(server.url("/e").toString(), f1, payload.size.toLong()) {} is Outcome.Err)

        val f2 = tmp.newFile("f.part").apply { delete() }
        server.enqueue(bytes(200, payload + ByteArray(10)))
        assertTrue("too many bytes", dl.download(server.url("/f").toString(), f2, payload.size.toLong()) {} is Outcome.Err)

        val f3 = tmp.newFile("g.part").apply { delete() }
        server.enqueue(bytes(200, payload.copyOfRange(0, 1_000)))
        assertTrue("too few bytes", dl.download(server.url("/g").toString(), f3, payload.size.toLong()) {} is Outcome.Err)
    }

    @Test
    fun `downloader - a complete file is not re-requested and implausible sizes never request`() = runTest {
        val dl = OkHttpApkDownloader(client)
        val f = tmp.newFile("h.part").apply { writeBytes(payload) }
        assertEquals(Outcome.Ok(sha(payload)), dl.download(server.url("/h").toString(), f, payload.size.toLong()) {})
        assertTrue(dl.download(server.url("/i").toString(), tmp.newFile("i.part"), 0) {} is Outcome.Err)
        assertTrue(dl.download(server.url("/j").toString(), tmp.newFile("j.part"), 301L * 1024 * 1024) {} is Outcome.Err)
        assertEquals(0, server.requestCount)
        assertFalse(tmp.root.resolve("i.part").length() > 0)
    }
}
