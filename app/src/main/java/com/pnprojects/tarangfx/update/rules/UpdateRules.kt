package com.pnprojects.tarangfx.update.rules

/*
 * Pure update rules: no Android, no I/O. Property-tested against brute-force oracles
 * (UpdateRulesTest). These mirror the release contract enforced by tools/versioning/version.py:
 * tags vMAJOR.MINOR.PATCH, minor/patch 0..99, versionCode = 10000*major + 100*minor + patch,
 * assets "TarangFX-<version>-<abi>.apk" plus SHA256SUMS.txt.
 */

/** `MAJOR.MINOR.PATCH`; minor and patch 0..99 so versionCode is strictly increasing. */
data class ReleaseVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ReleaseVersion> {
    init {
        require(major in 0..200_000 && minor in 0..99 && patch in 0..99) { "version out of range" }
    }

    val versionCode: Int get() = major * 10_000 + minor * 100 + patch
    override fun compareTo(other: ReleaseVersion) = versionCode.compareTo(other.versionCode)
    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val TAG = Regex("""v?(\d{1,6})\.(\d{1,2})\.(\d{1,2})""")

        /** `v1.4.2` or `1.4.2`; pre-release suffixes and anything else give null. Never throws. O(L). */
        fun parseTag(tag: String): ReleaseVersion? {
            val (a, b, c) = TAG.matchEntire(tag.trim())?.destructured ?: return null
            return runCatching { ReleaseVersion(a.toInt(), b.toInt(), c.toInt()) }.getOrNull()
        }
    }
}

object ReleaseAssets {
    const val APP_NAME = "TarangFX"
    const val CHECKSUMS = "SHA256SUMS.txt"
    private val SHA256_HEX = Regex("[0-9a-fA-F]{64}")

    fun apkName(v: ReleaseVersion, abi: String) = "$APP_NAME-$v-$abi.apk"

    /** First of the device's ABIs (preference order, Build.SUPPORTED_ABIS) that the release ships. O(a + n). */
    fun pickApk(assetNames: Collection<String>, v: ReleaseVersion, supportedAbis: List<String>): String? {
        val available = assetNames.toHashSet()
        return supportedAbis.asSequence().map { apkName(v, it) }.firstOrNull { it in available }
            ?: apkName(v, "universal").takeIf { it in available }
    }

    /** `sha256sum` listing -> file name to lowercase hex. A name listed twice with different hashes is dropped. O(L). */
    fun parseChecksums(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        val conflicted = HashSet<String>()
        for (line in text.lineSequence()) {
            val (name, hash) = checksumLine(line) ?: continue
            val previous = out.putIfAbsent(name, hash)
            if (previous != null && previous != hash) conflicted += name
        }
        conflicted.forEach(out::remove)
        return out
    }

    private fun checksumLine(raw: String): Pair<String, String>? {
        val line = raw.trim()
        val space = line.indexOf(' ')
        if (space <= 0) return null
        val hash = line.substring(0, space)
        val name = line.substring(space).trimStart().removePrefix("*").trim()
        return if (SHA256_HEX.matches(hash) && name.isNotEmpty()) name to hash.lowercase() else null
    }

    /** GitHub asset digest `sha256:<hex>` -> lowercase hex, or null. */
    fun digestSha256(digest: String?): String? {
        if (digest == null || !digest.startsWith("sha256:")) return null
        val hex = digest.removePrefix("sha256:")
        return hex.takeIf { SHA256_HEX.matches(it) }?.lowercase()
    }
}

object UpdatePolicy {
    /** Unauthenticated GitHub API allows 60 calls/hour per IP; once a day is plenty. */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    const val SNOOZE_MS = 3L * 24 * 60 * 60 * 1000

    /** Due when never checked, a day has passed, or the clock went backwards (never stuck). */
    fun isCheckDue(now: Long, lastCheck: Long, interval: Long = CHECK_INTERVAL_MS) =
        lastCheck <= 0 || now < lastCheck || now - lastCheck >= interval

    fun isSnoozed(version: String, snoozedVersion: String, snoozedUntil: Long, now: Long) =
        version == snoozedVersion && now < snoozedUntil
}

/** GitHub's generated release notes -> short plain lines ("feat(ui): x by @u in <url>" -> "X"). O(L). */
object ReleaseNotes {
    private val BULLET = Regex("""^\s*[*-]\s+(.+)$""")
    private val ATTRIBUTION = Regex("""\s+by\s+@[\w-]+(?:\[bot])?\s+in\s+\S+\s*$""")
    private val CONVENTIONAL = Regex("""^[a-z]+(?:\([^)]*\))?!?:\s*""")
    private val SECTION = Regex("""^\s*#+\s*(.*)$""")

    fun highlights(notes: String, max: Int = 8): List<String> {
        val out = ArrayList<String>()
        var skipping = false
        for (line in notes.lineSequence()) {
            val heading = SECTION.matchEntire(line)
            if (heading != null) {
                skipping = heading.groupValues[1].trim().lowercase() == "new contributors"
            } else if (!skipping) {
                itemOf(line)?.let(out::add)
            }
            if (out.size == max) break
        }
        return out
    }

    private fun itemOf(line: String): String? {
        val item = BULLET.matchEntire(line)?.groupValues?.get(1) ?: return null
        val text = item.replace(ATTRIBUTION, "").replace(CONVENTIONAL, "").trim()
        return text.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercaseChar() }
    }
}

/** Exact names plus one fixed suffix, so `evilgithub.com` or `github.com.attacker.net` never match. */
object GitHubHosts {
    private val EXACT = setOf("github.com", "api.github.com")
    private const val ASSET_SUFFIX = ".githubusercontent.com"

    fun isReleaseHost(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h in EXACT || (h.endsWith(ASSET_SUFFIX) && h.length > ASSET_SUFFIX.length)
    }
}
