package com.pnprojects.tarangfx.update.internal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.pnprojects.tarangfx.update.Outcome
import com.pnprojects.tarangfx.update.UpdateError
import com.pnprojects.tarangfx.update.outcomeOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject
import javax.inject.Singleton

internal sealed interface InstallStatus {
    data class NeedsConfirmation(val confirm: Intent) : InstallStatus
    data object Success : InstallStatus
    data object Aborted : InstallStatus                        // the person cancelled Android's dialog
    data class Failure(val code: Int, val message: String?) : InstallStatus
}

internal interface InstallGateway {
    fun canInstall(): Boolean
    fun permissionSettings(): Intent
    /** Commits a PackageInstaller session; the result arrives later as an [InstallStatus]. */
    suspend fun install(apk: File): Outcome<Unit, UpdateError>
    fun abandonStaleSessions()
}

internal class PackageInstallerGateway(private val context: Context) : InstallGateway {
    private val installer get() = context.packageManager.packageInstaller

    override fun canInstall() = context.packageManager.canRequestPackageInstalls()

    override fun permissionSettings() =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))

    override suspend fun install(apk: File) = outcomeOf({ UpdateError.InstallFailed(it.message?.take(200)) }) {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            // Lets Android skip its prompt only where its own policy allows (e.g. this app is the
            // installer of record). Otherwise Android still asks the person to confirm.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                runInterruptible {
                    FileInputStream(apk).use { input ->
                        session.openWrite("base.apk", 0, apk.length()).use { out ->
                            input.copyTo(out, 64 * 1024)
                            session.fsync(out)
                        }
                    }
                }
                session.commit(statusReceiver(id).intentSender)
            }
        } catch (e: Throwable) {
            runCatching { installer.abandonSession(id) }   // never leave a half-written session behind
            throw e
        }
    }

    override fun abandonStaleSessions() {
        installer.mySessions.filter { it.appPackageName == context.packageName }
            .forEach { runCatching { installer.abandonSession(it.sessionId) } }
    }

    private fun statusReceiver(sessionId: Int): PendingIntent {
        // SECURITY: explicit component + package so the intent cannot be redirected. MUTABLE is
        // required because the installer adds the status extras.
        val intent = Intent(context, UpdateInstallReceiver::class.java).setPackage(context.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(context, sessionId, intent, flags)
    }
}

@Singleton
internal class InstallStatusBus @Inject constructor() {
    private val events = MutableSharedFlow<InstallStatus>(extraBufferCapacity = 8)
    val statuses: SharedFlow<InstallStatus> = events.asSharedFlow()
    fun post(s: InstallStatus) {
        events.tryEmit(s)
    }
}

/** Not exported: only this app's own PendingIntent (handed to PackageInstaller) can reach it. */
class UpdateInstallReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface Deps {
        fun installStatusBus(): InstallStatusBus
    }

    override fun onReceive(context: Context, intent: Intent) {
        EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
            .installStatusBus().post(statusOf(intent))
    }

    internal companion object {
        fun statusOf(intent: Intent): InstallStatus =
            when (val code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> confirmIntent(intent)?.let { InstallStatus.NeedsConfirmation(it) }
                    ?: InstallStatus.Failure(code, "no confirmation screen")
                PackageInstaller.STATUS_SUCCESS -> InstallStatus.Success
                PackageInstaller.STATUS_FAILURE_ABORTED -> InstallStatus.Aborted
                else -> InstallStatus.Failure(code, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
            }

        private fun confirmIntent(intent: Intent): Intent? {
            if (Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            @Suppress("DEPRECATION")
            return intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }
}
