package com.pnprojects.tarangfx.update

import com.pnprojects.tarangfx.update.internal.ApkIdentity
import com.pnprojects.tarangfx.update.internal.ApkVerification
import com.pnprojects.tarangfx.update.rules.GitHubHosts
import com.pnprojects.tarangfx.update.rules.ReleaseAssets
import com.pnprojects.tarangfx.update.rules.ReleaseNotes
import com.pnprojects.tarangfx.update.rules.ReleaseVersion
import com.pnprojects.tarangfx.update.rules.UpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Property tests of the pure update rules against brute-force oracles. */
class UpdateRulesTest {
    private val rnd = Random(20261202)

    @Test
    fun `parseTag round-trips and versionCode order equals semantic order`() {
        repeat(2_000) {
            val a = ReleaseVersion(rnd.nextInt(0, 50), rnd.nextInt(0, 100), rnd.nextInt(0, 100))
            val b = ReleaseVersion(rnd.nextInt(0, 50), rnd.nextInt(0, 100), rnd.nextInt(0, 100))
            assertEquals(a, ReleaseVersion.parseTag("v$a"))
            assertEquals(a, ReleaseVersion.parseTag("$a"))
            val semantic = compareValuesBy(a, b, { it.major }, { it.minor }, { it.patch })
            assertEquals(Integer.signum(semantic), Integer.signum(a.compareTo(b)))
        }
        for (bad in listOf("v1.2", "v1.2.3.4", "v1.2.3-rc1", "1.100.0", "1.0.100", "", "latest", "v-1.0.0", " v1 .0.0")) {
            assertNull(bad, ReleaseVersion.parseTag(bad))
        }
        assertEquals(10203, ReleaseVersion.parseTag("v1.2.3")!!.versionCode)
    }

    @Test
    fun `pickApk returns the first device ABI the release ships`() {
        val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        repeat(500) {
            val v = ReleaseVersion(1, rnd.nextInt(0, 100), rnd.nextInt(0, 100))
            val shipped = abis.filter { rnd.nextBoolean() }
            val names = shipped.map { ReleaseAssets.apkName(v, it) } + listOf("SHA256SUMS.txt", "notes.txt", "TarangFX-0.9.0-arm64-v8a.apk")
            val device = abis.shuffled(rnd).take(rnd.nextInt(1, 4))
            val oracle = device.firstOrNull { it in shipped }?.let { ReleaseAssets.apkName(v, it) }
            assertEquals(oracle, ReleaseAssets.pickApk(names, v, device))
        }
        val v = ReleaseVersion(2, 0, 0)
        assertEquals("TarangFX-2.0.0-universal.apk", ReleaseAssets.pickApk(listOf("TarangFX-2.0.0-universal.apk"), v, listOf("arm64-v8a")))
    }

    @Test
    fun `parseChecksums handles text and binary modes, CRLF, junk and conflicts`() {
        val h1 = "a".repeat(64)
        val h2 = "B".repeat(64)
        val h3 = "c".repeat(64)
        val text = "$h1  TarangFX-1.0.1-arm64-v8a.apk\r\n" +
            "$h2 *TarangFX-1.0.1-x86_64.apk\n" +
            "not a checksum line\n" +
            "${"d".repeat(63)}  short.apk\n" +
            "$h1  dup.apk\n$h3  dup.apk\n" +
            "$h1  same.apk\n$h1  same.apk\n"
        val m = ReleaseAssets.parseChecksums(text)
        assertEquals(h1, m["TarangFX-1.0.1-arm64-v8a.apk"])
        assertEquals(h2.lowercase(), m["TarangFX-1.0.1-x86_64.apk"])
        assertFalse("conflicting duplicate dropped", "dup.apk" in m)
        assertEquals(h1, m["same.apk"])
        assertFalse("short.apk" in m)
        assertEquals(3, m.size)
    }

    @Test
    fun `GitHub digest parsing`() {
        val hex = "0123456789abcdef".repeat(4)
        assertEquals(hex, ReleaseAssets.digestSha256("sha256:${hex.uppercase()}"))
        assertNull(ReleaseAssets.digestSha256("sha512:$hex"))
        assertNull(ReleaseAssets.digestSha256("sha256:xyz"))
        assertNull(ReleaseAssets.digestSha256(null))
    }

