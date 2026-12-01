package com.pnprojects.tarangfx.update

import android.content.Intent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/*
 * In-app updates from GitHub Releases.
 *
 * NETWORK BOUNDARY: this package is the ONLY code in TarangFX allowed to use the network.
 * Everything else (editing, AI, export) is fully offline; NetworkBoundaryTest fails the build if
 * networking classes are used anywhere else. Traffic is HTTPS-only to GitHub release hosts.
 */

/** Result type for expected failures; exceptions are mapped to [UpdateError] at the edges. */
sealed interface Outcome<out T, out E> {
    data class Ok<out T>(val value: T) : Outcome<T, Nothing>
    data class Err<out E>(val error: E) : Outcome<Nothing, E>
}

inline fun <T, E, R> Outcome<T, E>.flatMap(f: (T) -> Outcome<R, E>): Outcome<R, E> = when (this) {
    is Outcome.Ok -> f(value)
    is Outcome.Err -> this
}

/** Expected failures, each with the copy the person sees. */
sealed class UpdateError(val title: String, val message: String, val retryable: Boolean, val detail: String?) {
    class NoNetwork(detail: String? = null) : UpdateError(
        "No connection", "Check again when you're online.", true, detail)
    class CheckFailed(detail: String? = null) : UpdateError(
        "Couldn't check for updates", "GitHub didn't answer. Try again later, or open the releases page.", true, detail)
    class NoApk(detail: String? = null) : UpdateError(
        "No download for this phone", "This release has no version for your phone. You can get it from the releases page.", false, detail)
    class VerifyFailed(detail: String? = null) : UpdateError(
        "Update couldn't be verified", "The download didn't match the published release, so it wasn't installed. Nothing changed.", true, detail)
    class KeyMismatch(detail: String? = null) : UpdateError(
        "This copy can't update itself",
        "This copy isn't signed like the official releases, so Android won't accept the update over it. " +
            "Uninstall it, then install the latest version from the releases page.", false, detail)
    class InstallFailed(detail: String? = null) : UpdateError(
        "Update not installed", "Android didn't install the update. You can install it from the releases page.", true, detail)

    override fun toString() = "${javaClass.simpleName}(${detail ?: ""})"
}

/** Runs [block], maps failures, and always rethrows cancellation and VM errors. */
inline fun <T> outcomeOf(map: (Throwable) -> UpdateError, block: () -> T): Outcome<T, UpdateError> = try {
    Outcome.Ok(block())
} catch (e: kotlin.coroutines.cancellation.CancellationException) {
    throw e
} catch (e: VirtualMachineError) {
    throw e
} catch (e: Throwable) {
    Outcome.Err(map(e))
}

/** Identity of the running build (from BuildConfig). */
data class AppBuildInfo(val versionName: String, val versionCode: Int, val applicationId: String, val releasesRepo: String) {
    val releasesPageUrl: String get() = "https://github.com/$releasesRepo/releases/latest"
}

data class ReleaseApk(val name: String, val downloadUrl: String, val sizeBytes: Long, val sha256: String?)

data class AppRelease(
    val version: String,
    val versionCode: Int,
    val notes: String,
    val highlights: List<String>,
    val pageUrl: String,
    val apk: ReleaseApk?,
    val checksumsUrl: String?,
)

sealed interface UpdateState {
    val release: AppRelease? get() = null

    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class Available(override val release: AppRelease) : UpdateState
    data class NeedsInstallPermission(override val release: AppRelease) : UpdateState
    data class Downloading(override val release: AppRelease, val downloadedBytes: Long, val totalBytes: Long) : UpdateState {
        val percent: Int get() = if (totalBytes <= 0) 0 else ((downloadedBytes * 100) / totalBytes).toInt()
    }
    data class Verifying(override val release: AppRelease) : UpdateState
    data class ReadyToInstall(override val release: AppRelease) : UpdateState
    data class Installing(override val release: AppRelease) : UpdateState
    data class Failed(val error: UpdateError, override val release: AppRelease?) : UpdateState
}

/** The only entry point the UI uses: it never touches the network, files or the installer. */
interface AppUpdates {
    val state: StateFlow<UpdateState>
    /** A release the person should be shown (the update sheet). */
    val prompts: Flow<AppRelease>
    /** Android's install confirmation screens; the foreground activity must start these. */
    val installConfirmations: Flow<Intent>
    val releasesPageUrl: String

    fun checkAutomatically()      // app start: honours the toggle and the 24 h interval
    fun checkNow()                // Settings: always prompts when an update exists
    fun reopenPrompt()            // show the sheet again for the known release (no network)
    fun update()                  // next step: permission -> download -> verify -> install
    fun later()                   // snooze this release
    fun cancel()                  // stop the download, keep the partial file
    fun onAppResumed()            // continue after "Install unknown apps" was allowed
    fun installPermissionSettings(): Intent
}

/** Persisted update preferences. */
interface UpdatePrefs {
    suspend fun read(): Prefs
    suspend fun write(transform: (Prefs) -> Prefs)
    val autoCheck: Flow<Boolean>

    data class Prefs(
        val autoCheck: Boolean = true,
        val lastCheck: Long = 0,
        val snoozedVersion: String = "",
        val snoozedUntil: Long = 0,
    )
}
