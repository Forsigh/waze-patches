package io.github.forsigh.waze

import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference

/**
 * Builders for the smali blocks injected into Waze's typed config getters.
 *
 * Each block is prepended to a getter; `p0` is the receiver ConfigValue. If it equals one of the
 * listed `CONFIG_VALUE_*` fields the block returns our forced value, otherwise it falls through
 * to the original body.
 *
 * One block per getter, built from the whole [Overrides] registry - never several. Two blocks with
 * labels in the same method leave the earlier block's branches pointing at the wrong instruction
 * (the later insert shifts it without relocating), and the verifier rejects the class at runtime.
 * `prefix` still namespaces the labels so blocks for different getters cannot collide.
 */

/** smali block force-returning a value per Boolean key. Injected into the Boolean getter. */
internal fun forceBoolean(prefix: String, entries: Map<String, Boolean>): String {
    val keys = entries.keys.toList()
    return buildString {
        // One self-contained stanza per key: a short forward branch over its own return, no shared
        // handler table and no trailing goto. The patcher resolves a block's labels when it is
        // added; a long jump to a table at the far end of a big block is what a host rebuilt on
        // patcher 2.3.0 resolved into the middle of an instruction (VerifyError: pc not at an
        // instruction start). Keeping every target 4 instructions ahead removes that reach.
        keys.forEachIndexed { i, key ->
            val boxed = if (entries.getValue(key)) "Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;"
                        else "Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;"
            append("sget-object v0, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/b;\n")
            append("if-ne p0, v0, :${prefix}_b$i\n")
            append("sget-object v0, $boxed\n")
            append("return-object v0\n")
            append(":${prefix}_b$i\n")
        }
    }
}

/**
 * smali block force-returning a Long per key. Injected into the Long getter. [delegates] (see
 * [Overrides.longDelegates]) are asked first, in the same short-forward-branch shape.
 */
internal fun forceLong(prefix: String, entries: Map<String, Long>, delegates: List<String> = emptyList()): String {
    val keys = entries.keys.toList()
    return buildString {
        delegates.forEachIndexed { i, delegate ->
            append("invoke-static {p0}, $delegate\n")
            append("move-result-object v0\n")
            append("if-eqz v0, :${prefix}_d$i\n")
            append("return-object v0\n")
            append(":${prefix}_d$i\n")
        }
        keys.forEachIndexed { i, key ->
            val value = entries.getValue(key)
            // const-wide/16 carries a signed 16-bit literal, /32 a signed 32-bit one; anything
            // beyond needs the full form. Emitting the wrong width is invalid smali and aborts
            // the whole patch with a classDef-null crash, so pick by value.
            val load = when {
                value in Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong() -> "const-wide/16 v0, $value"
                value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> "const-wide/32 v0, $value"
                else -> "const-wide v0, ${value}L"
            }
            append("sget-object v0, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/c;\n")
            append("if-ne p0, v0, :${prefix}_l$i\n")
            append("$load\n")
            append("invoke-static {v0, v1}, Ljava/lang/Long;->valueOf(J)Ljava/lang/Long;\n")
            append("move-result-object v0\n")
            append("return-object v0\n")
            append(":${prefix}_l$i\n")
        }
    }
}

/** smali block force-returning a String per key. Injected into the String getter. */
internal fun forceString(prefix: String, entries: Map<String, String>): String {
    val keys = entries.keys.toList()
    return buildString {
        keys.forEachIndexed { i, key ->
            append("sget-object v0, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/d;\n")
            append("if-ne p0, v0, :${prefix}_s$i\n")
            append("const-string v0, \"${entries.getValue(key)}\"\n")
            append("return-object v0\n")
            append(":${prefix}_s$i\n")
        }
    }
}

/*
 * Recorders. Patches call these to state what they want forced; nothing is injected here. The
 * blocks above are built once, by configOverridesPatch, from the collected registry.
 *
 * `patchId` is only for readability at the call site / diagnostics - the registry is keyed by
 * CONFIG_VALUE name, so a key forced by two patches would be a bug worth seeing rather than merging.
 */

/** Record that [keys] must read as [value]. */
internal fun recordBoolean(patchId: String, value: Boolean, vararg keys: String) {
    // Mirrored into the native store as well: the typed Java getter only covers Java consumers, and
    // a key whose reader lives in the native layer applied cleanly and changed nothing (issue #24).
    keys.forEach {
        Overrides.booleans[it] = value
        Overrides.nativeBooleans[it] = value
        Overrides.owners.getOrPut(patchId) { mutableSetOf() } += it
    }
}

