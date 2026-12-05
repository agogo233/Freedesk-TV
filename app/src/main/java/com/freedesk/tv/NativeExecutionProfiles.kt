package com.freedesk.tv

/** Maintainer-reviewed complete archive pins, not a declaration supplied by a downloaded package. */
internal object NativeExecutionProfiles {
    // Audit: verification/owned-native-profile-audit-395.json. Changing bytes requires another review.
    private const val OWNED_ARCHIVE = "ab2e8b443a2ae3eb055bd5e37ae16a1060631f8393809a20049a3f38ae776caf"
    fun identify(sha256: String, className: String): String =
        if (sha256 == OWNED_ARCHIVE && className == "com.github.catvod.spider.FreedeskNativeFixture") "owned-native-v1" else ""
}
