package com.tuhin118.morvax.capability.validation

/**
 * Strict SemVer 2.0.0 parser and comparator.
 * - Rejects leading/trailing/internal whitespace
 * - Rejects leading zeros on numeric core/prerelease identifiers
 * - Compares major/minor/patch and numeric prerelease identifiers by numeric magnitude (arbitrary digit length)
 * - Normal releases have higher precedence than prereleases (1.0.0 > 1.0.0-alpha.1)
 * - Ignores build metadata (`+...`) in version precedence comparison
 */
data class SemVer(
    val major: String,
    val minor: String,
    val patch: String,
    val prerelease: List<String> = emptyList(),
    val buildMetadata: String? = null
) : Comparable<SemVer> {

    constructor(
        major: Int,
        minor: Int,
        patch: Int,
        prerelease: List<String> = emptyList(),
        buildMetadata: String? = null
    ) : this(
        major = major.coerceAtLeast(0).toString(),
        minor = minor.coerceAtLeast(0).toString(),
        patch = patch.coerceAtLeast(0).toString(),
        prerelease = prerelease,
        buildMetadata = buildMetadata
    )

    override fun compareTo(other: SemVer): Int {
        val majorCmp = compareNumericStrings(major, other.major)
        if (majorCmp != 0) return majorCmp

        val minorCmp = compareNumericStrings(minor, other.minor)
        if (minorCmp != 0) return minorCmp

        val patchCmp = compareNumericStrings(patch, other.patch)
        if (patchCmp != 0) return patchCmp

        val thisIsStable = prerelease.isEmpty()
        val otherIsStable = other.prerelease.isEmpty()
        if (thisIsStable && otherIsStable) return 0
        if (thisIsStable) return 1
        if (otherIsStable) return -1

        val minSize = minOf(prerelease.size, other.prerelease.size)
        for (i in 0 until minSize) {
            val a = prerelease[i]
            val b = other.prerelease[i]
            if (a == b) continue

            val aDigits = NUMERIC_ONLY_REGEX.matches(a)
            val bDigits = NUMERIC_ONLY_REGEX.matches(b)
            when {
                aDigits && bDigits -> {
                    val cmp = compareNumericStrings(a, b)
                    if (cmp != 0) return cmp
                }
                aDigits && !bDigits -> return -1
                !aDigits && bDigits -> return 1
                else -> {
                    val cmp = a.compareTo(b)
                    if (cmp != 0) return cmp
                }
            }
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    private fun compareNumericStrings(a: String, b: String): Int {
        if (a.length != b.length) return a.length.compareTo(b.length)
        return a.compareTo(b)
    }

    companion object {
        private val SEMVER_2_0_REGEX = Regex(
            "^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)" +
                "(?:-((?:0|[1-9][0-9]*|[0-9]*[a-zA-Z-][0-9a-zA-Z-]*)(?:\\.(?:0|[1-9][0-9]*|[0-9]*[a-zA-Z-][0-9a-zA-Z-]*))*))?" +
                "(?:\\+([0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*))?$"
        )
        private val NUMERIC_ONLY_REGEX = Regex("^[0-9]+$")

        fun parse(raw: String): SemVer? {
            if (raw.isEmpty() || raw.length > 48) return null
            for (ch in raw) {
                if (ch.isWhitespace()) return null
            }
            val match = SEMVER_2_0_REGEX.matchEntire(raw) ?: return null
            val major = match.groupValues[1]
            val minor = match.groupValues[2]
            val patch = match.groupValues[3]
            val prereleaseRaw = match.groupValues[4]
            val buildRaw = match.groupValues[5].ifEmpty { null }
            val preParts = if (prereleaseRaw.isEmpty()) emptyList() else prereleaseRaw.split('.')
            return SemVer(
                major = major,
                minor = minor,
                patch = patch,
                prerelease = preParts,
                buildMetadata = buildRaw
            )
        }
    }
}