/** Record that each key must read as its paired Long value. */
internal fun recordLong(patchId: String, vararg entries: Pair<String, Long>) {
    entries.forEach { (key, value) ->
        Overrides.longs[key] = value
        Overrides.nativeLongs[key] = value
        Overrides.owners.getOrPut(patchId) { mutableSetOf() } += key
    }
}

/** Record that each key must read as its paired String value. */
internal fun recordString(patchId: String, vararg entries: Pair<String, String>) {
    entries.forEach { (key, value) ->
        Overrides.strings[key] = value
        Overrides.nativeStrings[key] = value
        Overrides.owners.getOrPut(patchId) { mutableSetOf() } += key
    }
}

/**
 * The ConfigManager members the native-config helpers need, resolved from the class instead of
 * hard-coded: 5.29 dropped `isReady()`/`getInstance()` and re-lettered the setters
 * (`setConfigValueBool` -> `q`, `setConfigValueLong` -> `s`, `setConfigValueString` -> `t`), so a
 * literal reference links fine at patch time and throws `NoSuchMethodError` on the device.
 *
 * Resolution is by shape, not by name, and each setter is the one method carrying that key type.
 * The singleton is the static field typed as ConfigManager, but only where the class itself assigns
 * it (5.28's `getInstance()` does). 5.29 still declares that field and never writes it - the
 * instance comes from the DI container through a static no-argument getter instead - so reading
 * the field there gives null forever and every native write silently skips. Works on 5.28 and 5.29.
 */
internal data class ConfigSymbols(
    /** Static field holding the singleton, when the class assigns one; null otherwise. */
    val instanceField: String?,
    /** Static no-argument method returning the singleton, used when there is no assigned field. */
    val instanceGetter: String?,
    val boolSetter: String,
    val longSetter: String,
    val stringSetter: String,
) {
    /** smali loading the ConfigManager instance into [register] (possibly null on 5.28). */
    fun loadInstance(register: String): String = if (instanceField != null) {
        "sget-object $register, Lcom/waze/ConfigManager;->$instanceField:Lcom/waze/ConfigManager;"
    } else {
        "invoke-static {}, Lcom/waze/ConfigManager;->$instanceGetter()Lcom/waze/ConfigManager;\n" +
            "move-result-object $register"
    }
}

internal fun BytecodePatchContext.configSymbols(): ConfigSymbols {
    val manager = mutableClassDefBy("Lcom/waze/ConfigManager;")
    val assigned = manager.methods.flatMap { method ->
        method.implementation?.instructions?.mapNotNull { instruction ->
            if (instruction.opcode != Opcode.SPUT_OBJECT) return@mapNotNull null
            val field = (instruction as ReferenceInstruction).reference as FieldReference
            field.name.takeIf { field.definingClass == manager.type && field.type == manager.type }
        }.orEmpty()
    }.toSet()
    val instanceField = manager.staticFields
        .firstOrNull { it.type == "Lcom/waze/ConfigManager;" && it.name in assigned }?.name
    val instanceGetter = if (instanceField != null) null else manager.methods.firstOrNull { method ->
        AccessFlags.STATIC.isSet(method.accessFlags) && method.parameterTypes.isEmpty() &&
            method.returnType == "Lcom/waze/ConfigManager;"
    }?.name
    if (instanceField == null && instanceGetter == null) throw PatchException(
        "configSymbols: ConfigManager has neither an assigned singleton field nor a static getter - " +
            "the instance cannot be located, refusing to emit a helper that would not link"
    )
    // The setter is the public method Waze's own settings screen calls. 5.28 also carries private
    // synthetic lambdas with the same parameter list (lambda$setConfigValueLong$0(c, J)), and a
    // plain first-match picked one of those: the emitted `invoke-virtual` then failed verification
    // on 5.28 with "can't be used on private method", crashing the app on launch. Match on the
    // shape AND on being a real public method, so the same block links on both builds.
    fun setter(parameters: List<String>): String = manager.methods
        .firstOrNull { method ->
            method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } == parameters &&
                (method.accessFlags and (AccessFlags.PRIVATE.value or AccessFlags.SYNTHETIC.value)) == 0 &&
                !method.name.startsWith("lambda$")
        }?.name
        ?: throw PatchException("configSymbols: no public setter with parameters $parameters on ConfigManager")

    return ConfigSymbols(
        instanceField = instanceField,
        instanceGetter = instanceGetter,
        boolSetter = setter(listOf("Lcom/waze/config/b;", "Z")),
        longSetter = setter(listOf("Lcom/waze/config/c;", "J")),
        stringSetter = setter(listOf("Lcom/waze/config/d;", "Ljava/lang/String;")),
    )
}

