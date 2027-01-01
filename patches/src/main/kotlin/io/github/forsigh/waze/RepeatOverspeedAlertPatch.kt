package io.github.forsigh.waze

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.string
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE

private const val ALERT_PLAYER = "Lcom/waze/ca/d;"
private const val ALERT_STATE = "Lcom/waze/ca/c;"
private const val LAST_ALERT = "Lcom/waze/ca/b;"
private const val DRIVE_STATE = "Lcom/waze/ca/i;"
private const val FLOW_STATE = "Lcom/waze/ca/s;"
private const val OBSERVE_HELPER = "uaRepeatOverspeedObserve"

private object SpeedAlertFlowFingerprint : Fingerprint(
    definingClass = "Lcom/waze/ca/r;",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Lg/d/e;"),
    filters = listOf(string("updating state: ")),
)

/**
 * Repeat overspeed alert (opt-in, Waze 5.30 only).
 *
 * Waze's own speed-limit sound lives in `com.waze.ca.d` (the "Speedometer audio alert player").
 * Its state keeps the current limit and `LastAlert(limit, timestamp)`. `c()` plays a beep when
 * there is no previous alert, or when 180 s (same limit) / 30 s (new limit) have passed. Slowing
 * back under the threshold never clears `LastAlert`, so a later exceed on the same limit stays
 * silent for the whole three-minute window; the reporter sees one beep per road.
 *
 * The flow update `com.waze.ca.r.emit` receives the full `com.waze.ca.i` state, including `i`,
 * Waze's overSpeedWithOffset flag. We add [OBSERVE_HELPER] to the alert player and call it on
 * every update before the existing alert decision. While the flag is false it clears only
 * `LastAlert` and keeps the current limit. The next crossing then takes the "no previous alert"
 * path in `c()` and beeps immediately. While over the threshold it does nothing, so the stock
 * three-minute repeat cadence stays untouched.
 */
val repeatOverspeedAlertPatch: Patch = bytecodePatch(
    name = "Repeat overspeed alert",
    description = "Beeps again when you slow under the alert threshold and go back over it on the same speed limit.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Driving & Voice")

    dependsOn(forsighSettingsPatch)

    execute {
        markPresent("repeat-overspeed-alert")
        val flow = SpeedAlertFlowFingerprint.method
        val player = mutableClassDefBy(ALERT_PLAYER)
        if (player.methods.any { it.name == OBSERVE_HELPER }) {
            throw PatchException("repeatOverspeedAlertPatch: $OBSERVE_HELPER already exists")
        }

        val observe = MutableMethod(
            ImmutableMethod(
                ALERT_PLAYER,
                OBSERVE_HELPER,
                listOf(ImmutableMethodParameter(DRIVE_STATE, null, null)),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                emptySet(),
                emptySet(),
                ImmutableMethodImplementation(5, emptyList(), emptyList(), emptyList()),
            ),
        )
        observe.addInstructions(
            0,
            """
            const-string v0, "repeat_overspeed_alert_on"
            const/4 v1, 0x1
            invoke-static {v0, v1}, Lio/github/forsigh/waze/extension/audioapps/settings/ForsighSettings;->flag(Ljava/lang/String;Z)Z
            move-result v0
            if-eqz v0, :over
            iget-boolean v0, p1, $DRIVE_STATE->i:Z
            if-nez v0, :over
            iget-object v0, p0, $ALERT_PLAYER->h:$ALERT_STATE
            const/4 p1, 0x0
            const/4 v1, 0x0
            const/4 v2, 0x1
            invoke-static {v0, p1, v1, v2}, $ALERT_STATE->c(${ALERT_STATE}Ljava/lang/Integer;${LAST_ALERT}I)$ALERT_STATE
            move-result-object v0
            iput-object v0, p0, $ALERT_PLAYER->h:$ALERT_STATE
            :over
            return-void
            """.trimIndent(),
        )
        player.methods.add(observe)

        fun methodCallAt(instruction: Any?): MethodReference? =
            ((instruction as? ReferenceInstruction)?.reference as? MethodReference)

        val updateAt = flow.implementation?.instructions?.indexOfFirst { instruction ->
            val call = methodCallAt(instruction)
            call != null && call.definingClass == FLOW_STATE && call.name == "f" &&
                call.parameterTypes == listOf(FLOW_STATE, "I") && call.returnType == "V"
        } ?: -1
        if (updateAt < 0) {
            throw PatchException("repeatOverspeedAlertPatch: speed-limit flow update not found")
        }
        flow.addInstructions(
            updateAt + 1,
            """
            invoke-static {v2}, $FLOW_STATE->d($FLOW_STATE)$ALERT_PLAYER
            move-result-object v4
            invoke-virtual {v4, v3}, $ALERT_PLAYER->$OBSERVE_HELPER($DRIVE_STATE)V
            """.trimIndent(),
        )
    }
}
