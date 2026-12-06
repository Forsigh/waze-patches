package io.github.forsigh.waze

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

/**
 * App compatibility declarations for Waze (com.waze).
 *
 * The confirmed target is the exact build these patches were developed against,
 * plus an experimental "any version" target so the patches can still be attempted on
 * newer builds (fingerprints may or may not survive an app update).
 */
object WazeConstants {
    val COMPATIBILITY_WAZE = Compatibility(
        name = "Waze",
        packageName = "com.waze",
        // Waze is distributed on APKMirror as an APKM bundle. Kept in sync so Morphe Manager
        // redirects the user to the correct download page.
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x33CCFF,
        // Two versions, one bundle - and the difference between them is a flag, not a promise.
        //
        // 5.28.4.900 is the target that has been in users' hands for weeks (it shipped as 0.30.67
        // and earlier); it stays unflagged, so the Manager offers it as the recommended version.
        // 5.29.0.0 is flagged experimental: every row applies on it and the build was soaked on an
        // emulator, but no physical device has run this exact bundle yet.
        //
        // Both targets are declared on purpose. Every row in this bundle applies to both APKs -
        // probed row by row on a clean 5.28.4.900 base, not assumed - so the one version column can
        // legitimately list both. Adding a third version without that probe is how a bundle starts
        // advertising builds it can only half-patch.
        targets = listOf(
            AppTarget(version = "5.28.4.900"),
            AppTarget(version = "5.29.0.0", isExperimental = true),
        ),
    )

    /**
     * Identical compatibility, but the target is flagged experimental.
     *
     * Morphe has no per-row experimental flag - `isExperimental` lives on the app target - so a row
     * that is not ready to be trusted gets its own Compatibility with the same package and version
     * and the flag set. The Manager then shows that row's version as experimental instead of
     * advertising it like the verified ones.
     */
    val COMPATIBILITY_WAZE_EXPERIMENTAL = Compatibility(
        name = "Waze",
        packageName = "com.waze",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x33CCFF,
        targets = listOf(
            AppTarget(version = "5.29.0.0", isExperimental = true),
        ),
    )
    /**
     * The 5.28.4.900 target, kept for the rows that have not been re-anchored on 5.29 yet.
     *
     * Those rows stay declared against the build they were verified on, so Morphe reports them as
     * incompatible with 5.29 and skips them, instead of applying half a change or failing the whole
     * build. Move each row onto COMPATIBILITY_WAZE once its fingerprints are re-derived.
     */
    val COMPATIBILITY_WAZE_528 = Compatibility(
        name = "Waze",
        packageName = "com.waze",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x33CCFF,
        targets = listOf(
            AppTarget(version = "5.28.4.900"),
        ),
    )
}