/**
 * Body of the static helper that pushes [entries] into Waze's native config store, by calling the
 * same setter Waze's own settings screen uses. Written once per sync hook, never per key.
 *
 * The instance is checked first: on 5.28 the sync callbacks also fire before the singleton exists,
 * and the setter throws there. Each key is null-checked before use (a missing key ends the block);
 * that check was inverted until now (`if-nez`), so every helper returned before its first write.
 */
internal fun nativeSyncBlock(entries: Map<String, Boolean>, symbols: ConfigSymbols): String = buildString {
    appendLine(symbols.loadInstance("v0"))
    appendLine("if-eqz v0, :native_done")
    entries.forEach { (key, value) ->
        appendLine("sget-object v1, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/b;")
        appendLine("if-eqz v1, :native_done")
        appendLine("const/4 v2, ${if (value) 1 else 0}")
        appendLine("invoke-virtual {v0, v1, v2}, Lcom/waze/ConfigManager;->${symbols.boolSetter}(Lcom/waze/config/b;Z)V")
    }
    appendLine(":native_done")
    appendLine("return-void")
}

/** Registers a Boolean key that has to reach the native config store, not just the Java getter. */
internal fun recordNativeBoolean(prefix: String, value: Boolean, vararg keys: String) {
    keys.forEach {
        Overrides.nativeBooleans[it] = value
        Overrides.owners.getOrPut(prefix) { mutableSetOf() } += it
    }
    println("${prefix}Native: native config writes = ${keys.joinToString()}")
}

/**
 * smali block writing Long keys into the native config store.
 *
 * Values are absolute. Scaling Waze's own value instead would need a remembered baseline: the
 * sync callbacks fire more than once per session, so a multiplier applied to the current value
 * compounds (250% of 250% on the second sync). That needs a static baseline per key and a device
 * test, so the patch takes absolute numbers and leaves the time caps as explicit options.
 *
 * Registers: v0 = ConfigManager, v1 = key, v2/v3 = value.
 */
internal fun nativeLongSyncBlock(entries: Map<String, Long>, symbols: ConfigSymbols): String = buildString {
    appendLine(symbols.loadInstance("v0"))
    appendLine("if-eqz v0, :nlong_done")
    entries.forEach { (key, value) ->
        appendLine("sget-object v1, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/c;")
        appendLine("if-eqz v1, :nlong_done")
        val load = if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) "const-wide/32 v2, $value"
                   else "const-wide v2, ${value}L"
        appendLine(load)
        appendLine("invoke-virtual {v0, v1, v2, v3}, Lcom/waze/ConfigManager;->${symbols.longSetter}(Lcom/waze/config/c;J)V")
    }
    appendLine(":nlong_done")
    appendLine("return-void")
}

/** Registers Long keys that have to reach the native config store with an absolute value. */
internal fun recordNativeLong(prefix: String, vararg entries: Pair<String, Long>) {
    entries.forEach { (key, value) ->
        Overrides.nativeLongs[key] = value
        Overrides.owners.getOrPut(prefix) { mutableSetOf() } += key
    }
    println("${prefix}NativeLong: absolute native writes = ${entries.joinToString { it.first }}")
}

/** smali block writing String keys into the native config store. v0 = ConfigManager, v1 = key, v2 = value. */
internal fun nativeStringSyncBlock(entries: Map<String, String>, symbols: ConfigSymbols): String = buildString {
    appendLine(symbols.loadInstance("v0"))
    appendLine("if-eqz v0, :nstr_done")
    entries.forEach { (key, value) ->
        appendLine("sget-object v1, Lcom/waze/config/ConfigValues;->$key:Lcom/waze/config/d;")
        appendLine("if-eqz v1, :nstr_done")
        appendLine("const-string v2, \"${value.replace("\"", "\\\"")}\"")
        appendLine("invoke-virtual {v0, v1, v2}, Lcom/waze/ConfigManager;->${symbols.stringSetter}(Lcom/waze/config/d;Ljava/lang/String;)V")
    }
    appendLine(":nstr_done")
    appendLine("return-void")
}
