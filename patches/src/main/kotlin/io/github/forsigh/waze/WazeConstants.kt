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
        // One version per release, on purpose. A bundle is verified against exactly one Waze
        // build, and the Manager's version column is the only thing that stops someone pointing a
        // new bundle at an old APK. This line moves only after the whole row set has been re-checked
        // on the new build - 0.30.69-dev.7: 38/38 selectable rows apply on 5.29.0.0, 0 broken branch
        // targets, config keys verified in the dex.
        // When a new Waze version is verified, cut a new bundle and move this line with it - never
        // widen the list to cover builds nobody tested.
        targets = listOf(
            // Experimental on purpose: this bundle runs on Waze 5.29, which has not been through a
            // physical-device release cycle yet. Flagging the target (not the release) is what makes
            // Morphe Manager label the 5.29 entry experimental in the version picker, so a user
            // choosing between 5.28 (stable, bundle 0.30.67) and 5.29 sees which one is which.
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
