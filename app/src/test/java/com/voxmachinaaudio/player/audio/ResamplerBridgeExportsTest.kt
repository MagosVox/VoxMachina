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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Rite of the Even Interval, G1-A act 3 fixup, updated at G1-B for the ONE-kernel surface: the Kotlin `external` declarations of both resampler bridges and the JNI entries of
 * `resampler_jni.cpp` are one set. Reads the native source (host-only; skipped loudly when the tree is not on disk) and the bridges' native
 * methods by reflection WITHOUT initialising the classes (the heretical bridge loads the transport library in its static initialiser).
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class ResamplerBridgeExportsTest {

    private val struck = setOf("nativeReconfigure", "nativeGetNumPhases", "nativeGetTotalTaps", "nativeGetPassbandFactor", "nativeGetCoefficients")

    private fun nativeMethods(className: String): Set<String> {
        val c = Class.forName(className, false, javaClass.classLoader)   // initialize = false: no library load
        return c.declaredMethods.filter { Modifier.isNative(it.modifiers) }.map { it.name }.toSet()
    }

    private fun jniSource(): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            for (rel in listOf("app/src/main/cpp/resampler_jni.cpp", "src/main/cpp/resampler_jni.cpp")) {
                val f = File(dir, rel)
                if (f.isFile) return f.readText()
            }
            dir = dir?.parentFile
        }
        return null
    }

    /** A pre-rite C entry or handle tag. The names are word-bounded on the LEFT only: a call's argument list may open with any character (`resamplerDestroy(&st)`). */
    private val forbiddenPreRite = Regex("""(?<![\w])(?:resampler(?:Create|Process|Flush|Reset|Destroy|Reconfigure|GetCoefficients|NumPhases|TotalTaps)\s*\(|kCascadeTag|isCascade\w*\s*\(|tagHandle|untagHandle|ResamplerState)""")

    /** True when a CMake text names `resampler.cpp` as a file (any layout; `#` comments stripped; not a suffix of a longer name). */
    private fun cmakeListsResamplerCpp(text: String): Boolean =
        Regex("""(?<![\w.])resampler\.cpp(?![\w])""").containsMatchIn(text.replace(Regex("#[^\n]*"), ""))

    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    private fun exportsOf(code: String, lanePrefix: String): Set<String> =
        Regex(Regex.escape(lanePrefix) + "(native\\w+)\\(").findAll(code).map { it.groupValues[1] }.toSet()

    // TA1: for each lane the set of Kotlin `external` methods equals the set of JNIEXPORT definitions of that lane in resampler_jni.cpp (comments stripped);
    //      the set is non-trivial (it contains nativeCreate, nativeProcess, nativeFlush, nativeReset, nativeDestroy, nativeDroppedFrames, nativeDesignTaps, nativeDescribe; nativeGetCoefficients is RETIRED and must be on neither lane);
    //      and none of the five struck names (nativeReconfigure, nativeGetNumPhases, nativeGetTotalTaps, nativeGetPassbandFactor, nativeGetCoefficients) is declared by either bridge.
    // TA2: a Kotlin declaration with no native definition throws UnsatisfiedLinkError at the first call on a listener's device (a track that will not play,
    //      or a settings screen that crashes); a native export nobody calls is a live entry into resampler state.
    // TA3: act 3 fixup (the four exports removed on both lanes, the swap is create-new/close-old); Wayward Rite complete-segregation (two lanes, one set).
    @Test
    fun `both bridges declare exactly the natives the C++ defines and none of the struck four`() {
        val text = jniSource()
        if (text == null) {
            println("SKIPPED LOUDLY: resampler_jni.cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        val code = stripComments(text)
        val lanes = mapOf(
            "com.voxmachinaaudio.player.audio.NativeResamplerBridge" to "Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_",
            "com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge" to "Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_",
        )
        val expected = setOf("nativeCreate", "nativeProcess", "nativeFlush", "nativeReset", "nativeDestroy", "nativeDroppedFrames", "nativeDesignTaps", "nativeDescribe")
        for ((cls, prefix) in lanes) {
            val declared = nativeMethods(cls)
            val defined = exportsOf(code, prefix)
            assertEquals("$cls: Kotlin externals vs C++ definitions", defined, declared)
            assertEquals("$cls: the eight surviving natives", expected, declared)
            for (name in struck) assertFalse("$cls still declares $name", name in declared)
        }
    }

    // TA1: POSITIVE CONTROL for the scanner. exportsOf finds the seven names on a synthetic source and finds a struck name when one is planted, so the
    //      equality above is not satisfied by two empty sets.
    // TA2: proves the comparison can see a leftover export.
    // TA3: the PositiveControl_ precedent; act 3 fixup.
    @Test
    fun `the export scanner sees a planted struck export`() {
        val prefix = "Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_"
        val planted = "JNIEXPORT jint JNICALL\n${prefix}nativeGetNumPhases(JNIEnv* e, jobject t, jlong h) {}\n${prefix}nativeCreate(JNIEnv* e) {}\n// ${prefix}nativeReconfigure(\n"
        val found = exportsOf(stripComments(planted), prefix)
        assertEquals(setOf("nativeGetNumPhases", "nativeCreate"), found)
        assertTrue(found.any { it in struck })
        if (found.none { it in struck }) fail("unreachable")
    }

    private fun nativeSignatures(className: String): Map<String, List<String>> {
        val c = Class.forName(className, false, javaClass.classLoader)
        return c.declaredMethods.filter { Modifier.isNative(it.modifiers) }.associate { m -> m.name to (m.parameterTypes.map { it.simpleName } + m.returnType.simpleName) }
    }

    private fun repoFile(vararg rels: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            for (rel in rels) {
                val f = File(dir, rel)
                if (f.isFile) return f
            }
            dir = dir?.parentFile
        }
        return null
    }

    // TA1: the G1-B signatures of both bridges, by reflection: nativeCreate(int, int, int, int) -> long; nativeProcess(long, float[], int, float[], int) -> int; nativeFlush(long, float[], int) -> int;
    //      nativeReset(long) and nativeDestroy(long) -> void; nativeDroppedFrames(long) -> long; nativeDesignTaps(int, int, int, int, float[]) -> int (handle-less: the pair, the mode, the STAGE INDEX and the out array; replaces the retired nativeGetCoefficients(handle, stage, out)); nativeDescribe(int, int, int, int) -> double[]
    //      (the CHANNEL COUNT is new). A bridge still on the pre-G1-B arities (describe with 3 ints, coefficients without a stage) fails here, before the JNI resolves nothing at the first call.
    // TA2: the JNI symbol of a changed arity is a different symbol: a Kotlin declaration left on the old arity throws UnsatisfiedLinkError on the listener's first conversion, and the
    //      admission and the stage-list reader are the two callers.
    // TA3: G1-B contract (nativeDescribe(src, tgt, mode, channels); nativeDesignTaps(src, tgt, mode, stageIndex, float[]); nativeDroppedFrames(handle)); I8 (two lanes, one set).
    @Test
    fun `both bridges carry the G1-B signatures of describe and coefficients`() {
        val lanes = listOf(
            "com.voxmachinaaudio.player.audio.NativeResamplerBridge",
            "com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge",
        )
        val want = mapOf(
            "nativeCreate" to listOf("int", "int", "int", "int", "long"),
            "nativeProcess" to listOf("long", "float[]", "int", "float[]", "int", "int"),
            "nativeFlush" to listOf("long", "float[]", "int", "int"),
            "nativeReset" to listOf("long", "void"),
            "nativeDestroy" to listOf("long", "void"),
            "nativeDroppedFrames" to listOf("long", "long"),
            "nativeDesignTaps" to listOf("int", "int", "int", "int", "float[]", "int"),
            "nativeDescribe" to listOf("int", "int", "int", "int", "double[]"),
        )
        for (cls in lanes) assertEquals("$cls: signatures", want, nativeSignatures(cls))
    }

    // TA1: the ONE-KERNEL surface (host-only; skipped loudly off-tree): resampler_jni.cpp includes only resampler_cascade.h (no `resampler.h`), calls no pre-rite C entry
    //      (resamplerCreate / resamplerProcess / resamplerFlush / resamplerReset / resamplerDestroy / resamplerReconfigure) and carries no handle tag (`kCascadeTag`, `isCascade`,
    //      `tagHandle` and the like: the handle is a plain pointer); the files resampler.cpp and resampler.h are gone from the tree (the old double FFT reference is retired too, G1-C: ResamplerCascadeSourcePinsTest); the CMake
    //      source list carries no `resampler.cpp` -- on ANY line, in any position (one per line, several per line, inside `add_library(...)`/`set(...)`, before a `)`; `#` comments are
    //      stripped first and `resampler_cascade.cpp` / `test/resampler_tests.cpp` are not matches). POSITIVE CONTROL: the call scanner finds `resamplerCreate(`, `resamplerDestroy(&st)` (an
    //      argument that opens with a non-word character: the former scanner's trailing word boundary could not see it) and `resamplerProcess(st, x)` in planted lines and does NOT find a
    //      lookalike (`my_resamplerDestroy`, `xresamplerCreate`); the CMake scanner finds `resampler.cpp` in three planted layouts and not `resampler_cascade.cpp`.
    // TA2: a pre-rite entry left linkable is a second resampler a stray call could reach, with a different (condemned) filter; a bit-0 tag left in the handle path would corrupt a plain
    //      pointer's low bit. A scanner blind to `resamplerDestroy(&st)` would let exactly the call a cleanup path writes survive the audit that exists to forbid it.
    // TA3: G1-B ("the old kernel and the bit-0 tag deleted: ONE kernel"); the Scrutator's seam list.
    @Test
    fun `the one kernel surface has no pre-rite entry and no handle tag`() {
        val jni = repoFile("app/src/main/cpp/resampler_jni.cpp", "src/main/cpp/resampler_jni.cpp")
        if (jni == null) {
            println("SKIPPED LOUDLY: resampler_jni.cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        assertTrue("the scanner must see a planted pre-rite entry", forbiddenPreRite.containsMatchIn("x = resamplerCreate(a, b);"))
        assertTrue("the scanner must see a call whose argument opens with a non-word character", forbiddenPreRite.containsMatchIn("    resamplerDestroy(&st);"))
        assertTrue("the scanner must see a call with a space before the argument list", forbiddenPreRite.containsMatchIn("resamplerProcess (st, x);"))
        assertFalse("the scanner must not match a lookalike identifier", forbiddenPreRite.containsMatchIn("my_resamplerDestroy(&st); xresamplerCreate(1);"))
        assertTrue("the CMake scanner must see resampler.cpp on its own line", cmakeListsResamplerCpp("add_library(x\n    resampler.cpp\n    other.cpp\n)"))
        assertTrue("the CMake scanner must see resampler.cpp beside other sources and before a paren", cmakeListsResamplerCpp("add_library(x resampler.cpp other.cpp)\nadd_executable(y a.cpp resampler.cpp)"))
        assertTrue("the CMake scanner must see a quoted or pathed resampler.cpp", cmakeListsResamplerCpp("set(SRC \"resampler.cpp\" \${D}/resampler.cpp)"))
        assertFalse("the CMake scanner must not see resampler_cascade.cpp, test/resampler_tests.cpp or a comment", cmakeListsResamplerCpp("add_library(x resampler_cascade.cpp test/resampler_tests.cpp) # was resampler.cpp"))
        val forbidden = forbiddenPreRite
        val code = stripComments(jni.readText())
        assertFalse("resampler_jni.cpp includes the pre-rite header", Regex("""#\s*include\s+"resampler\.h"""").containsMatchIn(code))
        assertTrue("resampler_jni.cpp must include the cascade", code.contains("#include \"resampler_cascade.h\""))
        val hits = forbidden.findAll(code).map { it.value }.toList()
        assertTrue("pre-rite entries / handle tags remain in resampler_jni.cpp: $hits", hits.isEmpty())
        val cppDir = jni.parentFile
        assertFalse("resampler.cpp is back", File(cppDir, "resampler.cpp").exists())
        assertFalse("resampler.h is back", File(cppDir, "resampler.h").exists())
        val cmake = File(cppDir, "CMakeLists.txt")
        if (cmake.isFile) assertFalse("CMakeLists.txt still lists resampler.cpp", cmakeListsResamplerCpp(cmake.readText()))
    }
}
