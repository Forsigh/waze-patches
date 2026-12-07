package io.github.forsigh.waze

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE_529

/**
 * Runtime half lives in the same extension dex as Alert distances
 * (`extensions/waze/alert-distances`, shipped by the shared Mod settings patch). Enabling just this
 * row gives the Radarbot camera feed, its card and the Radarmod sheet (Settings > Mod settings) with
 * the feed switch; Alert distances adds its own entry.
 *
 * Data: Radarbot's public CloudFront mirror of the radars_v3 feed (one ';'-separated record file
 * per country, every byte shifted by +0x10 - undone in the extension). 170+ countries share one
 * record layout; ETag-conditional refresh on every Waze start, forced full download past seven days,
 * automatic loading of countries entered mid-drive. Nothing is bundled in the patch: phones fetch at
 * runtime.
 */
private const val ALERT_DISTANCES = "Lio/github/forsigh/waze/extension/alertdistances/AlertDistances;"

@Suppress("unused")
val radarbotConnectPatch = bytecodePatch(
    name = "Connect Waze to Radarbot",
    description = "Loads Radarbot's country speed-camera databases (170+ countries, refreshed weekly and " +
        "when entering a new country) and shows a card about 1 km before each fixed camera: type, " +
        "limit, your speed, reliability and distance left. Switch in Settings > Mod settings > " +
        "Radarmod. Works on its own; pair with Alert distances for alert priorities and distances.",
    default = false,
) {
    // The settings hooks this row relies on are anchored on 5.29's obfuscated classes; no 5.28 path.
    compatibleWith(COMPATIBILITY_WAZE_529)
    category("Map & Alerts")

    // The feed ships inside the shared extension dex, with the Mod settings entry that holds its switch.
    dependsOn(modSettingsPatch)

    execute {
        enableModFeature("radarbotOn")

        // Re-run on every server config sync. Idempotent: Radars.start guards on a started flag, so
        // stacking with the Alert distances hook (onConfigSynced) cannot double-start anything.
        hookConfigSync("invoke-static {}, $ALERT_DISTANCES->connectRadarbot()V", "radarbotConnect")

        // The feed must not wait for the server config sync: on flaky networks the sync can take
        // minutes (or fail), leaving the cards dark while Waze is perfectly usable. MainActivity.onCreate
        // starts it at launch instead; the config-sync hook above stays as the re-apply path.
        val main = runCatching { mutableClassDefBy("Lcom/waze/MainActivity;") }.getOrNull()
        val onCreate = main?.methods?.singleOrNull { m ->
            m.name == "onCreate" && m.parameterTypes.singleOrNull() == "Landroid/os/Bundle;" &&
                m.returnType == "V" && m.implementation != null
        }
        if (onCreate != null) {
            onCreate.addInstructions(0, "invoke-static {}, $ALERT_DISTANCES->connectRadarbot()V")
            println("radarbotConnectPatch: MainActivity.onCreate hooked (feed starts at launch)")
        } else {
            println("radarbotConnectPatch: WARNING - MainActivity.onCreate not found; feed waits for the config sync")
        }
    }
}
