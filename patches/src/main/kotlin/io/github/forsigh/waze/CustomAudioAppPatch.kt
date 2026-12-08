package io.github.forsigh.waze

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.patch.BytecodePatchContext
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.string
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import io.github.forsigh.waze.WazeConstants.COMPATIBILITY_WAZE
import org.w3c.dom.Element

/**
 * Any app with an Android media browser service as a Waze audio partner.
 *
 * Waze normally only talks to apps that ship its own SDK and answer the `com.waze.sdk.audio.ACTION_INIT`
 * broadcast. This row skips that contract for the apps the user picks inside Waze:
 *
 *  1. the picked packages (kept in Waze's own storage by the extension) join the partner map with the
 *     audio-only scope `0x200000` (no transport flags, so Waze never asks for navigation data);
 *  2. Waze's "is this partner installed" checks answer yes for them;
 *  3. when Waze connects, the entry is registered straight away instead of waiting for a callback
 *     that will never come;
 *  4. a synthetic "Add app" tile sits in the audio panel and opens the picker;
 *  5. their icons come from the phone, not from Waze's server;
 *  6. the tile is ordered after every app;
 *  7. a picked app whose process died is reconnected (and so restarted) when its tile is tapped.
 *
 * Playback then rides on the app's own `MediaBrowserService`, the same path Android Auto uses, so the
 * app needs nothing from Waze.
 *
 * TECHNIQUE: the three-step approach is pomee4's (`pomee4/waze-audio-patches`, row "Add custom audio
 * app"). This is an independent implementation of it inside our own bundle; the fingerprints, the
 * register call assembly and the guards are ours.
 */

/** Accent Waze paints the entry with; a real value also avoids a resource lookup. */
private const val THEME_COLOR = 0xFF1DB954.toInt()

/**
 * Waze 5.29 names. 5.28's `SdkConfiguration` became the obfuscated `aw` (static partner map `d`,
 * roster rebuild `q()`, panel list `h(Context, boolean)`); the partner entry that was `aw` is now `av`
 * (package in field `a`) and its icon callback `as`.
 */
private const val PARTNER_MODEL = "Lcom/waze/sdk/aw;"
private const val PARTNER_ENTRY = "Lcom/waze/sdk/av;"
private const val ICON_CALLBACK = "Lcom/waze/sdk/as;"
private const val PARTNER_MAP = "$PARTNER_MODEL->d:Ljava/util/Map;"

/** Audio-only scope flag (5.28 `SdkConfiguration`). No transport bits. */
private const val SCOPE_AUDIO = 0x200000

private const val SDK_CONFIGURATION = "Lcom/waze/sdk/SdkConfiguration;"

/** The runtime half, shipped as an extension dex (see `extensions/waze/audio-apps`). */
private const val AUDIO_APPS = "Lio/github/forsigh/waze/extension/audioapps/AudioApps;"
private const val PICKER_ACTIVITY = "io.github.forsigh.waze.extension.audioapps.AudioAppPickerActivity"

/**
 * Manifest half. Android 11+ package visibility: Waze cannot see, let alone browse, an app it has no
 * `<queries>` entry for. Declaring the media browser intent makes every media app on the phone visible
 * without naming any; the picker activity is declared here too since extensions ship no manifest.
 */
private val audioAppVisibilityPatch = resourcePatch {
    execute {
        // The partner list is gated on the audio-extension SDK flags server-side. Without them a
        // build whose server config says off renders an empty list even with the entry inserted.
        recordBoolean(
            "caa", true,
            "CONFIG_VALUE_AUDIO_EXTENSION_SDK_FEATURE_ENABLED",
            "CONFIG_VALUE_AUDIO_EXTENSION_SDK_ON",
        )
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val queries = document.getElementsByTagName("queries").item(0) as Element?
                ?: document.createElement("queries").also { manifest.appendChild(it) }
            val intent = document.createElement("intent")
            intent.appendChild(document.createElement("action").apply {
                setAttribute("android:name", "android.media.browse.MediaBrowserService")
            })
            queries.appendChild(intent)

            val application = document.getElementsByTagName("application").item(0) as Element
            application.appendChild(document.createElement("activity").apply {
                setAttribute("android:name", PICKER_ACTIVITY)
                setAttribute("android:exported", "false")
                setAttribute("android:theme", "@android:style/Theme.Translucent.NoTitleBar")
            })
            println("customAudioAppPatch: media browser <queries> and the picker activity declared")
        }
    }
}

/**
 * Connects to an audio partner:
 *
 * ```java
 * final boolean e(String packageName, String token, Runnable onTimeout) {
 *     boolean spotify = "com.spotify.music".equals(packageName);
 *     Intent intent = g(packageName, token);
 *     ...
 *     handler.postDelayed(onTimeout, 15000L);
 * }
 * ```
 */
private object ConnectAudioPartnerFingerprint : Fingerprint(
    isStatic = false,
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/Runnable;"),
    filters = listOf(
        string("com.spotify.music"),
        literal(15000L),
    ),
)

/** Same class: whether a partner answered the `ACTION_INIT` broadcast. */
private object IsAudioPartnerInstalledFingerprint : Fingerprint(
    classFingerprint = ConnectAudioPartnerFingerprint,
    isStatic = false,
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;"),
    filters = listOf(
        methodCall(definingClass = "this", returnType = "Landroid/content/Intent;"),
        methodCall(
            definingClass = "this",
            parameters = listOf("Landroid/content/Intent;"),
            returnType = "Z",
        ),
    ),
)

/**
 * Called when a partner app binds to `com.waze.sdk.SdkService` and registers itself:
 * `boolean P(Resources, String packageName, String token, Bundle options, Messenger messenger)`.
 */
private object RegisterAudioPartnerFingerprint : Fingerprint(
    isStatic = false,
    returnType = "Z",
    parameters = listOf(
        "Landroid/content/res/Resources;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Landroid/os/Bundle;",
        "Landroid/os/Messenger;",
    ),
    filters = listOf(
        // aw.c(String): the partner entry for this package; aw.w(int): whether its scope is set.
        methodCall(definingClass = PARTNER_MODEL, name = "c", returnType = PARTNER_ENTRY),
        methodCall(definingClass = PARTNER_MODEL, name = "w", returnType = "Z"),
    ),
)

