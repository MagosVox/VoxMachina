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

package com.voxmachinaaudio.player.audio.dsd

import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Rite of the Unfolded Descent, G2-B cure contract item 4 ("Truth"): a read failure of the INCOMING track's bytes between the producer's crossing and the ring boundary ends the stream at the boundary (A is never
 * truncated) and is NEVER SILENT: it is logged at the catch site, with the exception, at WARN or above. The G2-B first sitting found `joinReadFailure` written and never read, so that failure left no trace. The log seam
 * is Robolectric's [ShadowLog] (the project's idiom, as `QueueEventBridgePassagePublishTest`). DECLARED fakes (TA3): the byte readers and the decimator are the plain-JVM [ExtendableDsdReader] and [JoinDecimator];
 * the host is driven directly on the test thread (no producer thread), so the order of events is exact.
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DsdJoinReadFailureLogTest {

    private companion object {
        const val CH = 2
        const val BPF = 2
        const val TRIM = 10
        const val LEN_A = 1_200
        const val LEN_B = 4_000
        const val FAILURE = "scripted failure of the incoming track's bytes"
    }

    private class Scene(bScript: List<Int>, bFailFromIndex: Int) {
        val aReader = ExtendableDsdReader(CH, LEN_A)
        val crossing = SwappableDsdByteSource(aReader)
        val dec = JoinDecimator(CH, BPF, TRIM)
        val source = DsdToPcmSource(crossing, DsdBitOrder.MSB_FIRST, 352_800, true) { _, _, _ -> dec }
        val key = DsdJoinKey(crossing.dsdRateHz, CH)
        val host = DsdJoinHost(key, source, crossing)
        val bReader = ExtendableDsdReader(CH, LEN_B, script = bScript, failFromIndex = bFailFromIndex, failWithoutExtension = true, indexBase = LEN_A)
        val ticket = DsdContinuationTicket(requireNotNull(primedDsdReader(bReader)), key) { true }

        /** Reads A to its HOLD, then stages and crosses B (primed at build, as the prewarm does). Returns the frames A delivered before the HOLD. */
        fun toCrossing(): Long {
            val buf = FloatArray(512 * CH)
            var guard = 0
            while (!source.isHolding && guard++ < 10_000) source.readInterleaved(buf, 512)
            assertTrue("A reached its HOLD", source.isHolding)
            assertTrue(host.stage(ticket))
            assertEquals("the ticket is staged primed", DsdContinuationTicket.State.STAGED, ticket.state)
            assertTrue("the crossing was made", host.tryCross())
            return source.deliveredFrames
        }

        /** Reads to the ring boundary N_A (the producer's `takeBoundary()` is called after every read, as the pipeline does); returns the frames read after the crossing. */
        fun drainToBoundary(): Long {
            val buf = FloatArray(64 * CH)
            var total = 0L
            var guard = 0
            while (guard++ < 100_000) {
                total += source.readInterleaved(buf, 64)
                if (source.takeBoundary()) return total
            }
            throw AssertionError("the boundary was never reached")
        }
    }

    private fun failureLogs() = ShadowLog.getLogs().filter { item ->
        item.type >= Log.WARN && ((item.msg ?: "").contains(FAILURE) || item.throwable?.message?.contains(FAILURE) == true)
    }

    // TA1: track B's reader is capped to ONE frame (2 bytes per channel) on its first read - the pre-read the crossing serves - so B's bytes do not complete the leading-trim frames A still owes (10); B's SECOND read, inside the
    //      window between the crossing and the ring boundary, throws IOException("scripted failure of the incoming track's bytes"). Driving the real DsdToPcmSource and DsdJoinHost on the test thread asserts: (1) the stream ends
    //      at EXACTLY N_A = delivered-at-crossing + 10 frames (A whole, nothing cut: the post-crossing read count is the 10 owed frames, all the tail A is owed), (2) the source is exhausted, (3) at least one ShadowLog entry of
    //      priority WARN or above carries the failure (its message or its throwable's message contains the scripted text) - the catch site LOGS, (4) the log was made by the failure and not by the setup: before the failure was
    //      provoked no such entry existed (cleared log, checked after toCrossing()). POSITIVE CONTROL: a planted Log.w with the same text IS seen by the matcher (the seam captures), and a clean join (no failing byte) logs no
    //      entry of the kind at all and ends at the same N_A through B's bytes.
    // TA2: if the next track's file fails at the very moment the player hands over to it, the track that was ending still plays to its last sample, and the failure leaves a trace in the log for whoever has to find out why
    //      the next track did not follow; it is never swallowed in silence.
    // TA3: the cure contract item 4 ("A B read failure after the crossing is logged at the catch site; joinReadFailure is cut, or read where it is logged"); contract 11.10 item 6 ("After the crossing, a B read error ends the
    //      stream at the marker and never truncates A"); NEVER hide truth (the project's standing rule for failures).
    @Test
    fun `a failure of track B inside the join window ends the stream at N_A and is logged`() {
        ShadowLog.clear()
        val planted = "planted: $FAILURE"
        Log.w("PositiveControl", planted)
        assertEquals("positive control: the seam captures a WARN carrying the text", 1, failureLogs().size)
        ShadowLog.clear()

        val failing = Scene(bScript = listOf(2), bFailFromIndex = 2)
        val deliveredAtCross = failing.toCrossing()
        assertEquals("nothing was logged by the setup", 0, failureLogs().size)
        val after = failing.drainToBoundary()
        assertEquals("A is whole: exactly the owed tail up to N_A, no more and no fewer", TRIM.toLong(), after)
        assertEquals(deliveredAtCross + TRIM, failing.source.deliveredFrames)
        assertTrue("the stream ENDS at the boundary after a failure of B", failing.source.isExhausted)
        assertTrue("the failure was logged at WARN or above with its text: ${ShadowLog.getLogs().map { it.type to it.msg }}", failureLogs().isNotEmpty())

        ShadowLog.clear()
        val clean = Scene(bScript = emptyList(), bFailFromIndex = Int.MAX_VALUE)
        val cleanDelivered = clean.toCrossing()
        val cleanAfter = clean.drainToBoundary()
        assertEquals("a clean join delivers the same owed tail", TRIM.toLong(), cleanAfter)
        assertEquals(cleanDelivered + TRIM, clean.source.deliveredFrames)
        assertFalse("a clean join continues into B (not exhausted)", clean.source.isExhausted)
        assertFalse("a clean join logs no failure", failureLogs().isNotEmpty())
    }
}
