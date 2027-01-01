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

private const val OBSERVE_HELPER = "uaRepeatOverspeedObserve"

/**
 * The speedometer alert player and its state flow are obfuscated differently in the two builds:
 * 5.30 has ca/{d,c,b,i} behind flow ca/r with state holder ca/s; 5.29 has bz/{d,c,b,i} behind
 * flow bz/s with state holder bz/t. The code shapes are identical.
 */
private data class AlertTarget(
    val flowClass: String,
    val holderClass: String,
    val playerClass: String,
    val alertStateClass: String,
    val lastAlertClass: String,
    val driveStateClass: String,
)

private val TARGET_530 = AlertTarget(
    flowClass = "Lcom/waze/ca/r;",
    holderClass = "Lcom/waze/ca/s;",
    playerClass = "Lcom/waze/ca/d;",
    alertStateClass = "Lcom/waze/ca/c;",
    lastAlertClass = "Lcom/waze/ca/b;",
    driveStateClass = "Lcom/waze/ca/i;",
)

private val TARGET_529 = AlertTarget(
    flowClass = "Lcom/waze/bz/s;",
    holderClass = "Lcom/waze/bz/t;",
    playerClass = "Lcom/waze/bz/d;",
    alertStateClass = "Lcom/waze/bz/c;",
    lastAlertClass = "Lcom/waze/bz/b;",
    driveStateClass = "Lcom/waze/bz/i;",
)

private object SpeedAlertFlow530Fingerprint : Fingerprint(
    definingClass = "Lcom/waze/ca/r;",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Lg/d/e;"),
    filters = listOf(string("updating state: ")),
)

private object SpeedAlertFlow529Fingerprint : Fingerprint(
    definingClass = "Lcom/waze/bz/s;",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Lg/d/e;"),
    filters = listOf(string("updating state: ")),
)

/**
 * Repeat overspeed alert (opt-in).
 *
 * Waze's own speed-limit sound lives in `com.waze.ca.d` (5.30) / `com.waze.bz.d` (5.29), the
 * "Speedometer audio alert player". Its state keeps the current limit and `LastAlert(limit,
 * timestamp)`. `c()` plays a beep when there is no previous alert, or when 180 s (same limit) /
 * 30 s (new limit) have passed. Slowing back under the threshold never clears `LastAlert`, so a
 * later exceed on the same limit stays silent for the whole three-minute window; the reporter
 * sees one beep per road.
 *
 * The flow update receives the full drive state, including `i`, Waze's overSpeedWithOffset flag.
 * We add [OBSERVE_HELPER] to the alert player and call it on every update before the existing
 * alert decision. While the flag is false it clears only `LastAlert` and keeps the current
 * limit. The next crossing then takes the "no previous alert" path in `c()` and beeps
 * immediately. While over the threshold it does nothing, so the stock three-minute repeat
 * cadence stays untouched.
 */
val repeatOverspeedAlertPatch: Patch = bytecodePatch(
    name = "Repeat overspeed alert",
    description = "Beeps again when you slow under the alert threshold and go back over it on the same speed limit.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Driving & Voice")

    execute {
        val target: AlertTarget
        val flow: MutableMethod
        when {
            SpeedAlertFlow530Fingerprint.methodOrNull != null -> {
                target = TARGET_530
                flow = SpeedAlertFlow530Fingerprint.method
            }
            SpeedAlertFlow529Fingerprint.methodOrNull != null -> {
                target = TARGET_529
                flow = SpeedAlertFlow529Fingerprint.method
            }
            else -> throw PatchException("repeatOverspeedAlertPatch: speed-limit alert flow not found")
        }

        val player = mutableClassDefBy(target.playerClass)
        if (player.methods.any { it.name == OBSERVE_HELPER }) {
            throw PatchException("repeatOverspeedAlertPatch: $OBSERVE_HELPER already exists")
        }

        val observe = MutableMethod(
            ImmutableMethod(
                target.playerClass,
                OBSERVE_HELPER,
                listOf(ImmutableMethodParameter(target.driveStateClass, null, null)),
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
            iget-boolean v0, p1, ${target.driveStateClass}->i:Z
            if-nez v0, :over
            iget-object v0, p0, ${target.playerClass}->h:${target.alertStateClass}
            const/4 p1, 0x0
            const/4 v1, 0x0
            const/4 v2, 0x1
            invoke-static {v0, p1, v1, v2}, ${target.alertStateClass}->c(${target.alertStateClass}Ljava/lang/Integer;${target.lastAlertClass}I)${target.alertStateClass}
            move-result-object v0
            iput-object v0, p0, ${target.playerClass}->h:${target.alertStateClass}
            :over
            return-void
            """.trimIndent(),
        )
        player.methods.add(observe)

        fun methodCallAt(instruction: Any?): MethodReference? =
            ((instruction as? ReferenceInstruction)?.reference as? MethodReference)

        val updateAt = flow.implementation?.instructions?.indexOfFirst { instruction ->
            val call = methodCallAt(instruction)
            call != null && call.definingClass == target.holderClass && call.name == "f" &&
                call.parameterTypes == listOf(target.holderClass, "I") && call.returnType == "V"
        } ?: -1
        if (updateAt < 0) {
            throw PatchException("repeatOverspeedAlertPatch: speed-limit flow update not found")
        }
        flow.addInstructions(
            updateAt + 1,
            """
            invoke-static {v2}, ${target.holderClass}->d(${target.holderClass})${target.playerClass}
            move-result-object v4
            invoke-virtual {v4, v3}, ${target.playerClass}->$OBSERVE_HELPER(${target.driveStateClass})V
            """.trimIndent(),
        )
    }
}
