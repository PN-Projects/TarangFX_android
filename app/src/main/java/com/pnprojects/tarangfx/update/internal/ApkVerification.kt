package com.pnprojects.tarangfx.update.internal

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.pnprojects.tarangfx.update.UpdateError
import java.io.File
import java.security.MessageDigest

/** signers = every certificate incl. rotated past ones; currentSigners = signing now. Values are SHA-256 hex. */
internal data class ApkIdentity(
    val packageName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val currentSigners: Set<String>,
)

internal interface ApkInspector {
    fun inspect(apk: File): ApkIdentity?
    fun installed(): ApkIdentity?
}

/**
 * SECURITY: the trust rules applied before anything reaches Android's installer (in addition to
 * the SHA-256 check against the published checksums). Pure, so it is unit-tested exhaustively.
 */
internal object ApkVerification {
    /** Null when the APK may go to the installer. The signer rule allows APK Signature Scheme v3 key rotation. O(s). */
    fun check(apk: ApkIdentity?, installed: ApkIdentity?, packageName: String, versionCode: Int): UpdateError? = when {
        apk == null -> UpdateError.VerifyFailed("not a readable APK")
        apk.packageName != packageName -> UpdateError.VerifyFailed("package ${apk.packageName}")
        apk.versionCode != versionCode.toLong() -> UpdateError.VerifyFailed("versionCode ${apk.versionCode}")
        installed == null || installed.currentSigners.isEmpty() -> UpdateError.VerifyFailed("installed signature unreadable")
        apk.currentSigners.isEmpty() -> UpdateError.VerifyFailed("update is unsigned")
        // Not a bad download: this copy is not an official build, so retrying cannot help.
        !apk.signers.containsAll(installed.currentSigners) -> UpdateError.KeyMismatch("different signing key")
        else -> null
    }
}

internal class AndroidApkInspector(private val pm: PackageManager, private val packageName: String) : ApkInspector {
    override fun inspect(apk: File) = runCatching { archiveInfo(apk.absolutePath)?.let(::identityOf) }.getOrNull()
    override fun installed() = runCatching { identityOf(installedInfo()) }.getOrNull()

    @Suppress("DEPRECATION")
    private val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun archiveInfo(path: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flag.toLong()))
        else @Suppress("DEPRECATION") pm.getPackageArchiveInfo(path, flag)

    private fun installedInfo(): PackageInfo =
        if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flag.toLong()))
        else @Suppress("DEPRECATION") pm.getPackageInfo(packageName, flag)

    private fun identityOf(info: PackageInfo): ApkIdentity {
        val (all, current) = if (Build.VERSION.SDK_INT >= 28) {
            val s = info.signingInfo
            when {
                s == null -> emptyList<Signature>() to emptyList()
                s.hasMultipleSigners() -> s.apkContentsSigners.orEmpty().toList().let { it to it }
                // History is oldest-first; the last entry is the certificate signing now.
                else -> s.signingCertificateHistory.orEmpty().toList().let { it to listOfNotNull(it.lastOrNull()) }
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures.orEmpty().toList().let { it to it }
        }
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        fun sha(sig: Signature) = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        return ApkIdentity(info.packageName, code, all.map(::sha).toSet(), current.map(::sha).toSet())
    }
}
