package io.github.forsigh.waze

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.stringOption
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE

/**
 * Resume drive prompt (experimental).
 *
 * Waze offers to pick the last trip back up when it comes back to life - on the phone start screen
 * and on the Android Auto card ("Resume drive" / "No"). The offer is driven from native: Waze's
 * native layer calls `ResumeDriveNativeManagerBase.handleResumeDriveCallbackResultJNI([B)`; the
 * body parses the place and posts `ResumeDriveNativeManager.c(world)` onto the main looper, which
 * emits the event the start-screen view model and the car presenter turn into the card. When the
 * native layer has no trip to resume it calls `handleNoResumeDriveResultJNI()`, which posts
 * `ResumeDriveNativeManager.b()` and emits the "nothing to resume" marker.
 *
 * `hide` resolves the callback as "nothing to resume" through `handleNoResumeDriveResultJNI()`
 * instead of returning silently. A bare `return-void` (the 0.30.77-dev.1/dev.2 shape) left the flow
 * with no event at all and was reported to make GO NOW load briefly and drop back to the map
 * (issue #52). Calling the no-result hook keeps the flow terminating the way stock does when there
 * is no last trip.
 *
 * Issue #51 made the row default-included with the switch starting ON (stock). After the #52
 * report the row is Experimental and out of the default selection again; opting in installs the
 * switch, which starts OFF (prompt hidden) like the row always did, and turning it on restores
 * stock behaviour.
 *
 * Known limitation: the same flow feeds Waze's own "this place is in recents, resume it quietly"
 * attempt, so hiding the prompt also drops that silent resume.
 */
@Suppress("unused")
val resumeDrivePromptPatch = bytecodePatch(
    name = "Resume drive prompt",
    description = "Stops Waze asking to resume the last trip. Experimental (issue #52): hiding it can stop GO NOW from starting navigation.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Experimental")

    dependsOn(featureFlagPatch("resume_drive_prompt"))

    // The row is read at runtime, so the settings extension has to be in the APK.
    dependsOn(forsighSettingsPatch)

    val mode by stringOption(
        "mode", "hide",
        mapOf(
            "Never ask (hide the prompt)" to "hide",
            "Leave it alone (stock)" to "stock",
        ),
        title = "When Waze offers to resume the last trip",
        description = "Hide: installs the switch; the prompt is hidden until you turn the switch on. Stock: no switch, Waze behaves as shipped.",
    )

    execute {
    markPresent("resume-drive-prompt")
        val chosen = mode ?: "hide"
        requireChoice("resumeDrivePromptPatch", "mode", chosen, setOf("hide", "stock"))
        if (chosen == "stock") {
            println("resumeDrivePromptPatch: stock selected, nothing to do")
            return@execute
        }

        val fingerprint = Fingerprint(
            definingClass = "Lcom/waze/resume_drive/ResumeDriveNativeManagerBase;",
            name = "handleResumeDriveCallbackResultJNI",
            returnType = "V",
        )
        // `fingerprint.method` throws when the class or method is gone, so a moved anchor fails the
        // run loudly instead of reporting a prompt that was never hidden.
        val method = fingerprint.method

        val body = method.implementation
        if (body == null || body.registerCount < 2) {
            throw app.morphe.patcher.patch.PatchException(
                "resumeDrivePromptPatch: the resume callback has no room for a local register - " +
                    "refusing to gate it"
            )
        }
        // The switch starts OFF (prompt hidden) and is read on every callback, so a change applies
        // right away without a restart. Hiding resolves the flow as "nothing to resume" through the
        // no-result hook: a bare return-void froze the flow and stopped GO NOW from starting
        // navigation (issue #52).
        method.addInstructions(
            0,
            """
                invoke-static {}, Lio/github/forsigh/waze/extension/audioapps/settings/ForsighSettings;->resumeDrivePromptHidden()Z
                move-result v0
                if-eqz v0, :keep_resume
                invoke-virtual {p0}, Lcom/waze/resume_drive/ResumeDriveNativeManagerBase;->handleNoResumeDriveResultJNI()V
                return-void
                :keep_resume
            """.trimIndent(),
        )
                println(
            "resumeDrivePromptPatch: resume callback gated on the Forsigh Waze Settings switch, " +
                "answering no-result while hidden at ${method.definingClass}->${method.name}"
        )
    }
}
