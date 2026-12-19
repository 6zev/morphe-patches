/*
 * Patches for VidHub.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.vidhub.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.InlineSmaliCompiler
import app.vidhub.patches.shared.VidhubConstants.VIDHUB
import app.vidhub.patches.shared.VidhubConstants.VIDHUB_MOBILE
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

/**
 * The visible dex contains only the NetEase NIS shell; the real application is decrypted at
 * runtime. The shell classes are the only bytecode that is present when the patch runs, so the
 * patch works on them: it removes the risk dialog the native engine drives, and it writes the
 * license state the real application reads after the shell has unpacked it.
 */
private const val SHELL_APPLICATION = "Lcom/netease/nis/wrapper/MyApplication;"
private const val SHELL_DIALOG = "Lcom/netease/nis/wrapper/NEDialog;"

private const val EDITOR = "Landroid/content/SharedPreferences\$Editor;"

/** Preference files the real application and the NIS shell both use. */
private val PREFERENCE_NAMES = listOf(
    "VHLicensePrefs",
    "licenses",
    "sharedPref",
    "config",
    "com.mac.utility.media.hub_preferences",
    "com.oumi.utility.media.hub_preferences",
)

/** Booleans that gate VIP, login and purchase state. */
private val BOOLEAN_KEYS = listOf(
    "isVip", "vip", "svip", "isPremium", "isPro", "isLogon", "logon",
    "iap_licenses_updated", "PERMANENT_VIP", "isPurchased", "purchased",
)

/** Expiry timestamps: the largest value the app can store. */
private val LONG_KEYS = listOf(
    "vip_expire", "vipExpire", "thirdPartyVipExpire",
    "last_retrieve_licenses_date", "LAST_RETRIEVE_LICENSES_DATE", "licenses_rebound_date",
)

/** Quotas come from vipfucker's rule: unlimited plays, zero plays already counted. */
private val INTEGER_KEYS = listOf(
    "VIDEO_PLAY_LIMIT_COUNT" to Int.MAX_VALUE,
    "video_play_limit_count" to Int.MAX_VALUE,
    "PLAYED_MEDIA_COUNT" to 0,
    "played_media_count" to 0,
    "vip_level" to Int.MAX_VALUE,
)

private val STRING_KEYS = listOf(
    "licenses" to "[]",
    "licenses_response_key" to "[]",
    "vip_type" to "PERMANENT_VIP",
)

/**
 * Unlocks VidHub premium on every version, of both the TV and the mobile package.
 *
 * The app's licence decision is made in the dex the NIS shell decrypts at runtime, so no method
 * of it exists in the APK that Morphe patches. What does exist is the state that decision reads:
 * VIP flags, expiry timestamps, the licence list and the playback counters. Writing that state
 * into every preference file the app can reach reproduces the data state vipfucker produces at
 * runtime, without an Xposed framework.
 *
 * The install-source check is the risk dialog the shell's native engine raises through
 * `NEDialog`. Its entry points are in the visible dex and are neutralised here as well.
 */
@Suppress("unused")
val vidhubPremiumPatch = bytecodePatch(
    name = "Unlock premium",
    description = "Unlocks VidHub local premium on all versions, both the TV app " +
            "(com.oumi.utility.media.hub) and the mobile app (com.mac.utility.media.hub): " +
            "seeds the VIP licence state, removes the playback quota and disables the NIS " +
            "install-source risk dialog.",
    default = true,
) {
    compatibleWith(VIDHUB, VIDHUB_MOBILE)

    execute {
        disarmRiskDialog()
        injectLicenseState()
    }
}

/**
 * Stops the shell from acting on the native engine's risk verdict.
 *
 * `showRiskMessage` is the Java half of the install-source check: it is called with the risk code
 * and shows the warning toast when the package name the native engine reports matches the app.
 * `showProbation` calls it with the probation code during `attachBaseContext`; `exitApp` kills the
 * process. All of them are left as methods, so callers keep their control flow, but the warning
 * and the exit no longer happen.
 */
