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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Equal Depth, G2 hand-off: JNI EXPORT PARITY for the EQ and room-convolver bridges, in BOTH packages. A missing native export fails only at the first call on a device
 * (UnsatisfiedLinkError), and a signature drift (a jint where Kotlin passes a Long) corrupts the call silently, so the parity is checked as text on the plain JVM (the native library
 * cannot load here): every `Java_..._NativeEqBridge_*` / `Java_..._NativeConvolverBridge_*` function in eq_processor_jni.cpp / convolver_jni.cpp has a Kotlin `external fun` of the same
 * name, parameter count and mapped types in its bridge, and every Kotlin `external fun` has its native export. Attestation standard: Doctrine/test_attestation_charter.md.
 */
class EqConvolverJniExportParityTest {

    private fun text(path: String): String {
        val c = listOf(File(path), File("app/$path"), File("../app/$path")).firstOrNull { it.exists() } ?: error("not found: $path")
        return c.readText().replace("\r\n", "\n")
    }

    private data class Sig(val ret: String, val params: List<String>)

    private val jniToKotlin = mapOf(
        "jint" to "Int", "jlong" to "Long", "jfloat" to "Float", "jdouble" to "Double", "jboolean" to "Boolean", "void" to "Unit",
        "jfloatArray" to "FloatArray", "jlongArray" to "LongArray", "jintArray" to "IntArray", "jbooleanArray" to "BooleanArray", "jdoubleArray" to "DoubleArray", "jbyteArray" to "ByteArray",
    )

    /** `Java_<prefix>_<name>(JNIEnv*, jclass, ...)` -> name -> mapped Kotlin signature, for one package prefix. */
    private fun nativeSigs(cpp: String, prefix: String): Map<String, Sig> {
        val re = Regex("""JNIEXPORT\s+(\w+)\s+JNICALL\s+Java_${Regex.escape(prefix)}_(\w+)\(([^)]*)\)""")
        val out = LinkedHashMap<String, Sig>()
        for (m in re.findAll(cpp)) {
            val params = m.groupValues[3].split(",").map { it.trim() }.filter { it.isNotEmpty() }
            // the first two are JNIEnv* and jclass / jobject
            val mapped = params.drop(2).map { p ->
                val type = p.substringBeforeLast(' ').trim().removePrefix("const ").trim()
                jniToKotlin[type] ?: "?$type"
            }
            out[m.groupValues[2]] = Sig(jniToKotlin[m.groupValues[1]] ?: "?${m.groupValues[1]}", mapped)
        }
        return out
    }

    /** `external fun name(a: T, ...): R` -> name -> Kotlin signature. */
    private fun kotlinSigs(kt: String): Map<String, Sig> {
        val re = Regex("""external fun (\w+)\(([^)]*)\)\s*(?::\s*(\w+))?""")
        val out = LinkedHashMap<String, Sig>()
        for (m in re.findAll(kt)) {
            val params = m.groupValues[2].split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { it.substringAfter(":").trim() }
            out[m.groupValues[1]] = Sig(m.groupValues[3].ifEmpty { "Unit" }, params)
        }
        return out
    }

    private val handoffEq = listOf("nativePrepareGraphicPlan", "nativePlanPeakGainDb", "nativeFreePlan", "nativeCommitGraphicPlan", "nativeWarmFromHistory", "nativeTailFrames", "nativeFirTaps")
    private val handoffConv = emptyList<String>()  // the kernel prepare/free/commit externals are RETIRED (13.43: no caller); the heretical lane has no flip, hence no room warm
    private val handoffConvEngine = handoffConv + "nativeWarmFromHistory"  // the ENGINE room flip warms its incoming state from input history (13.43 P1-2)

