package io.github.forsigh.waze

import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.stringOption
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE

/**
 * Full reporting menu (issue #82, Waze 5.30 only).
 *
 * Waze 5.30 picks one of three reporting menus from the server-synced reporting proficiency:
 *   NOVICE (10)       -> 3 categories: Traffic, Police, Hazard
 *   INTERMEDIATE (20) -> 6 categories, still not the full menu
 *   UNKNOWN (0), ADVANCED (30), EXPERT (40) -> full menu
 *
 * The decision happens in `reports_v2.presentation.cb.n` from
 * `CONFIG_VALUE_REPORTING_FTE_REPORTER_EFFECTIVE_PROFICIENCY`, read through the ordinary Long
 * config getter. This row forces that key to 0, 30 or 40, so Waze sees a proficiency that opens
 * the full reporting menu on the phone and on Android Auto (the car reads the same state).
 *
 * The value is also selectable in Forsigh Patches. `ConfigGate` answers the getter at runtime, so
 * the panel switch and its value picker override the value baked at patch time.
 */
@Suppress("unused")
val fullReportingMenuPatch = bytecodePatch(
    name = "Full reporting menu",
    description = "Shows every reporting category instead of Waze's simplified Traffic/Police/Hazard menu. Choose the reporting proficiency Waze sees: Unknown (0), Advanced (30) or Expert (40).",
    default = false,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Driving & Voice")

    dependsOn(configOverridesPatch, forsighSettingsPatch)

    val proficiency by stringOption(
        "proficiency",
        "unknown",
        mapOf(
            "Unknown (0)" to "unknown",
            "Advanced (30)" to "advanced",
            "Expert (40)" to "expert",
        ),
        title = "Reporting proficiency",
        description = "The proficiency value Waze reads. All three open the full reporting menu.",
    )

    execute {
        markPresent("full-reporting-menu")
        // Non-numeric option tokens: the Manager hands -O values through a number parser, so
        // "0" / "30" / "40" would arrive as Integer and the stringOption would silently stay on
        // its default. The numeric values go into the config key below.
        val token = proficiency ?: "unknown"
        requireChoice("fullReportingMenuPatch", "proficiency", token, setOf("unknown", "advanced", "expert"))
        val value = when (token) {
            "unknown" -> 0L
            "advanced" -> 30L
            else -> 40L
        }
        recordLong("rfm", "CONFIG_VALUE_REPORTING_FTE_REPORTER_EFFECTIVE_PROFICIENCY" to value)
        patchLog("fullReportingMenuPatch: effective reporting proficiency = $value ($token)")
    }
}
