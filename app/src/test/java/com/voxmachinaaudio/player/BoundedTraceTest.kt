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

package com.voxmachinaaudio.player

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TA1: boundedTrace bounded-output contract on a pathological coroutine exception chain.
 * TA2: Protects against secondary OOM on any engine thread that logs a caught coroutine
 *      exception — the bounded output prevents Log.getStackTraceString from building a
 *      67MB+ StringWriter allocation.
 * TA3: boundedTrace truncates at the declared frame and cause limits; VoxLog.e propagates
 *      nothing to its caller.
 */
class BoundedTraceTest {

    /** Build a throwable chain: root cause with [causes] nested causes, each carrying
     *  [suppressedPerCause] suppressed exceptions, each suppressed exception carrying
     *  a synthetic stack trace of [framesPerSuppressed] elements. */
    private fun buildChain(
        causes: Int,
        suppressedPerCause: Int,
        framesPerSuppressed: Int,
    ): Throwable {
        fun suppressed() = RuntimeException("suppressed").apply {
            stackTrace = Array(framesPerSuppressed) {
                StackTraceElement("Cls$it", "method", "File.kt", it)
            }
        }

        var tip: Throwable = RuntimeException("tip")
        repeat(causes) { i ->
            val next = RuntimeException("cause-$i", tip)
            repeat(suppressedPerCause) { next.addSuppressed(suppressed()) }
            tip = next
        }
        return tip
    }

    @Test
    fun boundedTrace_doesNotThrow_onPathologicalChain() {
        // TA1/TA2: 10 suppressed children × 50 frames — mirrors the spec
        val chain = buildChain(causes = 10, suppressedPerCause = 10, framesPerSuppressed = 50)
        // Must not throw
        boundedTrace(chain)
    }

    @Test
    fun boundedTrace_outputLengthIsBounded_onPathologicalChain() {
        val chain = buildChain(causes = 10, suppressedPerCause = 10, framesPerSuppressed = 50)
        val result = boundedTrace(chain)
        assertTrue(
            "boundedTrace output exceeded 30000 chars (was ${result.length})",
            result.length < 30_000,
        )
    }

    @Test
    fun boundedTrace_truncatesAtMaxCauses() {
        // TA3: chain of 10 causes with maxCauses=5 — only 5 should appear
        val chain = buildChain(causes = 10, suppressedPerCause = 0, framesPerSuppressed = 0)
        val result = boundedTrace(chain, maxCauses = 5)
        val causeCount = result.lines().count { it.startsWith("Caused by: ") }
        assertTrue(
            "Expected at most 5 'Caused by:' entries, got $causeCount",
            causeCount <= 5,
        )
        assertTrue(
            "Expected truncation marker when chain exceeds maxCauses",
            result.contains("cause chain truncated"),
        )
    }

    @Test
    fun boundedTrace_truncatesAtMaxFrames() {
        // TA3: single exception with 100 frames, maxFrames=40 — at most 40 \tat lines
        val ex = RuntimeException("big stack").apply {
            stackTrace = Array(100) { StackTraceElement("Cls", "method", "File.kt", it) }
        }
        val result = boundedTrace(ex, maxFrames = 40)
        val frameCount = result.lines().count { it.startsWith("\tat ") }
        assertTrue(
            "Expected at most 40 frame lines, got $frameCount",
            frameCount <= 40,
        )
        assertTrue(
            "Expected frame truncation marker",
            result.contains("more frames truncated"),
        )
    }

    @Test
    fun voxLog_doesNotPropagateToCallerOnPathologicalChain() {
        // TA3: VoxLog.e must not throw regardless of exception chain depth.
        // Note: android.util.Log is unavailable in JVM unit tests; VoxLog.e will
        // catch the NoClassDefFoundError / UnsatisfiedLinkError from its inner
        // Log.e call and swallow it — asserting only that nothing escapes the caller.
        val chain = buildChain(causes = 10, suppressedPerCause = 10, framesPerSuppressed = 50)
        try {
            VoxLog.e("TestTag", "test message", chain)
        } catch (t: Throwable) {
            throw AssertionError("VoxLog.e propagated a Throwable to its caller: $t", t)
        }
    }
}