/**
 * `av.g(Context)`: whether this partner is installed. The panel list `aw.h()` drops any entry that
 * answers false here, so a package without Waze's `ACTION_INIT` receiver never reaches the list even
 * when the roster arrays contain it.
 */
private object PartnerInstalledFingerprint : Fingerprint(
    definingClass = PARTNER_ENTRY,
    name = "g",
    isStatic = false,
    returnType = "Z",
    parameters = listOf("Landroid/content/Context;"),
    filters = listOf(string("com.spotify.music")),
)

/** `aw.h(Context, boolean)`: the list the audio partner screen renders. */
private object AudioAppsListFingerprint : Fingerprint(
    definingClass = PARTNER_MODEL,
    name = "h",
    isStatic = true,
    returnType = "Ljava/util/List;",
    parameters = listOf("Landroid/content/Context;", "Z"),
)

/** `av.d(Context, as)`: loads the partner icon from Waze's server; ours are drawn locally. */
private object AudioPartnerIconFingerprint : Fingerprint(
    definingClass = PARTNER_ENTRY,
    name = "d",
    isStatic = false,
    returnType = "V",
    parameters = listOf("Landroid/content/Context;", ICON_CALLBACK),
)

/** `u.onClick(View)`: a tap on a row of the audio panel; field `d` holds the row's package. */
private object PartnerRowClickFingerprint : Fingerprint(
    definingClass = "Lcom/waze/sdk/u;",
    name = "onClick",
    isStatic = false,
    returnType = "V",
    parameters = listOf("Landroid/view/View;"),
)

/** `d.a(d, av, av)`: the comparator that orders the audio panel (connected first, then by name). */
private object AudioPanelOrderFingerprint : Fingerprint(
    definingClass = "Lcom/waze/sdk/d;",
    name = "a",
    isStatic = true,
    returnType = "I",
    parameters = listOf("Lcom/waze/sdk/d;", PARTNER_ENTRY, PARTNER_ENTRY),
)

/** `j.compare(Object, Object)`: the comparator the audio panel sorts its tiles with. */
private object AudioPanelTileComparatorFingerprint : Fingerprint(
    definingClass = "Lcom/waze/sdk/j;",
    name = "compare",
    isStatic = false,
    returnType = "I",
    parameters = listOf("Ljava/lang/Object;", "Ljava/lang/Object;"),
)

/** `d.c()`: builds the list the settings page shows, straight from `aw.h(ctx, true)`. */
private object SettingsAudioListFingerprint : Fingerprint(
    definingClass = "Lcom/waze/sdk/d;",
    name = "c",
    isStatic = false,
    returnType = "V",
    parameters = listOf(),
)

/** `onConnected()` of the media browser callback Waze keeps per non-Spotify app (`com.waze.sdk.a.b`). */
private object MediaBrowserConnectedFingerprint : Fingerprint(
    name = "onConnected",
    isStatic = false,
    returnType = "V",
    parameters = listOf(),
    filters = listOf(string("WazeSdk: Connected to media browser service: ")),
)

/**
 * Same class: the app's media service went away (process killed). Waze only drops the media controller
 * here and keeps the dead browser, so it still counts as connected and is never reconnected:
 *
 * ```java
 * public final void onConnectionSuspended() {
 *     i connection = this.a;
 *     i.C(connection, null); // controller
 *     i.H(connection, null); // transport controls
 * }
 * ```
 */
private object MediaBrowserSuspendedFingerprint : Fingerprint(
    classFingerprint = MediaBrowserConnectedFingerprint,
    name = "onConnectionSuspended",
    isStatic = false,
    returnType = "V",
    parameters = listOf(),
)

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private fun Method.isStaticMethod() = AccessFlags.STATIC.isSet(accessFlags)

/** Whether a branch lands on the instruction at [index]: code inserted before it would be skipped. */
private fun List<Instruction>.isBranchTarget(index: Int): Boolean {
    var address = 0
    val addresses = map { instruction -> address.also { address += instruction.codeUnits } }
    return indices.any { i ->
        (this[i] as? OffsetInstruction)?.let { addresses[i] + it.codeOffset == addresses[index] } == true
    }
}


private object LegacyRegisterAudioPartnerFingerprint : Fingerprint(
    isStatic = false,
    returnType = "Z",
    parameters = listOf(
        "Landroid/content/res/Resources;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Landroid/os/Bundle;",
        "Landroid/os/Messenger;",
    ),
    filters = listOf(
        methodCall(definingClass = SDK_CONFIGURATION, name = "getAppConfig"),
        methodCall(definingClass = SDK_CONFIGURATION, name = "isWhiteListed"),
    ),
)

private object LegacyConnectAudioPartnerFingerprint : Fingerprint(
    isStatic = false,
    returnType = "Z",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/Runnable;"),
    filters = listOf(
        string("com.spotify.music"),
        literal(15000L),
    ),
)

private object LegacyAudioAppsListFingerprint : Fingerprint(
    definingClass = SDK_CONFIGURATION,
    name = "getPartnerAudioApps",
    isStatic = true,
    returnType = "Ljava/util/List;",
    parameters = listOf("Landroid/content/Context;", "Z"),
)

/**
 * The 5.28 body: `SdkConfiguration` still exists there, so the row appends the package to its
 * partner arrays, teaches the installed check and registers on connect. Unchanged from 0.30.74.
 */
