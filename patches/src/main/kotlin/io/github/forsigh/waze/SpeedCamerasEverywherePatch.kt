package io.github.forsigh.waze

import app.morphe.patcher.patch.bytecodePatch
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE

/**
 * Speed cameras everywhere (new row, ours).
 *
 * Two non-conflicting halves behind ONE Forsigh Patches switch (Alerts section, starts off, restart):
 *  1. Config keys it OWNS exclusively (none of these keys is written by any other patch in the
 *     bundle, verified against all record* calls and bare key strings; so no two panel switches
 *     share a cfg_<KEY> flag and Enable police & enforcement alerts / Cameras & hazards never fight it):
 *       - DANGER_ZONE_ENABLED (false -> true: Waze's client danger-zone layer, routing/dt.i + native store)
 *       - AVERAGE_SPEED_CAMERA_SPEEDOMETER_ENABLED (false -> true: average speed in speedometer feed)
 *       - DANGER_ZONE_ALERTS, DANGER_ZONE_ALERTS_ENABLED and the map/notification flags for red-light,
 *         stop-sign and speed+red-light cameras (pinned on against server rollbacks; Waze's own
 *         settings toggles still win through ConfigGate's chosen value).
 *     ENFORCEMENT_ALERTS and POLICE are deliberately NOT touched here - they belong to "Enable police
 *     & enforcement alerts" ("enf") and remain switchable on their own.
 *  2. Our existing Radarbot external camera feed: Radars.enabled() also honours this row's switch
 *     through ConfigGate.isOn(DANGER_ZONE_ENABLED), and the panel's configRow toggle calls
 *     Radars.externalSupplyChanged. That brings Radarbot's exact fixed/red-light camera positions
 *     (map icons, phone card + beep, Android Auto car card via our radarbotPatch dependency) to
 *     countries such as France where Waze's servers only send DANGER_ZONE items instead of CAMERA.
 *
 * Limit honesty: client flags cannot turn a server-side DANGER_ZONE item back into a Waze CAMERA item;
 * exact positions come from the external Radarbot feed half, not from Waze's servers. Warn users in
 * the description/README that camera warnings are restricted in some countries.
 *
 * PROVENANCE: cross-checked against bearinmindcat/morphe-patches v2.10.6 (GPLv3, SpeedCamerasEverywhere
 * row used only the two enf-owned keys; our row deliberately does NOT duplicate those two and adds
 * its own key ownership and Radarbot bridge). Emitted via our ConfigOps/ConfigGate. See CREDITS.md.
 */
@Suppress("unused")
val speedCamerasEverywherePatch = bytecodePatch(
    name = "Speed cameras everywhere",
    description = "Turns on Waze's danger-zone layer and extra camera alert flags and runs our Speed cameras feed for exact camera pins and alerts where Waze only sends zones. Switch in Forsigh Patches (starts off; check local law).",
    default = true,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Map & Alerts")

    // radarbotPatch brings forsighSettingsPatch, mapOverlayPatch and the car-card / route hooks; all
    // declare compatibility with both 5.29.5.0 and 5.30.0.0 (COMPATIBILITY_WAZE_529 covers both).
    dependsOn(configOverridesPatch, radarbotPatch)

    execute {
        markPresent("speed-cameras-everywhere")
        recordBoolean(
            "sce", true,
            "CONFIG_VALUE_DANGER_ZONE_ENABLED",
            "CONFIG_VALUE_DANGER_ZONE_ALERTS",
            "CONFIG_VALUE_DANGER_ZONE_ALERTS_ENABLED",
            "CONFIG_VALUE_MAP_SHOW_RED_LIGHT_CAMERAS",
            "CONFIG_VALUE_MAP_SHOW_STOP_SIGN_CAMERAS",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_SPEED_AND_RED_LIGHT_CAMERAS",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_SPEED_AND_RED_LIGHT_CAMERAS_SOUND_ENABLED",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_RED_LIGHT_CAMERAS",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_RED_LIGHT_CAMERAS_SOUND_ENABLED",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_STOP_SIGN_CAMERAS",
            "CONFIG_VALUE_NOTIFICATIONS_ON_ROUTE_STOP_SIGN_CAMERAS_SOUND_ENABLED",
            "CONFIG_VALUE_AVERAGE_SPEED_CAMERA_SPEEDOMETER_ENABLED",
        )
        println("speedCamerasEverywherePatch: 12 unowned camera/danger-zone keys recorded (starts off in Forsigh Patches)")
    }
}