private fun BytecodePatchContext.disarmRiskDialog() {
    val dialog = classDefByOrNull(SHELL_DIALOG)
        ?: throw PatchException("Could not find the NIS shell class $SHELL_DIALOG")

    val mutable = mutableClassDefBy(dialog.type)

    for (name in listOf("showRiskMessage", "showDialog", "showProbation", "showToast")) {
        val method = mutable.methods.firstOrNull { it.name == name }
            ?: throw PatchException("Could not find $SHELL_DIALOG->$name")
        method.returnEarly()
        println("[vidhub] neutralised $SHELL_DIALOG->$name")
    }

    val exit = mutable.methods.firstOrNull { it.name == "exitApp" }
        ?: throw PatchException("Could not find $SHELL_DIALOG->exitApp")
    exit.returnEarly(false)
    println("[vidhub] $SHELL_DIALOG->exitApp now returns false")
}

/**
 * Adds the state writer to the shell application and calls it before the real app starts.
 *
 * Three methods are added to `MyApplication` with [addStaticMethod], which compiles the smali with
 * Morphe's inline compiler. The register counts are the locals used by each body plus its
 * parameters, so `p0` and `p1` resolve exactly as they do in an ordinary method.
 *
 * - `patchSeed` writes one preference file;
 * - `patchLicenses` reflects into `LicensesHelper` once the real classes are loaded;
 * - `patchInit` marks the install as official and calls both.
 *
 * `attachBaseContext` runs after the shell has loaded the native library but before the real
 * application's `onCreate`, so seeding there puts the values in place before any licence read.
 * `onCreate` seeds again and calls `patchLicenses` at the end, when the decrypted classes exist.
 */
private fun BytecodePatchContext.injectLicenseState() {
    val app = classDefByOrNull(SHELL_APPLICATION)
        ?: throw PatchException("Could not find the NIS shell application $SHELL_APPLICATION")
    val mutable = mutableClassDefBy(app.type)

    mutable.addStaticMethod("patchSeed", listOf("Landroid/content/Context;", "Ljava/lang/String;"), 8, seedSmali())
    mutable.addStaticMethod("patchLicenses", listOf("Landroid/content/Context;"), 11, licenseSmali())
    mutable.addStaticMethod("patchInit", listOf("Landroid/content/Context;"), 3, initSmali())

    val attach = mutable.methods.firstOrNull { it.name == "attachBaseContext" }
        ?: throw PatchException("Could not find $SHELL_APPLICATION->attachBaseContext")
    // Index 0 is `super.attachBaseContext(context)`; the context parameter is p1.
    attach.addInstructions(1, "invoke-static { p1 }, $SHELL_APPLICATION->patchInit(Landroid/content/Context;)V")

    val onCreate = mutable.methods.firstOrNull { it.name == "onCreate" }
        ?: throw PatchException("Could not find $SHELL_APPLICATION->onCreate")
    // Run the licence reflection last, after the original method has started the real application.
    val end = onCreate.implementation!!.instructions.size - 1
    onCreate.addInstructions(end, "invoke-static { p0 }, $SHELL_APPLICATION->patchLicenses(Landroid/content/Context;)V")
    onCreate.addInstructions(0, "invoke-static { p0 }, $SHELL_APPLICATION->patchInit(Landroid/content/Context;)V")

    println("[vidhub] licence state seeded in ${PREFERENCE_NAMES.size} preference files")
}

/**
 * Adds a static void method to the shell class.
 *
 * Morphe 2.1 has no `addMethod` helper, so the smali body is compiled with the same inline
 * compiler the patcher uses for `addInstructions`, wrapped in an immutable dexlib2 method and
 * then handed to the mutable class as a mutable method.
 */
private fun MutableClass.addStaticMethod(
    name: String,
    parameters: List<String>,
    registers: Int,
    body: String,
): MutableMethod {
    val implementation = MutableMethodImplementation(registers)
    val bodyOnly = body.lineSequence()
        .filterNot { line ->
            val trimmed = line.trim()
            trimmed.startsWith(".method ") || trimmed == ".end method" ||
                    trimmed.startsWith(".registers ") || trimmed == ".prologue"
        }
        .joinToString("\n")
    InlineSmaliCompiler
        .compile(bodyOnly, parameters.joinToString(""), registers, true)
        .forEach { implementation.addInstruction(it) }

    val method = ImmutableMethod(
        type,
        name,
        parameters.map { ImmutableMethodParameter(it, null, null) },
        "V",
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
        null,
        null,
        implementation,
    )
    val mutable = MutableMethod(method)
    methods.add(mutable)
    return mutable
}