private fun BytecodePatchContext.registerCustomAudioApp528() {
    val packageName = audioAppPackageOption.value!!
    val appName = audioAppNameOption.value!!

        // region 1: append the package to the arrays Waze turns into partner entries.

        val configClass = mutableClassDefBy(SDK_CONFIGURATION)
        val implementation: MutableMethodImplementation
        val host: com.android.tools.smali.dexlib2.iface.Method
        val instance: String
        val registers: Triple<Int, Int, Int>
        val insertIndex: Int

        val partnersMethod = configClass.methods.firstOrNull {
            it.name == "getPartners" && it.parameterTypes.isEmpty() &&
                it.returnType == "Ljava/util/List;"
        }
        if (partnersMethod != null) {
            host = partnersMethod
            implementation = partnersMethod.implementation
                ?: throw PatchException("customAudioAppPatch: getPartners() has no body")
            instance = "p0"
            registers = Triple(5, 6, 7)
            // Must land before `array-length`, not before `new-array`: getPartners sizes the au[]
            // from the length it read off PackageNames, so appending after that read adds an entry
            // the loop never copies.
            insertIndex = implementation.instructions.indexOfFirst { it.opcode == Opcode.ARRAY_LENGTH }
            if (insertIndex < 0) throw PatchException(
                "customAudioAppPatch: getPartners() no longer measures the partner arrays"
            )
        } else {
            host = configClass.methods.firstOrNull { it.name == "updateAppList" }
                ?: throw PatchException(
                    "customAudioAppPatch: neither getPartners() nor updateAppList() is present"
                )
            implementation = host.implementation
                ?: throw PatchException("customAudioAppPatch: updateAppList() has no body")
            val instructions = implementation.instructions
            val configIndex = instructions.indexOfFirst { instruction ->
                (instruction as? ReferenceInstruction)?.reference?.toString()
                    ?.contains("configGetSdkConfigurationNTV") == true
            }
            if (configIndex < 0) throw PatchException(
                "customAudioAppPatch: updateAppList() no longer fetches the SDK configuration"
            )
            instance = "v" + host.getInstruction<OneRegisterInstruction>(configIndex + 1).registerA
            registers = Triple(10, 9, 8)
            val hashMapIndex = instructions.drop(configIndex).indexOfFirst { instruction ->
                instruction.opcode == Opcode.NEW_INSTANCE &&
                    (instruction as? ReferenceInstruction)?.reference?.toString()
                        ?.contains("Ljava/util/HashMap;") == true
            }
            if (hashMapIndex < 0) throw PatchException(
                "customAudioAppPatch: updateAppList() no longer builds its app config map"
            )
            insertIndex = configIndex + hashMapIndex
        }
        if (implementation.registerCount <= registers.third) throw PatchException(
            "customAudioAppPatch: ${host.name} has only ${implementation.registerCount} registers"
        )

        val (rArray, rIndex, rValue) = registers
        fun stringArray(field: String, values: List<String>): String = buildString {
            append("iget-object v$rArray, $instance, $SDK_CONFIGURATION->$field:[Ljava/lang/String;\n")
            append("array-length v$rIndex, v$rArray\n")
            append("add-int/lit8 v$rIndex, v$rIndex, ${values.size}\n")
            append("invoke-static {v$rArray, v$rIndex}, Ljava/util/Arrays;->copyOf([Ljava/lang/Object;I)[Ljava/lang/Object;\n")
            append("move-result-object v$rArray\n")
            append("check-cast v$rArray, [Ljava/lang/String;\n")
            append("array-length v$rIndex, v$rArray\n")
            append("add-int/lit8 v$rIndex, v$rIndex, -${values.size}\n")
            values.forEachIndexed { position, value ->
                if (position > 0) append("add-int/lit8 v$rIndex, v$rIndex, 0x1\n")
                append("const-string v$rValue, \"$value\"\n")
                append("aput-object v$rValue, v$rArray, v$rIndex\n")
            }
            append("iput-object v$rArray, $instance, $SDK_CONFIGURATION->$field:[Ljava/lang/String;\n")
        }
        fun intArray(field: String, values: List<Int>): String = buildString {
            append("iget-object v$rArray, $instance, $SDK_CONFIGURATION->$field:[I\n")
            append("array-length v$rIndex, v$rArray\n")
            append("add-int/lit8 v$rIndex, v$rIndex, ${values.size}\n")
            append("invoke-static {v$rArray, v$rIndex}, Ljava/util/Arrays;->copyOf([II)[I\n")
            append("move-result-object v$rArray\n")
            append("array-length v$rIndex, v$rArray\n")
            append("add-int/lit8 v$rIndex, v$rIndex, -${values.size}\n")
            values.forEachIndexed { position, value ->
                if (position > 0) append("add-int/lit8 v$rIndex, v$rIndex, 0x1\n")
                append("const v$rValue, 0x${value.toString(16)}\n")
                append("aput v$rValue, v$rArray, v$rIndex\n")
            }
            append("iput-object v$rArray, $instance, $SDK_CONFIGURATION->$field:[I\n")
        }

        host.addInstructions(
            insertIndex,
            buildString {
                append(stringArray("PackageNames", listOf(packageName)))
                append(stringArray("AppNames", listOf(appName)))
                append(stringArray("InstallationUrls", listOf("https://play.google.com/store/apps/details?id=$packageName")))
                append(intArray("Scopes", listOf(SCOPE_AUDIO)))
            }.trimIndent(),
        )
        println("customAudioAppPatch: appended $packageName to Waze's partner arrays inside ${host.name}")

        if (partnersMethod != null) {
            // getPartners() reads PackageNames.length BEFORE the appends and uses that stale count to
            // size the au[] roster, so the appended entries were dropped from the partner list. Reload
            // the length in the register new-array reads its size from.
            val mutated = host.implementation
                ?: throw PatchException("customAudioAppPatch: getPartners() lost its body")
            val newArrayIndex = mutated.instructions.indexOfFirst { instruction ->
                instruction.opcode == Opcode.NEW_ARRAY &&
                    (instruction as? ReferenceInstruction)?.reference?.toString()
                        ?.contains("/au;") == true
            }
            if (newArrayIndex < 0) throw PatchException(
                "customAudioAppPatch: getPartners() no longer builds its au[] roster"
            )
            val sizeRegister = (implementation.instructions.elementAt(newArrayIndex) as TwoRegisterInstruction).registerB
            host.addInstructions(
                newArrayIndex,
                """
                    iget-object v$sizeRegister, $instance, $SDK_CONFIGURATION->PackageNames:[Ljava/lang/String;
                    array-length v$sizeRegister, v$sizeRegister
                """.trimIndent(),
            )
            println("customAudioAppPatch: roster size reloaded into v$sizeRegister before new-array")
        }

        // endregion

        // region 1b: put the entry straight into the map the list is built from.

        // The arrays feed getPartners() on 5.27.9x, but that list is cached and the map is built once;
        // writing the entry into appConfigs as well removes every dependency on that ordering branch.
        if (partnersMethod != null) {
            val updateMethod = configClass.methods.firstOrNull { it.name == "updateAppList" }
                ?: throw PatchException("customAudioAppPatch: updateAppList() is missing")
            val updateImpl = updateMethod.implementation
                ?: throw PatchException("customAudioAppPatch: updateAppList() has no body")
            val putIndex = updateImpl.instructions.indexOfFirst { instruction ->
                (instruction as? ReferenceInstruction)?.reference?.toString()
                    ?.contains("savePackageScopesToSharedPref") == true
            }
            if (putIndex < 0) throw PatchException(
                "customAudioAppPatch: updateAppList() no longer saves the package scopes"
            )
            updateMethod.apply {
                addInstructions(
                    putIndex,
                    """
                        sget-object v3, Lcom/waze/sdk/SdkConfiguration;->appConfigs:Ljava/util/Map;
                        new-instance v4, Lcom/waze/sdk/aw;
                        const-string v5, "$packageName"
                        const-string v6, "$appName"
                        const v7, 0x200000
                        const-string v8, "https://play.google.com/store/apps/details?id=$packageName"
                        const/4 v9, 0x0
                        invoke-direct/range { v4 .. v9 }, Lcom/waze/sdk/aw;-><init>(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;[B)V
                        invoke-interface { v3, v5, v4 }, Ljava/util/Map;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                    """.trimIndent(),
                )
            }
            println("customAudioAppPatch: $packageName inserted into appConfigs directly")
        }

        // region 1c: guarantee the entry in the list the screen actually renders.

        // getPartnerAudioApps() is the render path. Putting the entry into appConfigs here means the row
        // shows up even if updateAppList() has not run yet in this process.
        try {
            val originalList = LegacyAudioAppsListFingerprint.originalMethod.implementation
                ?: throw PatchException("customAudioAppPatch: getPartnerAudioApps() has no body")
            if (originalList.registerCount - 2 < 7) throw PatchException(
                "customAudioAppPatch: getPartnerAudioApps() has only ${originalList.registerCount - 2} local registers"
            )
            // Read the shape from the original body: the mutable copy does not always expose the same
            // opcode list, which is how the monitor-enter lookup came back empty.
            val monitorIndex = originalList.instructions
                .indexOfFirst { it.opcode == Opcode.MONITOR_ENTER }
            if (monitorIndex < 0) throw PatchException(
                "customAudioAppPatch: getPartnerAudioApps() lost its monitor"
            )
            LegacyAudioAppsListFingerprint.method.apply {
                addInstructions(
                    0,
                    """
                        sget-object v0, Lcom/waze/sdk/SdkConfiguration;->appConfigs:Ljava/util/Map;
                        if-nez v0, :hasMap
                        new-instance v0, Ljava/util/HashMap;
                        invoke-direct { v0 }, Ljava/util/HashMap;-><init>()V
                        sput-object v0, Lcom/waze/sdk/SdkConfiguration;->appConfigs:Ljava/util/Map;
                        :hasMap
                        new-instance v1, Lcom/waze/sdk/aw;
                        const-string v2, "$packageName"
                        const-string v3, "$appName"
                        const v4, 0x200000
                        const-string v5, "https://play.google.com/store/apps/details?id=$packageName"
                        const/4 v6, 0x0
                        invoke-direct/range { v1 .. v6 }, Lcom/waze/sdk/aw;-><init>(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;[B)V
                        invoke-interface { v0, v2, v1 }, Ljava/util/Map;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                    """.trimIndent(),
                )
            }
            println("customAudioAppPatch: $packageName inserted into the audio partner list itself")
        } catch (e: PatchException) {
            println("customAudioAppPatch: getPartnerAudioApps() skipped: ${e.message}")
        }

        // region 2: answer "installed" for this package without its ACTION_INIT receiver.

        // The mutable copy reports a padded frame; the original method carries the real one, and an
        // oversized register here is a VerifyError at class load, not a patch error.
        val installedFrame = IsAudioPartnerInstalledFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: installed check has no body")
        if (installedFrame < 2) throw PatchException(
            "customAudioAppPatch: installed check has only $installedFrame registers"
        )
        IsAudioPartnerInstalledFingerprint.method.apply {
            val registerCount = installedFrame
            val thisRegister = registerCount - 2
            val packageNameRegister = registerCount - 1
            val freeRegister = if (thisRegister > 0) {
                0
            } else {
                val first = getInstruction<OneRegisterInstruction>(0)
                if (first.opcode !in listOf(Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST) ||
                    first.registerA != thisRegister
                ) {
                    throw PatchException(
                        "customAudioAppPatch: no free register in the installed check"
                    )
                }
                thisRegister
            }
            addInstructionsWithLabels(
                0,
                """
                    const-string v$freeRegister, "$packageName"
                    invoke-virtual { v$freeRegister, v$packageNameRegister }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
                    move-result v$freeRegister
                    if-eqz v$freeRegister, :original
                    return v$freeRegister
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: $packageName reports as installed")

        // endregion

        // region 2b: make the entry survive the list filter.

        // getPartnerAudioApps() drops a partner whose aw.g(Context) is false, and that check looks for
        // the ACTION_INIT receiver. We bypass it for this one package. The class only exists on 5.27.9x
        // (5.27.4.900 keeps the check elsewhere), so an absent fingerprint is not an error.
        try {

            val installedFrameAw = PartnerInstalledFingerprint.originalMethod.implementation?.registerCount
                ?: throw PatchException("customAudioAppPatch: partner installed check has no body")
            if (installedFrameAw - 2 < 2) throw PatchException(
                "customAudioAppPatch: partner installed check has ${installedFrameAw - 2} local registers"
            )
            PartnerInstalledFingerprint.method.apply {
                addInstructionsWithLabels(
                    0,
                    """
                        iget-object v0, p0, Lcom/waze/sdk/aw;->a:Ljava/lang/String;
                        const-string v1, "$packageName"
                        invoke-virtual { v1, v0 }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
                        move-result v0
                        if-eqz v0, :original
                        const/4 v0, 0x1
                        return v0
                    """.trimIndent(),
                    ExternalLabel("original", getInstruction(0)),
                )
            }
            println("customAudioAppPatch: $packageName survives the audio partner list filter")

            // endregion

        } catch (e: PatchException) {
            println("customAudioAppPatch: no aw.g(Context) on this base, relying on the installed check")
        }

        // region 3: register the app on connect instead of waiting for the SDK callback.

        val registerMethod = LegacyRegisterAudioPartnerFingerprint.originalMethod
        val sdkManagerClass = LegacyRegisterAudioPartnerFingerprint.originalClassDef
        val sdkManagerGetter = sdkManagerClass.methods.singleOrNull { method ->
            method.isStaticMethod() && method.parameterTypes.isEmpty() &&
                method.returnType == sdkManagerClass.type
        } ?: throw PatchException("customAudioAppPatch: no SDK manager singleton getter")

        val connectClass = LegacyConnectAudioPartnerFingerprint.originalClassDef
        if (AccessFlags.PRIVATE.isSet(registerMethod.accessFlags) &&
            sdkManagerClass.type.substringBeforeLast('/') != connectClass.type.substringBeforeLast('/')
        ) {
            throw PatchException(
                "customAudioAppPatch: the register method is private to another package"
            )
        }

        val connectFrame = LegacyConnectAudioPartnerFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: connect has no body")
        LegacyConnectAudioPartnerFingerprint.method.apply {
            val registerCount = connectFrame
            val localCount = registerCount - 4
            if (localCount < 2) throw PatchException(
                "customAudioAppPatch: not enough registers in the connect method"
            )
            val manager = localCount - 2
            val resources = localCount - 1
            val pkg = localCount
            val token = localCount + 1
            val options = localCount + 2
            val messenger = localCount + 3
            val packageNameParam = localCount + 1
            val tokenParam = localCount + 2
            if (messenger >= registerCount) throw PatchException(
                "customAudioAppPatch: connect needs v$messenger but only has $registerCount registers"
            )

            addInstructionsWithLabels(
                0,
                """
                    const-string v$manager, "$packageName"
                    invoke-virtual { v$manager, v$packageNameParam }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
                    move-result v$manager
                    if-eqz v$manager, :original

                    move-object v$manager, v$packageNameParam
                    move-object v$resources, v$tokenParam
                    move-object v$pkg, v$manager
                    move-object v$token, v$resources

                    new-instance v$options, Landroid/os/Bundle;
                    invoke-direct { v$options }, Landroid/os/Bundle;-><init>()V
                    const-string v$messenger, "themeColor"
                    const v$manager, $THEME_COLOR
                    invoke-virtual { v$options, v$messenger, v$manager }, Landroid/os/Bundle;->putInt(Ljava/lang/String;I)V
                    const/4 v$messenger, 0x0

                    invoke-static { }, ${sdkManagerGetter.toSmali()}
                    move-result-object v$manager
                    invoke-static { }, Landroid/content/res/Resources;->getSystem()Landroid/content/res/Resources;
                    move-result-object v$resources

                    invoke-virtual/range { v$manager .. v$messenger }, ${registerMethod.toSmali()}
                    move-result v$manager
                    return v$manager
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: $packageName registers without the Waze SDK callback")

        // endregion
}

private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z]\\w*(\\.[a-zA-Z]\\w*)+$")

internal val audioAppPackageOption = stringOption(
    key = "audioApp",
    default = "com.music.bitchord",
    title = "Audio app package name",
    description = "Package of an app to add without the picker. It must expose a media browser service, " +
        "the same one Android Auto uses (BitChord, myspoti and other media clients do).",
    required = true,
) { it != null && it.matches(PACKAGE_NAME_REGEX) }

internal val audioAppNameOption = stringOption(
    key = "audioAppName",
    default = "BitChord",
    title = "Audio app name",
    description = "Name Waze shows for that app.",
    required = true,
) { !it.isNullOrBlank() }

@Suppress("unused")
val customAudioAppPatch = bytecodePatch(
    name = "Any audio app as a Waze audio partner",
    description = "Lets you add any music app to Waze's audio player from inside Waze: an \"Add app\" " +
        "tile in the player opens a list of the media apps on your phone. The app only needs a media " +
        "browser service, like Android Auto.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_WAZE)
    category("Audio & Partners")
    dependsOn(audioAppVisibilityPatch)
    dependsOn(configOverridesPatch)
    // The panel only offers "Audio apps" where this row is in the build: the picker activity is
    // declared by audioAppVisibilityPatch, so on any other build the link would be a crash.
    dependsOn(featureFlagPatch("audio_apps"))

    // The settings row owns the extension merge; audio depends on it so the dex is present once.
    dependsOn(forsighSettingsPatch)

    audioAppPackageOption()
    audioAppNameOption()

    execute {
    markPresent("any-audio-app-as-a-waze-audio-partner")
        // 5.28 still has SdkConfiguration and no aw.h; the picker cannot reach it, so that build keeps
        // the manual row exactly as it shipped in 0.30.74.
        if (!hasPartnerModel529()) {
            registerCustomAudioApp528()
            return@execute
        }

        // The manually named app is honoured on 5.29 too, so the option doubles as the fallback for
        // anything the picker does not list.
        registerPartners529(
            listOf(audioAppPackageOption.value!! to audioAppNameOption.value!!),
            SCOPE_AUDIO,
        )

        val modelClass = mutableClassDefBy(PARTNER_MODEL)

        // region 1: fill the partner map from the user's picks.

        // aw.q() rebuilds the map from the server roster, then saves every entry's scope:
        //     SharedPreferences.Editor e = lo.a().getSharedPreferences("com.waze.sdk.scopes", 0).edit();
        // Our entries go in just before that save, so they survive every roster refresh. The hook sits on
        // the "com.waze.sdk.scopes" constant, whose register it is about to overwrite: free there. Not on
        // the context getter one step earlier: the map loop exits by jumping to that getter, so code
        // inserted before it would only be reached by falling through from the loop's back-jump, never.
        val rebuildMethod = modelClass.methods.firstOrNull { method ->
            method.parameterTypes.isEmpty() && method.returnType == "V" &&
                method.implementation?.instructions?.any { instruction ->
                    (instruction as? ReferenceInstruction)?.reference?.toString() == "com.waze.sdk.scopes"
                } == true
        } ?: throw PatchException("customAudioAppPatch: no method of $PARTNER_MODEL saves the partner scopes")
        val rebuildInstructions = rebuildMethod.implementation!!.instructions.toList()
        val scopesIndex = rebuildInstructions.indexOfFirst { instruction ->
            (instruction as? ReferenceInstruction)?.reference?.toString() == "com.waze.sdk.scopes"
        }
        val contextIndex = scopesIndex - 2
        val contextCall = rebuildInstructions.getOrNull(contextIndex)
        val contextResult = rebuildInstructions.getOrNull(contextIndex + 1)
        if (contextCall?.opcode != Opcode.INVOKE_STATIC ||
            ((contextCall as ReferenceInstruction).reference as MethodReference).parameterTypes.isNotEmpty() ||
            contextResult?.opcode != Opcode.MOVE_RESULT_OBJECT
        ) throw PatchException("customAudioAppPatch: ${rebuildMethod.name}() no longer fetches the context before saving the scopes")
        // No branch may land on the constant itself, or the hook would be skipped the same way.
        if (rebuildInstructions.isBranchTarget(scopesIndex)) throw PatchException(
            "customAudioAppPatch: a branch lands on the scopes save in ${rebuildMethod.name}()"
        )
        val freeRegister = (rebuildInstructions[scopesIndex] as OneRegisterInstruction).registerA
        if (freeRegister > 15) throw PatchException(
            "customAudioAppPatch: the free register v$freeRegister in ${rebuildMethod.name}() is out of reach"
        )
        rebuildMethod.addInstructions(
            scopesIndex,
            """
                sget-object v$freeRegister, $PARTNER_MAP
                invoke-static { v$freeRegister }, $AUDIO_APPS->addTo(Ljava/util/Map;)V
            """.trimIndent(),
        )
        println("customAudioAppPatch: picked apps join the partner map after every roster refresh")

        // The list the screen renders. Filling the map here as well means the entries show even when
        // the roster rebuild has not run yet in this process.
        // h() is synchronized through an explicit monitor-enter on aw.class, so its first instruction
        // runs before the lock: a hook there would write the map while q() iterates it on another
        // thread. It goes on the first read of the map after the lock, inside the try block that
        // releases the lock, on the register that read is about to overwrite.
        val listMethod = AudioAppsListFingerprint.method
        val listImplementation = listMethod.implementation
            ?: throw PatchException("customAudioAppPatch: aw.h() has no body")
        val listInstructions = listImplementation.instructions.toList()
        val lockIndex = listInstructions.indexOfFirst { it.opcode == Opcode.MONITOR_ENTER }
        val mapReadIndex = listInstructions.indices.firstOrNull { index ->
            index > lockIndex && listInstructions[index].opcode == Opcode.SGET_OBJECT &&
                (listInstructions[index] as ReferenceInstruction).reference.toString() == PARTNER_MAP
        }
        if (lockIndex < 0 || mapReadIndex == null) throw PatchException(
            "customAudioAppPatch: aw.h() no longer reads the partner map under its lock"
        )
        if (listInstructions.isBranchTarget(mapReadIndex)) throw PatchException(
            "customAudioAppPatch: a branch lands on the partner map read in aw.h()"
        )
        val mapReadAddress = listInstructions.take(mapReadIndex).sumOf { it.codeUnits }
        if (listImplementation.tryBlocks.none { block ->
                mapReadAddress in block.startCodeAddress until block.startCodeAddress + block.codeUnitCount
            }
        ) throw PatchException("customAudioAppPatch: the partner map read in aw.h() is outside its lock's try block")
        val listFree = (listInstructions[mapReadIndex] as OneRegisterInstruction).registerA
        if (listFree > 15) throw PatchException(
            "customAudioAppPatch: the free register v$listFree in aw.h() is out of reach"
        )
        listMethod.addInstructionsWithLabels(
            mapReadIndex,
            """
                sget-object v$listFree, $PARTNER_MAP
                if-nez v$listFree, :hasMap
                new-instance v$listFree, Ljava/util/HashMap;
                invoke-direct { v$listFree }, Ljava/util/HashMap;-><init>()V
                sput-object v$listFree, $PARTNER_MAP
                :hasMap
                invoke-static { v$listFree }, $AUDIO_APPS->addTo(Ljava/util/Map;)V
            """.trimIndent(),
        )
        println("customAudioAppPatch: picked apps join the audio partner list itself")


        // endregion

        // region 2: answer "installed" for our packages without their ACTION_INIT receiver.

        // The mutable copy reports a padded frame; the original method carries the real one, and an
        // oversized register here is a VerifyError at class load, not a patch error.
        val installedFrame = IsAudioPartnerInstalledFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: installed check has no body")
        if (installedFrame < 2) throw PatchException(
            "customAudioAppPatch: installed check has only $installedFrame registers"
        )
        IsAudioPartnerInstalledFingerprint.method.apply {
            val thisRegister = installedFrame - 2
            val packageNameRegister = installedFrame - 1
            val freeRegister = if (thisRegister > 0) {
                0
            } else {
                val first = getInstruction<OneRegisterInstruction>(0)
                if (first.opcode !in listOf(Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST) ||
                    first.registerA != thisRegister
                ) {
                    throw PatchException("customAudioAppPatch: no free register in the installed check")
                }
                thisRegister
            }
            addInstructionsWithLabels(
                0,
                """
                    invoke-static { v$packageNameRegister }, $AUDIO_APPS->isCustom(Ljava/lang/String;)Z
                    move-result v$freeRegister
                    if-eqz v$freeRegister, :original
                    return v$freeRegister
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: picked apps report as installed")

        // endregion

        // region 2b: make the entries survive the list filter.

        // aw.h() drops a partner whose av.g(Context) is false, and that check looks for
        // the ACTION_INIT receiver. We bypass it for our packages.
        val installedFrameAw = PartnerInstalledFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: partner installed check has no body")
        if (installedFrameAw - 2 < 2) throw PatchException(
            "customAudioAppPatch: partner installed check has ${installedFrameAw - 2} local registers"
        )
        PartnerInstalledFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p0, $PARTNER_ENTRY->a:Ljava/lang/String;
                    invoke-static { v0 }, $AUDIO_APPS->isCustom(Ljava/lang/String;)Z
                    move-result v0
                    if-eqz v0, :original
                    const/4 v0, 0x1
                    return v0
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: picked apps survive the audio partner list filter")

        // endregion

        // region 3: register the app on connect instead of waiting for the SDK callback.

        val registerMethod = RegisterAudioPartnerFingerprint.originalMethod
        val sdkManagerClass = RegisterAudioPartnerFingerprint.originalClassDef
        val sdkManagerGetter = sdkManagerClass.methods.singleOrNull { method ->
            method.isStaticMethod() && method.parameterTypes.isEmpty() &&
                method.returnType == sdkManagerClass.type
        } ?: throw PatchException("customAudioAppPatch: no SDK manager singleton getter")

        val connectClass = ConnectAudioPartnerFingerprint.originalClassDef
        if (AccessFlags.PRIVATE.isSet(registerMethod.accessFlags) &&
            sdkManagerClass.type.substringBeforeLast('/') != connectClass.type.substringBeforeLast('/')
        ) {
            throw PatchException("customAudioAppPatch: the register method is private to another package")
        }

        val connectFrame = ConnectAudioPartnerFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: connect has no body")
        ConnectAudioPartnerFingerprint.method.apply {
            val localCount = connectFrame - 4
            if (localCount < 2) throw PatchException(
                "customAudioAppPatch: not enough registers in the connect method"
            )
            val manager = localCount - 2
            val resources = localCount - 1
            val pkg = localCount
            val token = localCount + 1
            val options = localCount + 2
            val messenger = localCount + 3
            val packageNameParam = localCount + 1
            val tokenParam = localCount + 2
            if (messenger >= connectFrame) throw PatchException(
                "customAudioAppPatch: connect needs v$messenger but only has $connectFrame registers"
            )

            addInstructionsWithLabels(
                0,
                """
                    invoke-static { v$packageNameParam }, $AUDIO_APPS->isCustom(Ljava/lang/String;)Z
                    move-result v$manager
                    if-eqz v$manager, :original

                    move-object v$manager, v$packageNameParam
                    move-object v$resources, v$tokenParam
                    move-object v$pkg, v$manager
                    move-object v$token, v$resources

                    new-instance v$options, Landroid/os/Bundle;
                    invoke-direct { v$options }, Landroid/os/Bundle;-><init>()V
                    const-string v$messenger, "themeColor"
                    const v$manager, $THEME_COLOR
                    invoke-virtual { v$options, v$messenger, v$manager }, Landroid/os/Bundle;->putInt(Ljava/lang/String;I)V
                    const/4 v$messenger, 0x0

                    invoke-static { }, ${sdkManagerGetter.toSmali()}
                    move-result-object v$manager
                    invoke-static { }, Landroid/content/res/Resources;->getSystem()Landroid/content/res/Resources;
                    move-result-object v$resources

                    invoke-virtual/range { v$manager .. v$messenger }, ${registerMethod.toSmali()}
                    move-result v$manager
                    return v$manager
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: picked apps register without the Waze SDK callback")

        // endregion

        // region 4: the "Add app" tile opens the picker instead of connecting.

        val clickFrame = PartnerRowClickFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: row click has no body")
        // this + one parameter sit above the locals.
        if (clickFrame - 2 < 1) throw PatchException("customAudioAppPatch: row click has no free register")
        PartnerRowClickFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p0, Lcom/waze/sdk/u;->d:Ljava/lang/String;
                    invoke-static { v0 }, $AUDIO_APPS->handleClick(Ljava/lang/String;)Z
                    move-result v0
                    if-eqz v0, :original
                    return-void
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: the Add app tile opens the picker")

        // endregion

        // region 5: draw our icons locally instead of asking Waze's server, which has none for them.

        val iconFrame = AudioPartnerIconFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: icon loader has no body")
        // this + two parameters sit above the locals.
        if (iconFrame - 3 < 1) throw PatchException("customAudioAppPatch: icon loader has no free register")
        AudioPartnerIconFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p0, $PARTNER_ENTRY->a:Ljava/lang/String;
                    invoke-static { p1, v0 }, $AUDIO_APPS->iconFor(Landroid/content/Context;Ljava/lang/String;)Landroid/graphics/drawable/Drawable;
                    move-result-object v0
                    if-eqz v0, :original
                    invoke-interface { p2, v0 }, $ICON_CALLBACK->a(Landroid/graphics/drawable/Drawable;)V
                    return-void
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: picked apps use their own icon")

        // endregion

        // region 5b: the settings page has no use for the Add app tile.

        // The caller (not aw.h() itself) is the place to drop it: that method reuses its
        // boolean parameter's register for other values, so the flag cannot be read back at the return.
        val settingsMethod = SettingsAudioListFingerprint.method
        val settingsInstructions = settingsMethod.implementation!!.instructions
        val partnersCall = settingsInstructions.indexOfFirst { instruction ->
            (instruction as? ReferenceInstruction)?.reference?.toString()
                ?.contains("$PARTNER_MODEL->h(Landroid/content/Context;Z)") == true
        }
        if (partnersCall < 0 || settingsInstructions[partnersCall + 1].opcode != Opcode.MOVE_RESULT_OBJECT) {
            throw PatchException("customAudioAppPatch: the settings list no longer comes from aw.h()")
        }
        val settingsList = settingsMethod.getInstruction<OneRegisterInstruction>(partnersCall + 1).registerA
        if (settingsList > 15) throw PatchException(
            "customAudioAppPatch: the settings list sits in v$settingsList, out of reach"
        )
        settingsMethod.addInstructions(
            partnersCall + 2,
            "invoke-static { v$settingsList }, $AUDIO_APPS->hideTile(Ljava/util/List;)V",
        )
        println("customAudioAppPatch: the Add app tile is hidden from the settings page")

        // endregion

        // region 6: the Add app tile always comes last in the panel.

        val orderFrame = AudioPanelOrderFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: panel order has no body")
        // Static, three parameters: everything above them is a free local.
        if (orderFrame - 3 < 2) throw PatchException("customAudioAppPatch: panel order has no free registers")
        AudioPanelOrderFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p1, $PARTNER_ENTRY->a:Ljava/lang/String;
                    iget-object v1, p2, $PARTNER_ENTRY->a:Ljava/lang/String;
                    invoke-static { v0, v1 }, $AUDIO_APPS->addTileOrder(Ljava/lang/String;Ljava/lang/String;)I
                    move-result v0
                    if-eqz v0, :original
                    return v0
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: the Add app tile is ordered last in the hub list")

        // The panel itself sorts with its own comparator (this + two Object parameters above the locals).
        val tileOrderFrame = AudioPanelTileComparatorFingerprint.originalMethod.implementation?.registerCount
            ?: throw PatchException("customAudioAppPatch: panel tile comparator has no body")
        if (tileOrderFrame - 3 < 2) throw PatchException(
            "customAudioAppPatch: panel tile comparator has no free registers"
        )
        AudioPanelTileComparatorFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    move-object v0, p1
                    check-cast v0, $PARTNER_ENTRY
                    iget-object v0, v0, $PARTNER_ENTRY->a:Ljava/lang/String;
                    move-object v1, p2
                    check-cast v1, $PARTNER_ENTRY
                    iget-object v1, v1, $PARTNER_ENTRY->a:Ljava/lang/String;
                    invoke-static { v0, v1 }, $AUDIO_APPS->addTileOrder(Ljava/lang/String;Ljava/lang/String;)I
                    move-result v0
                    if-eqz v0, :original
                    return v0
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: the Add app tile is ordered last in the panel")

        // endregion

        // region 7: reconnect a picked app whose process died.

        // An SDK partner comes back through its own ACTION_INIT broadcast; ours never would. When the
        // media service of a picked app dies, tear the browser down with Waze's own teardown: the
        // connection then reads as not connected, and the next time Waze asks for it (a tap on the
        // app's tile, below) it builds a fresh browser, whose bind starts the app again.
        val callbackClass = MediaBrowserSuspendedFingerprint.originalClassDef
        val connectionField = callbackClass.fields.singleOrNull { field ->
            !AccessFlags.STATIC.isSet(field.accessFlags)
        } ?: throw PatchException("customAudioAppPatch: the media callback no longer holds one connection")
        val connectionClass = mutableClassDefBy(connectionField.type)
        val packageField = connectionClass.fields.singleOrNull { field ->
            !AccessFlags.STATIC.isSet(field.accessFlags) && field.type == "Ljava/lang/String;"
        } ?: throw PatchException("customAudioAppPatch: the media connection no longer holds its package")
        // Waze's teardown: disconnects the browser, drops the controller and forgets the connection
        // through the cache's remove(String).
        val teardown = connectionClass.methods.singleOrNull { method ->
            !method.isStaticMethod() && method.parameterTypes.isEmpty() && method.returnType == "V" &&
                method.implementation?.instructions?.any { instruction ->
                    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                    reference != null && reference.definingClass != connectionClass.type &&
                        reference.parameterTypes.map { it.toString() } == listOf("Ljava/lang/String;") &&
                        reference.returnType == "V"
                } == true
        } ?: throw PatchException("customAudioAppPatch: the media connection teardown is missing")
        if (AccessFlags.PRIVATE.isSet(connectionField.accessFlags) ||
            AccessFlags.PRIVATE.isSet(teardown.accessFlags)
        ) throw PatchException("customAudioAppPatch: the media connection members are private")
        // The package field is private; the callback sits in the same package, so package access is
        // enough to read it. Widening a field changes no existing access.
        packageField.accessFlags = packageField.accessFlags and AccessFlags.PRIVATE.value.inv()

        // Two registers: `iget-object p0, p0, a` loads the connection over `this`, then `const/4 v0, 0x0`
        // feeds the static setters that null the controller. The hook goes between the two: the
        // connection is in the first register, the second is still free.
        val suspendedInstructions = MediaBrowserSuspendedFingerprint.originalMethod.implementation
            ?.instructions?.toList()
            ?: throw PatchException("customAudioAppPatch: onConnectionSuspended has no body")
        val loadConnection = suspendedInstructions.getOrNull(0)
        val clearRegister = suspendedInstructions.getOrNull(1)
        if (loadConnection?.opcode != Opcode.IGET_OBJECT ||
            (loadConnection as ReferenceInstruction).reference.toString() !=
            "${callbackClass.type}->${connectionField.name}:${connectionField.type}" ||
            clearRegister?.opcode != Opcode.CONST_4 ||
            (clearRegister as OneRegisterInstruction).registerA ==
            (loadConnection as OneRegisterInstruction).registerA
        ) throw PatchException("customAudioAppPatch: onConnectionSuspended changed shape")
        val connection = loadConnection.registerA
        val free = clearRegister.registerA
        MediaBrowserSuspendedFingerprint.method.apply {
            addInstructionsWithLabels(
                1,
                """
                    iget-object v$free, v$connection, ${connectionClass.type}->${packageField.name}:Ljava/lang/String;
                    invoke-static { v$free }, $AUDIO_APPS->isCustom(Ljava/lang/String;)Z
                    move-result v$free
                    if-eqz v$free, :original
                    invoke-virtual { v$connection }, ${connectionClass.type}->${teardown.name}()V
                """.trimIndent(),
                ExternalLabel("original", getInstruction(1)),
            )
        }

        // Nothing in Waze asks for the connection again on its own: a tap on the app's tile does.
        // `bg.c()` hands out the current app's connection and, finding it torn down, rebuilds it. It
        // knows only the current app, so the tap must be on that app's tile: on another tile (or the
        // Add app tile) it would restart an app the user did not tap. `aw.g()` names the current app.
        val currentConnection = sdkManagerClass.methods.singleOrNull { method ->
            !method.isStaticMethod() && method.parameterTypes.isEmpty() &&
                method.returnType in connectionClass.interfaces
        } ?: throw PatchException("customAudioAppPatch: the SDK manager no longer hands out the connection")
        val currentPartner = modelClass.methods.singleOrNull { method ->
            method.isStaticMethod() && method.parameterTypes.isEmpty() && method.returnType == "Ljava/lang/String;" &&
                method.implementation?.instructions?.any { instruction ->
                    (instruction as? ReferenceInstruction)?.reference?.toString() == "lastConnectedAudioSdk"
                } == true
        } ?: throw PatchException("customAudioAppPatch: $PARTNER_MODEL no longer names the current audio app")
        // Region 4 already checked one free local; this hook needs two.
        if (clickFrame - 2 < 2) throw PatchException("customAudioAppPatch: row click has one free register")
        PartnerRowClickFingerprint.method.apply {
            addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p0, Lcom/waze/sdk/u;->d:Ljava/lang/String;
                    invoke-static { }, ${currentPartner.toSmali()}
                    move-result-object v1
                    invoke-static { v0, v1 }, $AUDIO_APPS->isCurrent(Ljava/lang/String;Ljava/lang/String;)Z
                    move-result v0
                    if-eqz v0, :original
                    invoke-static { }, ${sdkManagerGetter.toSmali()}
                    move-result-object v0
                    invoke-virtual { v0 }, ${currentConnection.toSmali()}
                """.trimIndent(),
                ExternalLabel("original", getInstruction(0)),
            )
        }
        println("customAudioAppPatch: a picked app reconnects after its process dies")

        // endregion
    }
}
