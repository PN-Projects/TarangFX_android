package com.pnprojects.tarangfx.update.internal

import com.pnprojects.tarangfx.update.Outcome
import com.pnprojects.tarangfx.update.UpdateError
import com.pnprojects.tarangfx.update.outcomeOf
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

internal fun interface ApkDownloader {
    /** Downloads into [target], resuming from bytes already there; returns the lowercase hex SHA-256. */
    suspend fun download(url: String, target: File, expectedSize: Long, onProgress: (Long) -> Unit): Outcome<String, UpdateError>
}

/**
 * Resume: with n bytes on disk, ask `Range: bytes=n-`. A 206 whose Content-Range starts at n is
 * appended; a 200 means the range was ignored, so start over; a 416 (stale partial) restarts once
 * from zero. The hash is computed over the finished file, so it covers exactly the bytes that get
 * installed. Cancellation interrupts the copy and keeps the partial file. Time O(size), memory O(buffer).
 */
internal class OkHttpApkDownloader(private val client: OkHttpClient) : ApkDownloader {

    override suspend fun download(url: String, target: File, expectedSize: Long, onProgress: (Long) -> Unit) =
        outcomeOf({ updateErrorOf(it) { d -> UpdateError.InstallFailed("download failed: $d") } }) {
            if (expectedSize <= 0 || expectedSize > MAX_APK_BYTES) throw IOException("implausible size $expectedSize")
            if (target.length() > expectedSize) target.delete()
            attempt(url, target, expectedSize, onProgress, allowRestart = true)
        }

    private suspend fun attempt(url: String, target: File, size: Long, onProgress: (Long) -> Unit, allowRestart: Boolean): String {
        val have = if (target.exists()) target.length() else 0L
        if (have == size) return runInterruptible { sha256Of(target) }
        val request = Request.Builder().url(url).header("Accept", "application/octet-stream")
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        val restart = client.newCall(request).awaitResponse().use { r ->
            when {
                r.code == 416 && allowRestart -> true
                !r.isSuccessful -> throw HttpStatusException(r.code)
                else -> {
                    val append = have > 0 && r.code == 206 && rangeStart(r) == have
                    if (r.code == 206 && !append) throw IOException("unexpected Content-Range")
                    runInterruptible { copy(r, target, append, size, onProgress) }
                    false
                }
            }
        }
        if (!restart) return runInterruptible { sha256Of(target) }
        target.delete()
        return attempt(url, target, size, onProgress, allowRestart = false)
    }

    private fun copy(r: Response, target: File, append: Boolean, limit: Long, onProgress: (Long) -> Unit) {
        var total = if (append) target.length() else 0L
        r.body.byteStream().use { input ->
            FileOutputStream(target, append).use { out ->
                val buf = ByteArray(64 * 1024)
                var n = input.read(buf)
                while (n >= 0) {
                    total += n
                    if (total > limit) throw IOException("download larger than published size")
                    out.write(buf, 0, n)
                    onProgress(total)
                    n = input.read(buf)
                }
                out.flush()
                out.fd.sync()
            }
        }
        if (total != limit) throw IOException("download ended at $total of $limit bytes")
    }

    companion object {
        const val MAX_APK_BYTES = 300L * 1024 * 1024
        private val CONTENT_RANGE = Regex("""bytes (\d+)-\d+/(?:\d+|\*)""")

        private fun rangeStart(r: Response): Long? =
            r.header("Content-Range")?.let { CONTENT_RANGE.matchEntire(it.trim()) }?.groupValues?.get(1)?.toLongOrNull()

        fun sha256Of(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                var n = input.read(buf)
                while (n >= 0) {
                    md.update(buf, 0, n)
                    n = input.read(buf)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
