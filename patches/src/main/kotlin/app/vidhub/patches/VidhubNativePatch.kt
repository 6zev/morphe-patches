/*
 * Patches for VidHub.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package app.vidhub.patches

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.resourcePatch
import app.vidhub.patches.shared.VidhubConstants.VIDHUB
import app.vidhub.patches.shared.VidhubConstants.VIDHUB_MOBILE

/**
 * The NIS shell's native half checks the certificate of the APK it is running from. In VidHub
 * 3.0.4 this is `libnesec.so`, a self-decrypting ELF that unpacks its real code at load time:
 * `.gnu.fragment` is ciphertext on disk, there is no `JNI_OnLoad` symbol, and the three entries
 * of `DT_INIT_ARRAY` are the unpacking routine. Byte-editing that library corrupts the app, so
 * this patch checks it by structure and leaves its bytes alone. The install-source verdict is
 * removed where it reaches Java, in [vidhubPremiumPatch], which no-ops the risk dialog and its
 * exit path.
 */
@Suppress("unused")
val vidhubNativePatch = resourcePatch(
    name = "Bypass native install-source check",
    description = "Verifies libnesec.so by its ELF structure before the app is rebuilt. " +
            "The NIS native library is self-decrypting, so its bytes are left intact; the " +
            "install-source check is removed in Unlock premium, which disables the risk dialog.",
    default = true,
) {
    compatibleWith(VIDHUB, VIDHUB_MOBILE)
    dependsOn(vidhubPremiumPatch)

    execute {
        // The bundle compiles against Morphe patcher 2.1, where these helpers do not exist yet.
        // Newer patchers (2.9 and later) call them to keep the original certificate in the
        // rebuilt APK, which is what the NIS native verifier reads. Call them reflectively so
        // the same bundle keeps working on both versions.
        retainOriginalSignatures()

        val libraries = listApkEntries("lib/").filter { it.endsWith("libnesec.so") }
        if (libraries.isEmpty()) {
            throw PatchException("The APK has no NIS shell library (libnesec.so).")
        }

        for (path in libraries) {
            // Native libraries are not staged in the working tree. `get(path, false)` only
            // returns their would-be path, so the file has to be extracted with the default
            // `copy = true` before it can be read.
            val lib = get(path)
            if (!lib.isFile) {
                println("[native] $path was not extracted; skipping the structural check")
                continue
            }
            val data = lib.readBytes()
            val soname = elfSoname(data, path)
            if (soname != "libsecexe.so") {
                throw PatchException(
                    "$path declares '$soname' as its SONAME, expected 'libsecexe.so'. " +
                            "Use an unmodified VidHub APK."
                )
            }
            println("[native] $path: NIS shell verified (${data.size} bytes, SONAME $soname)")
        }
    }
}

/**
 * Keeps the original v1 and v2 signatures when the running patcher supports it.
 *
 * The NIS shell reads its own certificate from the APK, including from native code through the
 * v2 signing block. A re-signed build that presents only the new certificate is killed by the
 * risk engine without a Java exception. Patcher 2.9 exposes `retainOriginalV1Signature` and
 * `retainOriginalV2Signature` as top-level functions in `PatchFunctionsKt`; patcher 2.1, which
 * this bundle is compiled against, does not, so they are looked up at runtime and skipped when
 * absent.
 */
private fun retainOriginalSignatures() {
    val functions = try {
        Class.forName("app.morphe.patcher.patch.PatchFunctionsKt")
    } catch (exception: Throwable) {
        println("[native] signature retention unavailable in this patcher")
        return
    }

    for (name in listOf("retainOriginalV1Signature", "retainOriginalV2Signature")) {
        try {
            functions.getMethod(name).invoke(null)
            println("[native] enabled $name")
        } catch (exception: Throwable) {
            println("[native] $name unavailable: ${exception.javaClass.simpleName}")
        }
    }
}

/** Reads `DT_SONAME` through the program headers, so no section table is needed. */
private fun elfSoname(data: ByteArray, name: String): String? {
    if (data.size < 52 ||
        data[0] != 0x7F.toByte() || data[1] != 'E'.code.toByte() ||
        data[2] != 'L'.code.toByte() || data[3] != 'F'.code.toByte()
    ) {
        throw PatchException("$name is not an ELF file")
    }

    val is64 = data[4].toInt() == 2
    if (!is64 && data[4].toInt() != 1) {
        throw PatchException("$name is neither a 32-bit nor a 64-bit ELF file")
    }

    val headerOffset: Int
    val headerSize: Int
    val headerCount: Int
    if (is64) {
        headerOffset = read(data, 0x20, 8).toInt()
        headerSize = read(data, 0x36, 2).toInt()
        headerCount = read(data, 0x38, 2).toInt()
    } else {
        headerOffset = read(data, 0x1C, 4).toInt()
        headerSize = read(data, 0x2A, 2).toInt()
        headerCount = read(data, 0x2C, 2).toInt()
    }

    var dynamicOffset = -1
    var dynamicSize = 0
    val loads = mutableListOf<Triple<Long, Long, Long>>()
    for (index in 0 until headerCount) {
        val offset = headerOffset + index * headerSize
        val type = read(data, offset, 4)
        if (type == 1L) {
            val fileOffset = if (is64) read(data, offset + 8, 8) else read(data, offset + 4, 4).toLong()
            val vaddr = if (is64) read(data, offset + 16, 8) else read(data, offset + 8, 4).toLong()
            val size = if (is64) read(data, offset + 32, 8) else read(data, offset + 16, 4).toLong()
            loads += Triple(vaddr, fileOffset, size)
        }
        if (type != 2L) continue
        dynamicOffset = if (is64) read(data, offset + 8, 8).toInt() else read(data, offset + 4, 4).toInt()
        dynamicSize = if (is64) read(data, offset + 32, 8).toInt() else read(data, offset + 16, 4).toInt()
    }
    if (dynamicOffset < 0 || dynamicSize <= 0) {
        throw PatchException("$name has no PT_DYNAMIC segment")
    }

    var strtab = -1
    var soname = -1
    val step = if (is64) 16 else 8
    val width = if (is64) 8 else 4
    var offset = dynamicOffset
    val end = dynamicOffset + dynamicSize
    while (offset + step <= end) {
        val tag = read(data, offset, width)
        if (tag == 0L) break
        val value = read(data, offset + width, width)
        when (tag) {
            5L -> strtab = value.toInt()
            14L -> soname = value.toInt()
        }
        offset += step
    }
    if (strtab < 0 || soname < 0) return null

    val stringOffset = loads.firstOrNull { (vaddr, _, size) ->
        strtab.toLong() in vaddr until vaddr + size
    }?.let { (vaddr, fileOffset, _) -> fileOffset + (strtab.toLong() - vaddr) }
        ?: throw PatchException("$name has no loadable string table")

    val start = stringOffset.toInt() + soname
    var finish = start
    while (finish < data.size && data[finish].toInt() != 0) finish++
    if (finish <= start) return null

    return String(data, start, finish - start)
}

private fun read(data: ByteArray, offset: Int, width: Int): Long {
    var value = 0L
    for (index in 0 until width) {
        value = value or ((data[offset + index].toLong() and 0xFF) shl (8 * index))
    }
    return value
}
