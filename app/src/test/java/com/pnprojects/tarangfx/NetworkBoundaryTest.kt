package com.pnprojects.tarangfx

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * SECURITY / PRODUCT RULE: TarangFX is offline except for update checks. Only the in-app updater
 * (com.pnprojects.tarangfx.update) may use networking APIs; every other file, Kotlin or C++, must
 * not. This test fails the build if that boundary is crossed.
 */
class NetworkBoundaryTest {
    private val root = File("src/main").let { if (it.exists()) it else File("app/src/main") }

    private val kotlinNetworking = Regex(
        """^import\s+(okhttp3\.|okio\.|java\.net\.(URL|HttpURLConnection|Socket|ServerSocket|DatagramSocket|InetAddress|Inet[46]Address|URLConnection)\b|javax\.net\.|android\.net\.http\.|android\.net\.(ConnectivityManager|Network)\b|java\.net\.http\.)""",
        RegexOption.MULTILINE,
    )
    private val inlineNetworking = Regex("""\b(HttpURLConnection|HttpsURLConnection|OkHttpClient|java\.net\.Socket|URL\(\s*")""")
    private val nativeNetworking = Regex("""#include\s*<(sys/socket\.h|netdb\.h|netinet/|arpa/inet\.h|curl/)""")

    @Test
    fun `only the update package uses the network`() {
        val updateDir = File(root, "java/com/pnprojects/tarangfx/update").canonicalFile
        val offenders = File(root, "java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.canonicalPath.startsWith(updateDir.path) }
            .filter { f -> f.readText().let { kotlinNetworking.containsMatchIn(it) || inlineNetworking.containsMatchIn(it) } }
            .map { it.relativeTo(root).path }
            .toList()
        assertTrue("Networking outside the update package: $offenders", offenders.isEmpty())
        assertTrue("sanity: the scan found the sources", File(root, "java").walkTopDown().count { it.extension == "kt" } > 50)
    }

    @Test
    fun `native code never opens sockets`() {
        val offenders = File(root, "cpp").walkTopDown()
            .onEnter { it.name != "third_party" }
            .filter { it.isFile && it.extension in setOf("cpp", "h", "cc") }
            .filter { nativeNetworking.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).path }
            .toList()
        assertTrue("Native networking found: $offenders", offenders.isEmpty())
    }

    @Test
    fun `the boundary check really detects networking`() {
        assertTrue(kotlinNetworking.containsMatchIn("package x\nimport okhttp3.OkHttpClient\n"))
        assertTrue(kotlinNetworking.containsMatchIn("import java.net.HttpURLConnection"))
        assertTrue(inlineNetworking.containsMatchIn("val c = java.net.Socket(\"h\", 1)"))
        assertTrue(nativeNetworking.containsMatchIn("#include <sys/socket.h>"))
        // android.net.Uri is not networking.
        assertTrue(!kotlinNetworking.containsMatchIn("import android.net.Uri"))
    }
}