/** `patchInit(Context)`: forces the official marker, seeds preferences and sets the licence. */
private fun initSmali(): String = buildString {
    appendLine(".method public static patchInit(Landroid/content/Context;)V")
    appendLine("    .prologue")
    appendLine("    const/4 v0, 0x1")
    appendLine("    sput-boolean v0, $SHELL_APPLICATION->mOfficial:Z")
    for (name in PREFERENCE_NAMES) {
        appendLine("    const-string v1, \"$name\"")
        appendLine("    invoke-static { p0, v1 }, $SHELL_APPLICATION->patchSeed(Landroid/content/Context;Ljava/lang/String;)V")
    }
    appendLine("    invoke-static { p0 }, $SHELL_APPLICATION->patchLicenses(Landroid/content/Context;)V")
    appendLine("    return-void")
    appendLine(".end method")
}

/** `patchSeed(Context, String)`: writes every key the licence and playback checks read. */
private fun seedSmali(): String = buildString {
    appendLine(".method public static patchSeed(Landroid/content/Context;Ljava/lang/String;)V")
    appendLine("    .prologue")
    appendLine("    const/4 v0, 0x0")
    appendLine("    invoke-interface { p0, p1, v0 }, Landroid/content/Context;->getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;")
    appendLine("    move-result-object v1")
    appendLine("    invoke-interface { v1 }, Landroid/content/SharedPreferences;->edit()$EDITOR")
    appendLine("    move-result-object v2")

    for (key in BOOLEAN_KEYS) {
        appendLine("    const-string v3, \"$key\"")
        appendLine("    const/4 v4, 0x1")
        appendLine("    invoke-interface { v2, v3, v4 }, $EDITOR->putBoolean(Ljava/lang/String;Z)$EDITOR")
    }

    for (key in LONG_KEYS) {
        appendLine("    const-string v3, \"$key\"")
        appendLine("    const-wide v4, 0x7fffffffffffffffL")
        appendLine("    invoke-interface { v2, v3, v4, v5 }, $EDITOR->putLong(Ljava/lang/String;J)$EDITOR")
    }

    for ((key, value) in INTEGER_KEYS) {
        appendLine("    const-string v3, \"$key\"")
        if (value == 0) {
            appendLine("    const/4 v4, 0x0")
        } else {
            appendLine("    const v4, 0x${value.toString(16)}")
        }
        appendLine("    invoke-interface { v2, v3, v4 }, $EDITOR->putInt(Ljava/lang/String;I)$EDITOR")
    }

    for ((key, value) in STRING_KEYS) {
        appendLine("    const-string v3, \"$key\"")
        appendLine("    const-string v4, \"$value\"")
        appendLine("    invoke-interface { v2, v3, v4 }, $EDITOR->putString(Ljava/lang/String;Ljava/lang/String;)$EDITOR")
    }

    appendLine("    invoke-interface { v2 }, $EDITOR->apply()V")
    appendLine("    return-void")
    appendLine(".end method")
}

/**
 * `patchLicenses(Context)`: calls `LicensesHelper.setLicenses([VHLicense(0, null)])`.
 *
 * The class loader of the shell cannot see the decrypted classes; the application context's
 * loader can, so the lookup is done through the context. Reflection is wrapped in a single
 * catch handler: on a build where the classes are named differently, seeding the preferences
 * above is still enough and the failure is harmless.
 */
