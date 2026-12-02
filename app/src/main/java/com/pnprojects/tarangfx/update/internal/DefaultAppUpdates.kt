package com.pnprojects.tarangfx.update.internal

import android.content.Intent
import com.pnprojects.tarangfx.update.AppBuildInfo
import com.pnprojects.tarangfx.update.AppRelease
import com.pnprojects.tarangfx.update.AppUpdates
import com.pnprojects.tarangfx.update.Outcome
import com.pnprojects.tarangfx.update.ReleaseApk
import com.pnprojects.tarangfx.update.UpdateError
import com.pnprojects.tarangfx.update.UpdatePrefs
import com.pnprojects.tarangfx.update.UpdateState
import com.pnprojects.tarangfx.update.rules.GitHubHosts
import com.pnprojects.tarangfx.update.rules.ReleaseAssets
import com.pnprojects.tarangfx.update.rules.ReleaseNotes
import com.pnprojects.tarangfx.update.rules.ReleaseVersion
import com.pnprojects.tarangfx.update.rules.UpdatePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Clock, dispatchers and the long-lived scope; injected so tests control time and threading. */
internal data class UpdateRuntime(
    val now: () -> Long,
    val io: CoroutineDispatcher,
    val default: CoroutineDispatcher,
    val scope: CoroutineScope,
)

/**
 * The update pipeline as a serial state machine:
 *
 *   Idle/UpToDate/Failed --check--> Checking --> UpToDate | Available | Failed (manual checks only)
 *   Available --update--> NeedsInstallPermission (until allowed; continues on resume)
 *             --> Downloading --> Verifying --> ReadyToInstall --> Installing
 *   Installing --> (process replaced by the new version) | ReadyToInstall (dialog cancelled) | Failed
 *   Downloading --cancel--> Available (partial file kept and resumed next time)
 *
 * Concurrency: every command and installer status runs on one serial dispatcher
 * (limitedParallelism(1)), so transitions never interleave. Long work runs in a child Job that
 * switches to IO; only download progress is written from IO, via an atomic update that touches
 * the progress of the same release only.
 */
