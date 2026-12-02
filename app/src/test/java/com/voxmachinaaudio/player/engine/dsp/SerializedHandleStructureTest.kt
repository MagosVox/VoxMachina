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

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Rite of the Serialized Handle (2026-04-19) — Layer 1 structural assertion.
 *
 * JVM tests cannot exercise the native handle lifetime: [EqProcessor] falls back to pure
 * Kotlin when `nativeAvailable == false` (always true in JVM) and its fallback path is
 * intentionally OUTSIDE the lock; [ConvolverProcessor] has no JVM fallback at all. A JVM
 * concurrent-destroy test would at most prove Kotlin control flow, not JNI lifetime safety.
 *
 * This test is therefore scoped to the **locking envelope** — it asserts that every
 * native-entry-point method in both processors is wrapped in `synchronized(nativeCallLock)`,
 * matching the gate deliverable. It does NOT prove UAF-safety; that proof lives in the
 * Layer 2 instrumented tests (`EqProcessorConcurrentDestroyInstrumentedTest`,
 * `ConvolverProcessorConcurrentDestroyInstrumentedTest`) and TC44Grip hardware session.
 *
 * Mirrors the source-scan pattern used by
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherTest] for the
 * same reason — the surface under test is not JVM-constructable.
 */
class SerializedHandleStructureTest {

    private fun resolveSource(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../app/$relativePath"),
        )
        for (f in candidates) if (f.exists()) return f
        fail("Source file not found at any of: " + candidates.joinToString { it.absolutePath })
        throw IllegalStateException("unreachable")
    }

    private fun eqProcessorText(): String =
        resolveSource("src/main/java/com/voxmachinaaudio/player/engine/dsp/EqProcessor.kt").readText()

    private fun convolverProcessorText(): String =
        resolveSource("src/main/java/com/voxmachinaaudio/player/engine/dsp/ConvolverProcessor.kt").readText()

    /**
     * Asserts that a native JNI call on `handle` inside the given method is reached ONLY
     * through a `synchronized(nativeCallLock)` block within the same method. Uses a
     * lightweight block-structure heuristic: finds the method's `fun methodName(`
     * declaration, then asserts the method body contains `synchronized(nativeCallLock)`
     * before any `NativeXxxBridge.` call.
     */
    private fun assertMethodLocked(source: String, methodDecl: String, processorName: String) {
        val methodIdx = source.indexOf(methodDecl)
        assertTrue(
            "$processorName does not declare $methodDecl — file layout changed, test may be stale",
            methodIdx >= 0,
        )
        // Scan forward to the end of this method — approximate by finding the next top-level
        // `fun ` declaration OR end of file. Good enough for a structural assertion.
        val nextMethodIdx = source.indexOf("\n    fun ", methodIdx + methodDecl.length)
            .let { if (it < 0) source.length else it }
        val body = source.substring(methodIdx, nextMethodIdx)

        val lockIdx = body.indexOf("synchronized(nativeCallLock)")
        val jniIdx = body.indexOf("Bridge.native")
        assertTrue(
            "$processorName.$methodDecl: no synchronized(nativeCallLock) block found — " +
                "native entry point is unguarded, TOCTOU window open",
            lockIdx >= 0,
        )
        if (jniIdx >= 0) {
            assertTrue(
                "$processorName.$methodDecl: JNI call (Bridge.native*) appears at index $jniIdx " +
                    "BEFORE the synchronized(nativeCallLock) block at index $lockIdx — " +
                    "the lock does not guard this call",
                lockIdx < jniIdx,
            )
        }
    }

    // ==== EqProcessor ====

    @Test
    fun `EqProcessor declares nativeCallLock`() {
        assertTrue(
            "EqProcessor must declare `private val nativeCallLock = Any()`",
            eqProcessorText().contains("private val nativeCallLock = Any()"),
        )
    }

    @Test fun `EqProcessor configure is locked`() =
        assertMethodLocked(eqProcessorText(), "fun configure(", "EqProcessor")

    @Test fun `EqProcessor process is locked`() =
        assertMethodLocked(eqProcessorText(), "fun process(", "EqProcessor")

    @Test fun `EqProcessor isFlat is locked`() =
        assertMethodLocked(eqProcessorText(), "fun isFlat(", "EqProcessor")

    @Test fun `EqProcessor resetState is locked`() =
        assertMethodLocked(eqProcessorText(), "fun resetState(", "EqProcessor")

    @Test fun `EqProcessor destroy is locked`() =
        assertMethodLocked(eqProcessorText(), "fun destroy(", "EqProcessor")

    /**
     * Regression guard: EqProcessor.configure() makes two native calls (ops.configure +
     * ops.peakGainDb, the injected seam that delegates one-to-one to nativeConfigure / nativePeakGainDb) on the same handle snapshot. Both MUST be inside ONE synchronized
     * block — if they end up in separate blocks, destroy() can land between them and the
     * second call uses a freed handle. (Lexicanium boundary-trace 2026-04-19.)
     */
    @Test
    fun `EqProcessor configure wraps both JNI calls in a single synchronized block`() {
        val text = eqProcessorText()
        val methodIdx = text.indexOf("fun configure(")
        assertTrue("configure() declaration missing", methodIdx >= 0)
        val nextMethodIdx = text.indexOf("\n    fun ", methodIdx + 10)
            .let { if (it < 0) text.length else it }
        val body = text.substring(methodIdx, nextMethodIdx)

        // Count synchronized blocks inside configure(). Must be exactly 1 when
        // nativeAvailable is true (the else branch is pure Kotlin, outside the lock).
        val lockCount = Regex("synchronized\\(nativeCallLock\\)").findAll(body).count()
        assertTrue(
            "EqProcessor.configure() must have exactly 1 synchronized(nativeCallLock) block, " +
                "found $lockCount — splitting JNI calls across blocks lets destroy() race between them",
            lockCount == 1,
        )
        // Both JNI calls must be present
        assertTrue(
            "configure(): nativeConfigure call missing",
            body.contains("ops.configure(")
        )
        assertTrue(
            "configure(): nativePeakGainDb call missing",
            body.contains("ops.peakGainDb(")
        )
    }

    // ==== ConvolverProcessor ====

    @Test
    fun `ConvolverProcessor declares nativeCallLock`() {
        assertTrue(
            "ConvolverProcessor must declare `private val nativeCallLock = Any()`",
            convolverProcessorText().contains("private val nativeCallLock = Any()"),
        )
    }

    @Test fun `ConvolverProcessor process is locked`() =
        assertMethodLocked(convolverProcessorText(), "fun process(", "ConvolverProcessor")

    @Test fun `ConvolverProcessor resetState is locked`() =
        assertMethodLocked(convolverProcessorText(), "fun resetState(", "ConvolverProcessor")

    @Test fun `ConvolverProcessor destroy is locked`() =
        assertMethodLocked(convolverProcessorText(), "fun destroy(", "ConvolverProcessor")

    @Test fun `ConvolverProcessor partitionCount is locked`() =
        assertMethodLocked(convolverProcessorText(), "fun partitionCount(", "ConvolverProcessor")

    // Stated Room G3 cure C6: the live-handle peak accessors are deleted; the peak is read from the committed snapshot (one volatile read, no native call, no lock).
    @Test fun `ConvolverProcessor declares no live-handle peak accessor`() {
        val text = convolverProcessorText()
        assertTrue("peakIrGainDb is deleted (the snapshot carries the peak)", !text.contains("fun peakIrGainDb("))
        assertTrue("peakIrGainHz is deleted", !text.contains("fun peakIrGainHz("))
    }
}