    @Test
    fun `isCheckDue matches its oracle, including a clock that went backwards`() {
        val day = UpdatePolicy.CHECK_INTERVAL_MS
        repeat(5_000) {
            val last = if (rnd.nextInt(10) == 0) 0L else rnd.nextLong(1, 10 * day)
            val now = rnd.nextLong(0, 12 * day)
            val oracle = last == 0L || now < last || now - last >= day
            assertEquals("now=$now last=$last", oracle, UpdatePolicy.isCheckDue(now, last))
        }
    }

    @Test
    fun `snooze applies to the exact version only and expires`() {
        assertTrue(UpdatePolicy.isSnoozed("1.2.0", "1.2.0", 1_000, 999))
        assertFalse(UpdatePolicy.isSnoozed("1.2.0", "1.2.0", 1_000, 1_000))
        assertFalse(UpdatePolicy.isSnoozed("1.2.1", "1.2.0", 1_000, 10))
    }

    @Test
    fun `isReleaseHost accepts GitHub release hosts only`() {
        for (ok in listOf("github.com", "api.github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com", "GitHub.com."))
            assertTrue(ok, GitHubHosts.isReleaseHost(ok))
        for (bad in listOf("evilgithub.com", "github.com.attacker.net", "githubusercontent.com", ".githubusercontent.com",
            "gist.github.com", "example.com", "api.github.com.evil", "localhost"))
            assertFalse(bad, GitHubHosts.isReleaseHost(bad))
    }

    @Test
    fun `release notes highlights from TarangFX's real release body`() {
        val notes = """
            ## TarangFX v1.0.2

            Release built and signed by CI from `861a7b5`.

            | File | For |
            |---|---|
            | `TarangFX-1.0.2-arm64-v8a.apk` | Android phones and tablets (64-bit ARM) |

            ## What's Changed
            * fix(ui): stop the play button clipping the time readout on AI Enhance and FX & EQ by @satyanandatripathi in https://github.com/PN-Projects/TarangFX_android/pull/16
            * docs: rewrite README with architecture diagrams by @satyanandatripathi in https://github.com/PN-Projects/TarangFX_android/pull/17
            * build(deps): bump something by @dependabot[bot] in https://github.com/x/y/pull/9

            ## New Contributors
            * @someone made their first contribution in https://github.com/x/y/pull/1

            **Full Changelog**: https://github.com/PN-Projects/TarangFX_android/compare/v1.0.1...v1.0.2
        """.trimIndent()
        assertEquals(
            listOf(
                "Stop the play button clipping the time readout on AI Enhance and FX & EQ",
                "Rewrite README with architecture diagrams",
                "Bump something",
            ),
            ReleaseNotes.highlights(notes),
        )
        assertEquals(1, ReleaseNotes.highlights(notes, max = 1).size)
    }

    @Test
    fun `verification rules`() {
        val key = setOf("k1")
        val installed = ApkIdentity("com.pnprojects.tarangfx", 10002, key, key)
        fun apk(pkg: String = "com.pnprojects.tarangfx", code: Long = 10003, signers: Set<String> = key, current: Set<String> = key) =
            ApkIdentity(pkg, code, signers, current)
        val pkg = "com.pnprojects.tarangfx"
        assertNull(ApkVerification.check(apk(), installed, pkg, 10003))
        assertTrue(ApkVerification.check(null, installed, pkg, 10003) is UpdateError.VerifyFailed)
        assertTrue(ApkVerification.check(apk(pkg = "evil.app"), installed, pkg, 10003) is UpdateError.VerifyFailed)
        assertTrue(ApkVerification.check(apk(code = 10004), installed, pkg, 10003) is UpdateError.VerifyFailed)
        assertTrue(ApkVerification.check(apk(), null, pkg, 10003) is UpdateError.VerifyFailed)
        assertTrue(ApkVerification.check(apk(signers = emptySet(), current = emptySet()), installed, pkg, 10003) is UpdateError.VerifyFailed)
        val mismatch = ApkVerification.check(apk(signers = setOf("debug"), current = setOf("debug")), installed, pkg, 10003)
        assertTrue(mismatch is UpdateError.KeyMismatch)
        assertFalse("key mismatch is not retryable", mismatch!!.retryable)
        // Key rotation: the new APK is signed by k2 but its history includes the installed key k1.
        assertNull(ApkVerification.check(apk(signers = setOf("k1", "k2"), current = setOf("k2")), installed, pkg, 10003))
    }
}
