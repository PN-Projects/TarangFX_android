package com.pnprojects.tarangfx.update

import android.content.Intent
import com.pnprojects.tarangfx.update.internal.ApkDownloader
import com.pnprojects.tarangfx.update.internal.ApkIdentity
import com.pnprojects.tarangfx.update.internal.ApkInspector
import com.pnprojects.tarangfx.update.internal.DefaultAppUpdates
import com.pnprojects.tarangfx.update.internal.InstallGateway
import com.pnprojects.tarangfx.update.internal.InstallStatus
import com.pnprojects.tarangfx.update.internal.InstallStatusBus
import com.pnprojects.tarangfx.update.internal.LatestRelease
import com.pnprojects.tarangfx.update.internal.ReleaseSource
import com.pnprojects.tarangfx.update.internal.UpdateRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** The update state machine end to end, with fakes for GitHub, the downloader, PackageManager and the installer. */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultAppUpdatesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pkg = "com.pnprojects.tarangfx"
    private val build = AppBuildInfo("1.0.2", 10002, pkg, "PN-Projects/TarangFX_android")
    private val apkBytes = ByteArray(4_096) { (it % 251).toByte() }
    private val apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
    private val key = setOf("release-key")

    // ------------------------------------------------------------------ fakes
    private inner class FakeSource : ReleaseSource {
        var latest: Outcome<LatestRelease?, UpdateError> = Outcome.Ok(release("v1.0.3"))
        var sums: Outcome<String, UpdateError> = Outcome.Ok("$apkSha  TarangFX-1.0.3-arm64-v8a.apk\n")
        var latestCalls = 0
        override suspend fun latest() = latest.also { latestCalls++ }
        override suspend fun text(url: String) = sums
    }

    private inner class FakeDownloader : ApkDownloader {
        var calls = 0
        var bytes = apkBytes
        var gate: CompletableDeferred<Unit>? = null      // when set, writes half then waits (to test cancel)
        override suspend fun download(url: String, target: File, expectedSize: Long, onProgress: (Long) -> Unit): Outcome<String, UpdateError> {
            calls++
            gate?.let {
                target.writeBytes(bytes.copyOfRange(0, bytes.size / 2))
                onProgress(target.length())
                it.await()
            }
            target.writeBytes(bytes)
            onProgress(bytes.size.toLong())
            return Outcome.Ok(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
    }

    private inner class FakeInspector : ApkInspector {
        var apk: ApkIdentity? = ApkIdentity(pkg, 10003, key, key)
        var installed: ApkIdentity? = ApkIdentity(pkg, 10002, key, key)
        override fun inspect(apk: File) = this.apk
        override fun installed() = installed
    }

    private class FakeInstaller : InstallGateway {
        var allowed = true
        val installs = mutableListOf<File>()
        var abandoned = 0
        override fun canInstall() = allowed
        override fun permissionSettings() = Intent()
        override suspend fun install(apk: File): Outcome<Unit, UpdateError> { installs += apk; return Outcome.Ok(Unit) }
        override fun abandonStaleSessions() { abandoned++ }
    }

    private class FakePrefs : UpdatePrefs {
        val state = MutableStateFlow(UpdatePrefs.Prefs())
        override suspend fun read() = state.value
        override suspend fun write(transform: (UpdatePrefs.Prefs) -> UpdatePrefs.Prefs) { state.value = transform(state.value) }
        override val autoCheck = state.map { it.autoCheck }
    }

    private fun release(tag: String, page: String = "https://github.com/PN-Projects/TarangFX_android/releases/tag/$tag",
                        assets: List<LatestRelease.Asset>? = null): LatestRelease {
        val v = tag.removePrefix("v")
        return LatestRelease(tag, page, "## What's Changed\n* feat: new thing by @a in https://x\n", assets ?: listOf(
            LatestRelease.Asset("TarangFX-$v-arm64-v8a.apk", "https://github.com/$v.apk", apkBytes.size.toLong(), "sha256:$apkSha"),
            LatestRelease.Asset("SHA256SUMS.txt", "https://github.com/sums", 100, null),
        ))
    }

    private inner class Harness(val scope: TestScope) {
        val source = FakeSource()
        val downloader = FakeDownloader()
        val inspector = FakeInspector()
        val installer = FakeInstaller()
        val bus = InstallStatusBus()
        val prefs = FakePrefs()
        var clock = 1_000_000_000L
        val dir = tmp.newFolder()
        val prompts = mutableListOf<AppRelease>()
        val confirms = mutableListOf<Intent>()
        lateinit var updates: DefaultAppUpdates

        fun start(): Harness {
            val d = StandardTestDispatcher(scope.testScheduler)
            updates = DefaultAppUpdates(source, downloader, inspector, installer, bus, prefs, build, listOf("arm64-v8a"), dir,
                UpdateRuntime(now = { clock }, io = d, default = d, scope = scope.backgroundScope))
            // Collectors on an unconfined dispatcher see every event as it is sent.
            val un = UnconfinedTestDispatcher(scope.testScheduler)
            scope.backgroundScope.launch(un) { updates.prompts.collect { prompts += it } }
            scope.backgroundScope.launch(un) { updates.installConfirmations.collect { confirms += it } }
            scope.advanceUntilIdle()
            return this
        }

        val state get() = updates.state.value
    }

    private fun TestScope.harness() = Harness(this).start()

    // ------------------------------------------------------------------ checks
    @Test
    fun `automatic check honours the toggle and the 24 h interval, prompts once and records the time`() = runTest {
        val h = harness()
        h.prefs.state.value = UpdatePrefs.Prefs(autoCheck = false)
        h.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals(0, h.source.latestCalls)

        h.prefs.state.value = UpdatePrefs.Prefs(autoCheck = true)
        h.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals(1, h.source.latestCalls)
        assertTrue(h.state is UpdateState.Available)
        assertEquals(listOf("1.0.3"), h.prompts.map { it.version })
        assertEquals(h.clock, h.prefs.state.value.lastCheck)

        h.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals("not due again within 24 h", 1, h.source.latestCalls)
    }

    @Test
    fun `Later silences automatic prompts for that release but not manual ones, until it expires`() = runTest {
        val h = harness()
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.later(); advanceUntilIdle()
        assertEquals("1.0.3", h.prefs.state.value.snoozedVersion)

        h.prefs.state.value = h.prefs.state.value.copy(lastCheck = 0)
        h.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals("snoozed: no new prompt", 1, h.prompts.size)

        h.updates.checkNow(); advanceUntilIdle()
        assertEquals("manual check always prompts", 2, h.prompts.size)

        h.clock += 4L * 24 * 60 * 60 * 1000
        h.prefs.state.value = h.prefs.state.value.copy(lastCheck = 0)
        h.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals("snooze expired", 3, h.prompts.size)

        h.updates.reopenPrompt(); advanceUntilIdle()
        assertEquals(4, h.prompts.size)
    }

    @Test
    fun `same or older release is up to date, offline auto-check stays quiet, manual failure reports`() = runTest {
        val h = harness()
        h.source.latest = Outcome.Ok(release("v1.0.2"))
        h.updates.checkNow(); advanceUntilIdle()
        assertEquals(UpdateState.UpToDate("1.0.2"), h.state)

        val h2 = harness()
        h2.source.latest = Outcome.Err(UpdateError.NoNetwork("offline"))
        h2.updates.checkAutomatically(); advanceUntilIdle()
        assertEquals(UpdateState.Idle, h2.state)
        assertEquals("offline does not count as an attempt", 0L, h2.prefs.state.value.lastCheck)

        h2.updates.checkNow(); advanceUntilIdle()
        assertTrue(h2.state is UpdateState.Failed && (h2.state as UpdateState.Failed).error is UpdateError.NoNetwork)

        val h3 = harness()
        h3.source.latest = Outcome.Ok(null)   // repository has no release yet
        h3.updates.checkNow(); advanceUntilIdle()
        assertTrue(h3.state is UpdateState.UpToDate)
    }

    @Test
    fun `a non-GitHub release page URL is replaced with the canonical one`() = runTest {
        val h = harness()
        h.source.latest = Outcome.Ok(release("v1.0.3", page = "https://evil.example/phish"))
        h.updates.checkNow(); advanceUntilIdle()
        assertEquals(build.releasesPageUrl, h.state.release!!.pageUrl)
    }

    // ------------------------------------------------------------------ update flow
    @Test
    fun `happy path - download, verify, install, cancelled dialog, install again without re-download, success`() = runTest {
        val h = harness()
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.update(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
        assertEquals(1, h.downloader.calls)
        assertEquals(1, h.installer.installs.size)

        val confirm = Intent()
        h.bus.post(InstallStatus.NeedsConfirmation(confirm)); advanceUntilIdle()
        assertEquals(listOf(confirm), h.confirms)

        h.bus.post(InstallStatus.Aborted); advanceUntilIdle()
        assertTrue(h.state is UpdateState.ReadyToInstall)

        h.updates.update(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
        assertEquals("verified file reused", 1, h.downloader.calls)
        assertEquals(2, h.installer.installs.size)

        h.bus.post(InstallStatus.Success); advanceUntilIdle()
        assertEquals(UpdateState.Idle, h.state)
    }

    @Test
    fun `without install permission nothing downloads until the person allows it`() = runTest {
        val h = harness()
        h.installer.allowed = false
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.update(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.NeedsInstallPermission)
        assertEquals(0, h.downloader.calls)

        h.updates.onAppResumed(); advanceUntilIdle()
        assertTrue("still not allowed", h.state is UpdateState.NeedsInstallPermission)

        h.installer.allowed = true
        h.updates.onAppResumed(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.Installing)
        assertEquals(1, h.downloader.calls)
    }

    @Test
    fun `no APK for this phone`() = runTest {
        val h = harness()
        h.source.latest = Outcome.Ok(release("v1.0.3", assets = listOf(
            LatestRelease.Asset("TarangFX-1.0.3-x86_64.apk", "https://github.com/x.apk", 10, null))))
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.update(); advanceUntilIdle()
        assertTrue((h.state as UpdateState.Failed).error is UpdateError.NoApk)
    }

    @Test
    fun `a tampered download is refused and deleted`() = runTest {
        val h = harness()
        h.downloader.bytes = apkBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.update(); advanceUntilIdle()
        val err = (h.state as UpdateState.Failed).error
        assertTrue(err.toString(), err is UpdateError.VerifyFailed && err.detail == "SHA-256 mismatch")
        assertTrue("file deleted", h.dir.listFiles().orEmpty().none { it.name.endsWith(".apk") })
        assertTrue(h.installer.installs.isEmpty())
    }

    @Test
    fun `checksum sources - disagree, unlisted, digest-only and none`() = runTest {
        fun TestScope.run(setup: (Harness) -> Unit): UpdateState {
            val h = harness(); setup(h)
            h.updates.checkNow(); advanceUntilIdle(); h.updates.update(); advanceUntilIdle()
            return h.state
        }
        assertEquals("checksums disagree",
            ((run { it.source.sums = Outcome.Ok("${"f".repeat(64)}  TarangFX-1.0.3-arm64-v8a.apk") }) as UpdateState.Failed).error.detail)
        assertTrue(((run { it.source.sums = Outcome.Ok("${"f".repeat(64)}  other.apk") }) as UpdateState.Failed).error.detail!!.startsWith("no checksum listed"))
        assertTrue("digest only is accepted", run { it.source.latest = Outcome.Ok(release("v1.0.3", assets = listOf(
            LatestRelease.Asset("TarangFX-1.0.3-arm64-v8a.apk", "https://github.com/a.apk", apkBytes.size.toLong(), "sha256:$apkSha")))) } is UpdateState.Installing)
        assertEquals("release publishes no checksum", ((run { it.source.latest = Outcome.Ok(release("v1.0.3", assets = listOf(
            LatestRelease.Asset("TarangFX-1.0.3-arm64-v8a.apk", "https://github.com/a.apk", apkBytes.size.toLong(), null)))) }) as UpdateState.Failed).error.detail)
    }

    @Test
    fun `wrong signing key is a non-retryable KeyMismatch, installer failure is InstallFailed`() = runTest {
        val h = harness()
        h.inspector.installed = ApkIdentity(pkg, 10002, setOf("debug-key"), setOf("debug-key"))
        h.updates.checkNow(); advanceUntilIdle(); h.updates.update(); advanceUntilIdle()
        val err = (h.state as UpdateState.Failed).error
        assertTrue(err is UpdateError.KeyMismatch && !err.retryable)
        assertTrue(h.dir.listFiles().orEmpty().none { it.name.endsWith(".apk") })

        val h2 = harness()
        h2.updates.checkNow(); advanceUntilIdle(); h2.updates.update(); advanceUntilIdle()
        h2.bus.post(InstallStatus.Failure(1, "INSTALL_FAILED_X")); advanceUntilIdle()
        assertTrue((h2.state as UpdateState.Failed).error is UpdateError.InstallFailed)
        assertTrue("verified file dropped", h2.dir.listFiles().orEmpty().none { it.name.endsWith(".apk") })
    }

    @Test
    fun `cancel mid-download returns to Available and keeps the partial file`() = runTest {
        val h = harness()
        h.downloader.gate = CompletableDeferred()
        h.updates.checkNow(); advanceUntilIdle()
        h.updates.update(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.Downloading)
        val part = File(h.dir, "TarangFX-1.0.3-arm64-v8a.apk.part")
        val size = part.length()
        assertTrue(size > 0)

        h.updates.cancel(); advanceUntilIdle()
        assertTrue(h.state is UpdateState.Available)
        assertEquals("partial kept for resume", size, part.length())
    }

    @Test
    fun `start-up housekeeping drops stale files, keeps a newer partial and abandons sessions`() = runTest {
        val dir = tmp.newFolder()
        File(dir, "TarangFX-1.0.1-arm64-v8a.apk").writeText("old")
        File(dir, "TarangFX-1.0.2-arm64-v8a.apk.part").writeText("same as installed")
        File(dir, "TarangFX-1.0.3-arm64-v8a.apk.part").writeText("newer partial")
        File(dir, "junk.bin").writeText("?")
        val h = Harness(this)
        dir.copyRecursively(h.dir, overwrite = true)
        h.start()
        assertEquals(listOf("TarangFX-1.0.3-arm64-v8a.apk.part"), h.dir.listFiles()!!.map { it.name })
        assertTrue(h.installer.abandoned >= 1)
        assertFalse(h.state is UpdateState.Failed)
    }
}