private fun licenseSmali(): String = buildString {
    appendLine(".method public static patchLicenses(Landroid/content/Context;)V")
    appendLine("    .prologue")
    appendLine("    :try_start_0")
    appendLine("    const/4 v0, 0x0")
    appendLine("    const/4 v1, 0x1")
    appendLine("    const/4 v9, 0x0")
    appendLine("    invoke-virtual { p0 }, Ljava/lang/Object;->getClass()Ljava/lang/Class;")
    appendLine("    move-result-object v2")
    appendLine("    invoke-virtual { v2 }, Ljava/lang/Class;->getClassLoader()Ljava/lang/ClassLoader;")
    appendLine("    move-result-object v2")
    appendLine("    if-nez v2, :done")
    appendLine("    const-string v3, \"com.mac.utility.media.hub.core.licenses.LicensesHelper\"")
    appendLine("    invoke-static { v3, v9, v2 }, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;")
    appendLine("    move-result-object v3")
    appendLine("    const-string v4, \"com.mac.utility.media.hub.core.licenses.VHLicense\"")
    appendLine("    invoke-static { v4, v9, v2 }, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;")
    appendLine("    move-result-object v4")
    appendLine("    const/4 v5, 0x2")
    appendLine("    new-array v5, v5, [Ljava/lang/Class;")
    appendLine("    sget-object v6, Ljava/lang/Integer;->TYPE:Ljava/lang/Class;")
    appendLine("    aput-object v6, v5, v9")
    appendLine("    const-class v6, Ljava/lang/String;")
    appendLine("    aput-object v6, v5, v1")
    appendLine("    invoke-virtual { v4, v5 }, Ljava/lang/Class;->getDeclaredConstructor([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;")
    appendLine("    move-result-object v4")
    appendLine("    invoke-virtual { v4, v1 }, Ljava/lang/reflect/AccessibleObject;->setAccessible(Z)V")
    appendLine("    const/4 v5, 0x2")
    appendLine("    new-array v5, v5, [Ljava/lang/Object;")
    appendLine("    aput-object v0, v5, v1")
    appendLine("    invoke-static { v9 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;")
    appendLine("    move-result-object v6")
    appendLine("    aput-object v6, v5, v9")
    appendLine("    invoke-virtual { v4, v5 }, Ljava/lang/reflect/Constructor;->newInstance([Ljava/lang/Object;)Ljava/lang/Object;")
    appendLine("    move-result-object v4")
    appendLine("    invoke-static { v4 }, Ljava/util/Collections;->singletonList(Ljava/lang/Object;)Ljava/util/List;")
    appendLine("    move-result-object v4")
    appendLine("    const-string v5, \"INSTANCE\"")
    appendLine("    invoke-virtual { v3, v5 }, Ljava/lang/Class;->getField(Ljava/lang/String;)Ljava/lang/reflect/Field;")
    appendLine("    move-result-object v5")
    appendLine("    invoke-virtual { v5, v0 }, Ljava/lang/reflect/Field;->get(Ljava/lang/Object;)Ljava/lang/Object;")
    appendLine("    move-result-object v5")
    appendLine("    const-string v6, \"setLicenses\"")
    appendLine("    const/4 v7, 0x1")
    appendLine("    new-array v7, v7, [Ljava/lang/Class;")
    appendLine("    const-class v8, Ljava/util/List;")
    appendLine("    aput-object v8, v7, v9")
    appendLine("    invoke-virtual { v3, v6, v7 }, Ljava/lang/Class;->getDeclaredMethod(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;")
    appendLine("    move-result-object v3")
    appendLine("    invoke-virtual { v3, v1 }, Ljava/lang/reflect/AccessibleObject;->setAccessible(Z)V")
    appendLine("    const/4 v6, 0x1")
    appendLine("    new-array v6, v6, [Ljava/lang/Object;")
    appendLine("    aput-object v4, v6, v9")
    appendLine("    invoke-virtual { v3, v5, v6 }, Ljava/lang/reflect/Method;->invoke(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;")
    appendLine("    :try_end_0")
    appendLine("    .catch Ljava/lang/Throwable; {:try_start_0 .. :try_end_0} :catch_0")
    appendLine("    :done")
    appendLine("    return-void")
    appendLine("    :catch_0")
    appendLine("    move-exception v0")
    appendLine("    return-void")
    appendLine(".end method")
}
