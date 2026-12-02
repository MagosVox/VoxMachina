/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.network.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Rite of the Counted Links (lock §2 "The size of an HTTP stream, read natively"; "Proof at the gate": "the three new
 * method IDs, resolved in the cache init, with signatures pinned against the real StreamHandleBridge").
 *
 * The FFmpeg wrapper resolves StreamHandleBridge's static methods by name and JNI signature strings, which no compiler
 * checks against the Kotlin. This test reads those strings from the wrapper's source and from the native witness
 * test's stand-in table (`kFakeBridgeMethods` in ffmpeg_decoder_witness_tests.cpp, the table the on-device HTTP tests
 * answer), and pins both against the real StreamHandleBridge by reflection:
 *  - every (name, signature) the wrapper asks for is a real @JvmStatic method with exactly that JNI descriptor;
 *  - the wrapper asks for read, seek, length, tell and the strict seek (base asks for read and seek only: a base bite);
 *  - the stand-in table names exactly the wrapper's methods, with the same signatures.
 */
class StreamHandleBridgeSignaturePinTest {

    private val required = setOf(
        "streamHandleRead",
        "streamHandleSeek",
        "streamHandleLength",
        "streamHandleTell",
        NetworkInputStreamStrictSeekTest.BRIDGE_STRICT_SEEK,
    )

    private fun findRepoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, relative), File(dir, relative.removePrefix("app/")))) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw AssertionError("cannot find $relative above ${System.getProperty("user.dir")}")
    }

    private fun jniDescriptor(type: Class<*>): String = when {
        type == java.lang.Long.TYPE -> "J"
        type == java.lang.Integer.TYPE -> "I"
        type == java.lang.Boolean.TYPE -> "Z"
        type == java.lang.Byte.TYPE -> "B"
        type == java.lang.Short.TYPE -> "S"
        type == java.lang.Character.TYPE -> "C"
        type == java.lang.Float.TYPE -> "F"
        type == java.lang.Double.TYPE -> "D"
        type == java.lang.Void.TYPE -> "V"
        type.isArray -> "[" + jniDescriptor(type.componentType!!)
        else -> "L" + type.name.replace('.', '/') + ";"
    }

    /** name -> JNI descriptor of every public static method of the real StreamHandleBridge. */
    private fun realBridge(): Map<String, String> =
        StreamHandleBridge::class.java.declaredMethods
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }
            .associate { m ->
                m.name to "(" + m.parameterTypes.joinToString("") { jniDescriptor(it) } + ")" + jniDescriptor(m.returnType)
            }

    private val pair = Regex("""GetStaticMethodID\(\s*\w+\s*,\s*"(\w+)"\s*,\s*"([^"]+)"\s*\)""")

    private fun wrapperLookups(): Map<String, String> {
        val src = findRepoFile("app/src/main/cpp/third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.cpp").readText()
        return pair.findAll(src).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun standInTable(): Map<String, String> {
        val src = findRepoFile("app/src/main/cpp/test/ffmpeg_decoder_witness_tests.cpp").readText()
        val start = src.indexOf("kFakeBridgeMethods[] = {")
        assertTrue("the stand-in table kFakeBridgeMethods is in the witness test", start >= 0)
        val body = src.substring(start, src.indexOf("};", start))
        return Regex("""\{\s*"(\w+)"\s*,\s*"([^"]+)"\s*\}""").findAll(body)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    // TA1: parses every GetStaticMethodID(name, signature) of ffmpeg_decoder_wrapper.cpp and checks each against the
    //      real StreamHandleBridge's @JvmStatic method of that name, by JNI descriptor computed from reflection.
    // TA2: a signature typo would fail the bridge cache's all-or-nothing init at run time, so every HTTP stream would
    //      fail to open (or, for a wrong name, every HTTP stream on the FFmpeg lane would refuse to play).
    // TA3: lock §2 ("signatures pinned by test"), proof list item on the three new method IDs.
    @Test
    fun `every bridge method the FFmpeg wrapper resolves matches the real StreamHandleBridge`() {
        val real = realBridge()
        val asked = wrapperLookups()
        assertTrue("the wrapper resolves bridge methods", asked.isNotEmpty())
        for ((name, sig) in asked) {
            val actual = real[name]
            assertNotNull("StreamHandleBridge has no static $name (the wrapper asks for $name $sig)", actual)
            assertEquals("JNI signature of StreamHandleBridge.$name", actual, sig)
        }
    }

    // TA1: the wrapper's lookups include read, seek, length, tell and the strict seek.
    // TA2: the tail check needs the size, the tell and the strict seek; without them a chained HTTP Ogg plays as today.
    // TA3: lock §2: "the FFmpeg wrapper's bridge cache ... gains three method IDs (streamHandleLength,
    //      streamHandleTell, the new strict seek) in the same all-or-nothing init". Base bite: base asks for two.
    @Test
    fun `the FFmpeg wrapper resolves read, seek, length, tell and the strict seek`() {
        assertEquals(required, wrapperLookups().keys.intersect(required))
    }

    // TA1: the native witness test's stand-in table lists exactly the methods the wrapper resolves, each with the real
    //      bridge's descriptor.
    // TA2: the on-device HTTP proofs answer the wrapper as the real bridge would; a stale stand-in cannot pass them.
    // TA3: "Proof at the gate": "the three new method IDs, resolved in the cache init, with signatures pinned against
    //      the real StreamHandleBridge".
    @Test
    fun `the native stand-in table matches the wrapper's lookups and the real bridge`() {
        val real = realBridge()
        val table = standInTable()
        assertEquals("the stand-in names the wrapper's methods", wrapperLookups(), table)
        for ((name, sig) in table) assertEquals("stand-in signature of $name", real[name], sig)
    }
}
