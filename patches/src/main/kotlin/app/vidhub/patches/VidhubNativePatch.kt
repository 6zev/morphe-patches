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
 * this patch defeats the check where it is actually made: it keeps the developer's signature
 * block in the patched APK and verifies that the native library is the expected NIS build.
 *
 * Android installs the patched APK under the new signature while the shell still reads the old
 * one from the retained block, which is the same result a native byte patch of the verifier
 * would give, without guessing an offset inside encrypted code.
 */
@Suppress("unused")
val vidhubNativePatch = resourcePatch(
    name = "Bypass native install-source check",
    description = "Keeps the original v1 and v2 signature blocks so the NetEase NIS native " +
            "engine sees the certificate it expects, and verifies libnesec.so structurally " +
            "before the app is rebuilt. Needed on a re-signed VidHub build.",
    default = true,
) {
    compatibleWith(VIDHUB, VIDHUB_MOBILE)
    dependsOn(vidhubPremiumPatch)

    execute {
        retainOriginalV1Signature()
        retainOriginalV2Signature()

        val libraries = listApkEntries("lib/").filter { it.endsWith("libnesec.so") }
        if (libraries.isEmpty()) {
            throw PatchException("The APK has no NIS shell library (libnesec.so).")
        }

        for (path in libraries) {
            val data = resourceFile(path, false).readBytes()
            val soname = elfSoname(data, path)
            if (soname != "libsecexe.so") {
                throw PatchException(
                    "$path declares '$soname' as its SONAME, expected 'libsecexe.so'. " +
                            "Use an unmodified VidHub APK."
                )
            }
            println("[native] $path: NIS shell verified, original signature retained")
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