    /**
     * TA1 (what tested): for each of the four (bridge, package) pairs - audio.NativeEqBridge, heretical.native.NativeEqBridge, audio.NativeConvolverBridge, heretical.native.NativeConvolverBridge - the set of
     *   native exports in the matching JNI source equals the set of Kotlin `external fun` declarations (no export without a declaration, no declaration without an export), each with the same parameter count and the
     *   same mapped types (jint/Int, jlong/Long, jfloat/Float, jboolean/Boolean, jfloatArray/FloatArray, jintArray/IntArray, jbooleanArray/BooleanArray) and the same return type. The hand-off symbols named by the
     *   contract (EQ: PrepareGraphicPlan, PlanPeakGainDb, FreePlan, CommitGraphicPlan, WarmFromHistory, TailFrames; convolver: PrepareKernel, FreeKernel, CommitKernel, WarmFromHistory) are each present in all four
     *   places (EQ 7 per package incl. nativeFirTaps = 14, plus nativeWarmFromHistory on the engine convolver bridge only = 15; the room kernel prepare/free/commit externals are retired) with the contract's arities (PrepareGraphicPlan 10, CommitGraphicPlan 3, WarmFromHistory 4, PrepareKernel 6, CommitKernel 3, FirTaps 1); Amendment A1: both commits are (Long, Long, LongArray): Int; the heretical convolver bridge has no warm export.
     * TA2 (user-observable): the EQ and room correction never die on a phone with a missing or mis-typed native entry point, in either the USB path or the Bluetooth / heretical path.
     * TA3 (semantics): the contract's JNI declarations in BOTH packages (campaign 13.35, g2_handoff_contract) and the Heretical Mirror Register (the two lanes carry the same bridge surface).
     */
    @Test
    fun `every EQ and convolver native export has a matching Kotlin declaration in both packages`() {
        val eqCpp = text("src/main/cpp/eq_processor_jni.cpp")
        val convCpp = text("src/main/cpp/convolver_jni.cpp")
        val base = "src/main/java/com/voxmachinaaudio/player/"
        data class Pair4(val cpp: String, val prefix: String, val kt: String, val handoff: List<String>)
        val pairs = listOf(
            Pair4(eqCpp, "com_voxmachinaaudio_player_audio_NativeEqBridge", base + "audio/NativeEqBridge.kt", handoffEq),
            Pair4(eqCpp, "com_voxmachinaaudio_player_heretical_native_NativeEqBridge", base + "heretical/native/NativeEqBridge.kt", handoffEq),
            Pair4(convCpp, "com_voxmachinaaudio_player_audio_NativeConvolverBridge", base + "audio/NativeConvolverBridge.kt", handoffConvEngine),
            Pair4(convCpp, "com_voxmachinaaudio_player_heretical_native_NativeConvolverBridge", base + "heretical/native/NativeConvolverBridge.kt", handoffConv),
        )
        var handoffSeen = 0
        for (p in pairs) {
            val nat = nativeSigs(p.cpp, p.prefix)
            val kot = kotlinSigs(text(p.kt))
            assertTrue("no exports found for ${p.prefix}", nat.isNotEmpty())
            assertEquals("export set differs from the Kotlin declarations for ${p.prefix}", nat.keys.sorted(), kot.keys.sorted())
            for ((name, n) in nat) {
                val k = kot.getValue(name)
                assertEquals("parameter types of $name in ${p.prefix}", n.params, k.params)
                assertEquals("return type of $name in ${p.prefix}", n.ret, k.ret)
            }
            for (h in p.handoff) { assertTrue("${p.prefix}.$h missing", h in nat && h in kot); handoffSeen++ }
            val arity = mapOf("nativePrepareGraphicPlan" to 10, "nativeCommitGraphicPlan" to 3, "nativeWarmFromHistory" to 4, "nativePrepareKernel" to 6, "nativeCommitKernel" to 3, "nativeFirTaps" to 1)
            for ((h, a) in arity) if (h in nat) assertEquals("arity of $h in ${p.prefix}", a, nat.getValue(h).params.size)
            // Amendment A1: a commit is (handle, plan|kernel, outOld: LongArray): Int, a STATUS (0 = committed), never a handle whose sign is tested
            for (h in listOf("nativeCommitGraphicPlan", "nativeCommitKernel")) if (h in nat) {
                assertEquals("A1 signature of $h in ${p.prefix}", listOf("Long", "Long", "LongArray"), nat.getValue(h).params)
                assertEquals("A1 return of $h in ${p.prefix}", "Int", nat.getValue(h).ret)
            }
            if (p.prefix.endsWith("heretical_native_NativeConvolverBridge")) {
                assertTrue("the heretical lane has no room warm: it has no flip (${p.prefix})", "nativeWarmFromHistory" !in nat && "nativeWarmFromHistory" !in kot)
            }
        }
        assertEquals("the contract's symbols: EQ 7 per package, plus the engine room warm", 15, handoffSeen)
    }
}
