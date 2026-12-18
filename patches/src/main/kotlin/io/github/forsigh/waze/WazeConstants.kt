package io.github.forsigh.waze

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

/**
 * App compatibility declarations for Waze (com.waze).
 *
 * One bundle, two Waze builds, neither hidden: 5.30.0.0 and 5.29.5.0. Newest first, so the
 * Manager offers 5.30.0.0 first. Nothing here is flagged experimental; both versions are
 * unflagged and a user on either gets the whole row list without touching a setting.
 *
 * Every row declared against [COMPATIBILITY_WAZE] is proven on both APKs. A row that only exists
 * on one build declares its own single-version compatibility ([COMPATIBILITY_WAZE_529]) so
 * Morphe reports it `incompatible` on the other build and skips it.
 */
object WazeConstants {
    val COMPATIBILITY_WAZE = Compatibility(
        name = "Waze",
        packageName = "com.waze",
        // Waze is distributed on APKMirror as an APKM bundle. Kept in sync so Morphe Manager
        // redirects the user to the correct download page.
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x33CCFF,
        // Newest first, then the previous build. Both unflagged on purpose: a user on either version
        // gets the whole row list without touching a setting.
        targets = listOf(
            AppTarget(version = "5.30.0.0", minSdk = 29),
            AppTarget(version = "5.29.5.0", minSdk = 29),
        ),
    )

    /** The 5.29.5/5.30 family, for rows that need the newer hooks. */
    val COMPATIBILITY_WAZE_529 = Compatibility(
        name = "Waze",
        packageName = "com.waze",
        apkFileType = ApkFileType.APKM,
        appIconColor = 0x33CCFF,
        targets = listOf(
            AppTarget(version = "5.30.0.0", minSdk = 29),
            AppTarget(version = "5.29.5.0", minSdk = 29),
        ),
    )
}