internal class DefaultAppUpdates(
    private val source: ReleaseSource,
    private val downloader: ApkDownloader,
    private val inspector: ApkInspector,
    private val installer: InstallGateway,
    private val bus: InstallStatusBus,
    private val prefs: UpdatePrefs,
    private val build: AppBuildInfo,
    private val abis: List<String>,
    private val dir: File,
    runtime: UpdateRuntime,
) : AppUpdates {

    private val now = runtime.now
    private val io = runtime.io
    private val scope = CoroutineScope(
        SupervisorJob(runtime.scope.coroutineContext[Job]) + runtime.default.limitedParallelism(1),
    )
    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    private val promptChannel = Channel<AppRelease>(Channel.CONFLATED)
    private val confirmChannel = Channel<Intent>(Channel.CONFLATED)
    private var work: Job? = null
    /** Verified in this process: installing again after a cancelled dialog needs no re-download. */
    private var verified: Pair<AppRelease, File>? = null

    override val state: StateFlow<UpdateState> = mutableState.asStateFlow()
    override val prompts: Flow<AppRelease> = promptChannel.receiveAsFlow()
    override val installConfirmations: Flow<Intent> = confirmChannel.receiveAsFlow()
    override val releasesPageUrl: String get() = build.releasesPageUrl

    init {
        scope.launch { bus.statuses.collect(::onInstallStatus) }
        scope.launch { housekeeping() }
    }

    override fun checkAutomatically() {
        scope.launch {
            if (isBusy()) return@launch
            val p = prefs.read()
            if (p.autoCheck && UpdatePolicy.isCheckDue(now(), p.lastCheck)) check(manual = false, p)
        }
    }

    override fun checkNow() {
        scope.launch { if (!isBusy()) check(manual = true, prefs.read()) }
    }

    override fun reopenPrompt() {
        scope.launch { mutableState.value.release?.let(promptChannel::trySend) }
    }

    override fun update() {
        scope.launch {
            val st = mutableState.value
            val r = when (st) {
                is UpdateState.Available, is UpdateState.NeedsInstallPermission, is UpdateState.ReadyToInstall,
                is UpdateState.Installing, is UpdateState.Failed -> st.release
                else -> null
            } ?: return@launch
            proceed(r)
        }
    }

    override fun later() {
        scope.launch {
            val r = mutableState.value.release ?: return@launch
            prefs.write { it.copy(snoozedVersion = r.version, snoozedUntil = now() + UpdatePolicy.SNOOZE_MS) }
        }
    }

    override fun cancel() {
        scope.launch {
            val st = mutableState.value
            if (st !is UpdateState.Downloading && st !is UpdateState.Verifying) return@launch
            val r = st.release ?: return@launch
            work?.cancelAndJoin()
            work = null
            mutableState.value = UpdateState.Available(r)
        }
    }

    override fun onAppResumed() {
        scope.launch {
            val st = mutableState.value
            if (st is UpdateState.NeedsInstallPermission && installer.canInstall()) proceed(st.release)
        }
    }

    override fun installPermissionSettings(): Intent = installer.permissionSettings()

    // ------------------------------------------------------------------------------ check
    private fun isBusy() = when (mutableState.value) {
        UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.Installing -> true
        else -> false
    }

    private suspend fun check(manual: Boolean, p: UpdatePrefs.Prefs) {
        val before = mutableState.value
        mutableState.value = UpdateState.Checking
        when (val res = source.latest()) {
            is Outcome.Err -> {
                // Offline isn't an attempt; anything GitHub answered counts, so a failing endpoint is asked once a day.
                if (res.error !is UpdateError.NoNetwork) prefs.write { it.copy(lastCheck = now()) }
                // Automatic checks fail quietly; only a person who asked sees an error.
                mutableState.value = if (manual) UpdateState.Failed(res.error, null) else quiet(before)
            }
            is Outcome.Ok -> {
                prefs.write { it.copy(lastCheck = now()) }
                onLatest(res.value, manual, p, before)
            }
        }
    }

    private fun quiet(before: UpdateState) = before.takeUnless { it == UpdateState.Checking } ?: UpdateState.Idle

    private fun onLatest(latest: LatestRelease?, manual: Boolean, p: UpdatePrefs.Prefs, before: UpdateState) {
        val v = latest?.let { ReleaseVersion.parseTag(it.tag) }
        if (latest != null && v == null) {
            mutableState.value = if (manual) UpdateState.Failed(UpdateError.CheckFailed("unrecognised tag"), null) else quiet(before)
            return
        }
        if (latest == null || v == null || v.versionCode <= build.versionCode) {
            mutableState.value = UpdateState.UpToDate(build.versionName)
            return
        }
        val release = toRelease(latest, v)
        mutableState.value = if (verified?.first == release) UpdateState.ReadyToInstall(release) else UpdateState.Available(release)
        if (manual || !UpdatePolicy.isSnoozed(release.version, p.snoozedVersion, p.snoozedUntil, now())) {
            promptChannel.trySend(release)
        }
    }

    private fun toRelease(l: LatestRelease, v: ReleaseVersion): AppRelease {
        val apkName = ReleaseAssets.pickApk(l.assets.map { it.name }, v, abis)
        val apk = l.assets.firstOrNull { it.name == apkName }
        val sums = l.assets.firstOrNull { it.name == ReleaseAssets.CHECKSUMS }
        // The page is opened in a browser: only ever a GitHub URL.
        val host = runCatching { java.net.URI(l.pageUrl) }.getOrNull()?.takeIf { it.scheme == "https" }?.host
        val page = if (host != null && GitHubHosts.isReleaseHost(host)) l.pageUrl else build.releasesPageUrl
        return AppRelease(
            version = v.toString(),
            versionCode = v.versionCode,
            notes = l.notes,
            highlights = ReleaseNotes.highlights(l.notes),
            pageUrl = page,
            apk = apk?.let { ReleaseApk(it.name, it.url, it.size, ReleaseAssets.digestSha256(it.digest)) },
            checksumsUrl = sums?.url,
        )
    }

    // ------------------------------------------------------------------------------ update
    private fun proceed(release: AppRelease) {
        if (work?.isActive == true) return
        val apk = release.apk ?: run {
            mutableState.value = UpdateState.Failed(UpdateError.NoApk("abis $abis"), release)
            return
        }
        if (!installer.canInstall()) {
            mutableState.value = UpdateState.NeedsInstallPermission(release)
            return
        }
        work = scope.launch {
            try {
                val ready = verified?.takeIf { (r, f) -> r == release && f.exists() }?.second
                    ?: downloadAndVerify(release, apk) ?: return@launch
                install(release, ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.value = UpdateState.Failed(UpdateError.InstallFailed(e.javaClass.simpleName), release)
            }
        }
    }

    private suspend fun downloadAndVerify(release: AppRelease, apk: ReleaseApk): File? {
        val part = File(dir, apk.name + ".part")
        val final = File(dir, apk.name)
        withContext(io) {
            dir.mkdirs()
            dir.listFiles()?.filter { it != part && it != final }?.forEach { it.delete() }
        }
        mutableState.value = UpdateState.Downloading(release, withContext(io) { part.length() }, apk.sizeBytes)
        val expected = when (val e = expectedSha256(release, apk)) {
            is Outcome.Err -> return fail(e.error, release)
            is Outcome.Ok -> e.value
        }
        if (!withContext(io) { final.exists() }) download(release, apk, part, final)?.let { return fail(it, release) }
        mutableState.value = UpdateState.Verifying(release)
        val problem = withContext(io) {
            val actual = OkHttpApkDownloader.sha256Of(final)
            // Constant-time comparison of the two hex digests.
            if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) UpdateError.VerifyFailed("SHA-256 mismatch")
            else ApkVerification.check(inspector.inspect(final), inspector.installed(), build.applicationId, release.versionCode)
        }
        if (problem != null) {
            withContext(io) { final.delete() }
            return fail(problem, release)
        }
        verified = release to final
        mutableState.value = UpdateState.ReadyToInstall(release)
        return final
    }

    private suspend fun download(release: AppRelease, apk: ReleaseApk, part: File, final: File): UpdateError? {
        val r = withContext(io) { downloader.download(apk.downloadUrl, part, apk.sizeBytes) { b -> progress(release, b) } }
        return when {
            r is Outcome.Err -> r.error
            !withContext(io) { part.renameTo(final) } -> UpdateError.InstallFailed("could not finish the download")
            else -> null
        }
    }

    /** SHA256SUMS.txt and GitHub's asset digest must agree when both exist; at least one is required. */
    private suspend fun expectedSha256(release: AppRelease, apk: ReleaseApk): Outcome<String, UpdateError> {
        val fromSums = release.checksumsUrl?.let { url ->
            when (val t = source.text(url)) {
                is Outcome.Err -> return t
                is Outcome.Ok -> ReleaseAssets.parseChecksums(t.value)[apk.name]
                    ?: return Outcome.Err(UpdateError.VerifyFailed("no checksum listed for ${apk.name}"))
            }
        }
        val fromDigest = apk.sha256
        return when {
            fromSums != null && fromDigest != null && fromSums != fromDigest -> Outcome.Err(UpdateError.VerifyFailed("checksums disagree"))
            fromSums != null -> Outcome.Ok(fromSums)
            fromDigest != null -> Outcome.Ok(fromDigest)
            else -> Outcome.Err(UpdateError.VerifyFailed("release publishes no checksum"))
        }
    }

    /** Called from the IO thread; only advances the progress of the same release. */
    private fun progress(release: AppRelease, bytes: Long) = mutableState.update { st ->
        if (st is UpdateState.Downloading && st.release == release && bytes != st.downloadedBytes) st.copy(downloadedBytes = bytes) else st
    }

    private suspend fun install(release: AppRelease, apk: File) {
        mutableState.value = UpdateState.Installing(release)
        withContext(io) { installer.abandonStaleSessions() }
        val r = withContext(io) { installer.install(apk) }
        if (r is Outcome.Err) fail(r.error, release)
    }

    private fun onInstallStatus(s: InstallStatus) {
        val st = mutableState.value
        when (s) {
            is InstallStatus.NeedsConfirmation -> if (st is UpdateState.Installing) confirmChannel.trySend(s.confirm)
            InstallStatus.Success -> {
                verified = null
                mutableState.value = UpdateState.Idle
            }
            InstallStatus.Aborted -> if (st is UpdateState.Installing) mutableState.value = UpdateState.ReadyToInstall(st.release)
            is InstallStatus.Failure -> if (st is UpdateState.Installing || st is UpdateState.ReadyToInstall) {
                verified?.second?.delete()
                verified = null
                mutableState.value = UpdateState.Failed(UpdateError.InstallFailed("status ${s.code}: ${s.message?.take(200)}"), st.release)
            }
        }
    }

    private fun fail(e: UpdateError, r: AppRelease): File? {
        mutableState.value = UpdateState.Failed(e, r)
        return null
    }

    /** At start: drop files for releases not newer than this build, and our stale installer sessions. */
    private suspend fun housekeeping() = withContext(io) {
        val fileVersion = Regex("""${ReleaseAssets.APP_NAME}-(\d+\.\d+\.\d+)-[\w-]+\.apk(?:\.part)?""")
        try {
            dir.listFiles()?.forEach { f ->
                val v = fileVersion.matchEntire(f.name)?.groupValues?.get(1)?.let(ReleaseVersion::parseTag)
                if (v == null || v.versionCode <= build.versionCode) f.delete()
            }
            installer.abandonStaleSessions()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // best effort
        }
    }
}
