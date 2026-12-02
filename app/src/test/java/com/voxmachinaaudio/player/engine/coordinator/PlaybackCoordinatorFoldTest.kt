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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import com.voxmachinaaudio.player.engine.workflow.userVisibleCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin tests for [PlaybackCoordinator]'s fold-with-count error inbox
 * mechanism (Rite of the Tallied Voice, Gate G1 — "The Tally").
 *
 * Exercises `addError`'s `foldOrInsert` behavior directly through the public
 * surface (mirrors [PlaybackCoordinatorTest]'s construction pattern — no
 * mocking framework, no Android dependency).
 */
class PlaybackCoordinatorFoldTest {

    // ---- Helpers ----

    private fun newCoordinator() = PlaybackCoordinator()

    /** A non-track-rejection EngineError with an explicit, controllable triple. */
    private fun classicalError(
        code: String = ErrorCode.DAC_DISCONNECTED,
        summary: String = "Connection to DAC lost [E01]",
        detail: String? = null,
    ) = EngineError(id = -1L, code = code, summary = summary, detail = detail)

    /** A track-rejection (skip) EngineError with an explicit, controllable triple. */
    private fun skipError(
        code: String = ErrorCode.SKIP_UNSUPPORTED,
        summary: String = "Track skipped — incompatible with current DAC configuration (Foo)",
        detail: String? = null,
    ) = EngineError(id = -1L, code = code, summary = summary, detail = detail)

    // ==== Same-triple folding ====

    @Test
    fun `same triple folds — count increments to 2`() {
        val c = newCoordinator()
        c.addError(classicalError())
        c.addError(classicalError())
        val errors = c.snapshot().errors
        assertEquals(1, errors.size)
        assertEquals(2, errors.first().count)
    }

    @Test
    fun `same triple folds three times — count reaches 3`() {
        val c = newCoordinator()
        c.addError(classicalError())
        c.addError(classicalError())
        c.addError(classicalError())
        val errors = c.snapshot().errors
        assertEquals(1, errors.size)
        assertEquals(3, errors.first().count)
    }

    @Test
    fun `fold retains the id of the ORIGINAL matched entry, not the candidate's fresh id`() {
        val c = newCoordinator()
        // Use addError(raw) so the coordinator allocates real errorIdCounter ids —
        // exercising the actual "candidate id discarded" path (INV-T8), not just
        // the pre-built EngineError overload's caller-supplied id. This raw string
        // humanizes to DAC_DISCONNECTED (E01), NOT a track-rejection code, so it is
        // fold-eligible (unlike "Track skipped" messages, which are exempt).
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19")
        val originalId = c.snapshot().errors.first().id

        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19")
        val afterFold = c.snapshot().errors.first()

        assertEquals("folded entry must retain the id it folds into", originalId, afterFold.id)
        assertEquals(2, afterFold.count)
    }

    @Test
    fun `fold moves the folded entry to index 0 (refresh recency, R1)`() {
        val c = newCoordinator()
        c.addError(classicalError(summary = "First distinct error [E07]", code = ErrorCode.PLAYBACK_ERROR))
        c.addError(classicalError()) // DAC lost, first occurrence
        c.addError(classicalError(summary = "Second distinct error [E03]", code = ErrorCode.TRANSPORT_ERROR))
        // Re-trigger the DAC-lost error — it should fold and jump back to index 0.
        c.addError(classicalError())

        val errors = c.snapshot().errors
        assertEquals(ErrorCode.DAC_DISCONNECTED, errors.first().code)
        assertEquals(2, errors.first().count)
    }

    // ==== Differing-triple appends ====

    @Test
    fun `differing code appends separately, no fold`() {
        val c = newCoordinator()
        c.addError(classicalError(code = ErrorCode.DAC_DISCONNECTED, summary = "Same text [E01]"))
        c.addError(classicalError(code = ErrorCode.PLAYBACK_ERROR, summary = "Same text [E01]"))
        val errors = c.snapshot().errors
        assertEquals(2, errors.size)
        assertTrue(errors.all { it.count == 1 })
    }

    @Test
    fun `differing summary appends separately, no fold`() {
        val c = newCoordinator()
        c.addError(classicalError(summary = "Connection to DAC lost [E01]"))
        c.addError(classicalError(summary = "A different message [E01]"))
        val errors = c.snapshot().errors
        assertEquals(2, errors.size)
        assertTrue(errors.all { it.count == 1 })
    }

    @Test
    fun `differing detail appends separately, no fold`() {
        val c = newCoordinator()
        c.addError(classicalError(detail = "raw exception A"))
        c.addError(classicalError(detail = "raw exception B"))
        val errors = c.snapshot().errors
        assertEquals(2, errors.size)
        assertTrue(errors.all { it.count == 1 })
    }

    @Test
    fun `null detail vs non-null detail are distinct, no fold`() {
        val c = newCoordinator()
        c.addError(classicalError(detail = null))
        c.addError(classicalError(detail = "some detail"))
        val errors = c.snapshot().errors
        assertEquals(2, errors.size)
    }

    // ==== typedReason-carrying errors (probe-failure path) ====

    /**
     * Build an [EngineError] exactly the way the production probe-failure path does
     * ([com.voxmachinaaudio.player.engine.queue.QueueEventBridge] `:2227-2236`):
     * summary from [userVisibleCopy] + code suffix, detail from
     * [ProbeFailureReason.displayMessage], typed reason threaded through. The
     * (code, summary, detail) triple is thereby ENTANGLED with the reason — two
     * different reason subtypes cannot hand-collide on the triple.
     */
    private fun probeFailureError(reason: ProbeFailureReason) = EngineError(
        id = -1L,
        code = ErrorCode.NETWORK_PROBE_FAILED,
        summary = "${reason.userVisibleCopy()} [${ErrorCode.NETWORK_PROBE_FAILED}]",
        detail = reason.displayMessage(),
        typedReason = reason,
    )

    @Test
    fun `same triple with same non-null typedReason folds - count increments and typedReason survives`() {
        val c = newCoordinator()
        val reason = ProbeFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        c.addError(probeFailureError(reason))
        c.addError(probeFailureError(reason))

        val errors = c.snapshot().errors
        assertEquals("identical probe-failure triples must fold", 1, errors.size)
        assertEquals(2, errors.first().count)
        assertEquals(
            "typedReason must survive the fold's copy-and-reinsert",
            reason,
            errors.first().typedReason,
        )
    }

    @Test
    fun `different ProbeFailureReason subtypes produce different triples - no fold`() {
        val c = newCoordinator()
        val openFailed = ProbeFailureReason.NetworkOpenFailed(httpCode = 500, message = "Internal Server Error")
        val netError = ProbeFailureReason.NetworkError(java.io.IOException("connection refused"))
        c.addError(probeFailureError(openFailed))
        c.addError(probeFailureError(netError))

        val errors = c.snapshot().errors
        assertEquals("distinct reason subtypes must append separately", 2, errors.size)
        assertTrue(errors.all { it.count == 1 })
        // Each entry retains its own typed reason — neither was absorbed.
        assertTrue(errors.any { it.typedReason == netError })
        assertTrue(errors.any { it.typedReason == openFailed })
    }

    // ==== Track-rejection exemption (E3/AR-D) ====

    @Test
    fun `track-rejection codes NEVER fold even with identical triples`() {
        val c = newCoordinator()
        c.addError(skipError())
        c.addError(skipError())
        val errors = c.snapshot().errors
        assertEquals(2, errors.size)
        assertTrue("skip entries must never carry a fold count", errors.all { it.count == 1 })
    }

    @Test
    fun `skip codes across the full declared range never fold`() {
        val c = newCoordinator()
        val skipCodes = listOf(
            ErrorCode.SKIP_NO_RATE, ErrorCode.SKIP_MULTICHANNEL_DSD, "E39",
        )
        skipCodes.forEach { code ->
            c.addError(skipError(code = code, summary = "identical byte-for-byte [${code}]"))
            c.addError(skipError(code = code, summary = "identical byte-for-byte [${code}]"))
        }
        // 3 codes x 2 addError calls each, none folded = 6 entries (fits exactly at MAX_ERRORS cap).
        assertEquals(6, c.snapshot().errors.size)
        assertTrue(c.snapshot().errors.all { it.count == 1 })
    }

    // ==== isTrackRejection range semantics ====

    @Test
    fun `isTrackRejection is true for E20, E32, E39`() {
        assertTrue(ErrorCode.isTrackRejection("E20"))
        assertTrue(ErrorCode.isTrackRejection("E32"))
        assertTrue(ErrorCode.isTrackRejection("E39"))
    }

    @Test
    fun `isTrackRejection is false for E19, E40, E41, E01`() {
        assertFalse(ErrorCode.isTrackRejection("E19"))
        assertFalse(ErrorCode.isTrackRejection("E40"))
        assertFalse(ErrorCode.isTrackRejection("E41"))
        assertFalse(ErrorCode.isTrackRejection("E01"))
    }

    @Test
    fun `isTrackRejection is false for malformed or non-numeric codes`() {
        assertFalse(ErrorCode.isTrackRejection("EXX"))
        assertFalse(ErrorCode.isTrackRejection(""))
        assertFalse(ErrorCode.isTrackRejection("E"))
    }

    // ==== Cap interplay ====

    @Test
    fun `fold at cap does not evict — inbox stays at MAX_ERRORS, count increments`() {
        val c = newCoordinator()
        // Fill to exactly MAX_ERRORS (6) with distinct entries.
        repeat(PlaybackCoordinator.MAX_ERRORS) { i ->
            c.addError(classicalError(code = ErrorCode.PLAYBACK_ERROR, summary = "distinct #$i [E07]"))
        }
        assertEquals(PlaybackCoordinator.MAX_ERRORS, c.snapshot().errors.size)

        // Re-trigger the oldest (tail) entry's exact triple — it folds in place
        // (moves to head) rather than the inbox growing past the cap.
        c.addError(classicalError(code = ErrorCode.PLAYBACK_ERROR, summary = "distinct #0 [E07]"))

        val errors = c.snapshot().errors
        assertEquals(PlaybackCoordinator.MAX_ERRORS, errors.size)
        assertEquals("distinct #0 [E07]", errors.first().summary)
        assertEquals(2, errors.first().count)
    }

    @Test
    fun `fresh add at cap evicts the tail entry`() {
        val c = newCoordinator()
        repeat(PlaybackCoordinator.MAX_ERRORS) { i ->
            c.addError(classicalError(code = ErrorCode.PLAYBACK_ERROR, summary = "distinct #$i [E07]"))
        }
        val tailBefore = c.snapshot().errors.last()
        assertEquals("distinct #0 [E07]", tailBefore.summary)

        // A genuinely new, non-matching entry — must evict the tail, not fold.
        c.addError(classicalError(code = ErrorCode.PLAYBACK_ERROR, summary = "distinct #6 [E07]"))

        val errors = c.snapshot().errors
        assertEquals(PlaybackCoordinator.MAX_ERRORS, errors.size)
        assertTrue("evicted tail entry must be gone", errors.none { it.summary == "distinct #0 [E07]" })
        assertEquals("distinct #6 [E07]", errors.first().summary)
    }

    // ==== Count monotonicity ====

    @Test
    fun `count is monotonically non-decreasing across repeated folds`() {
        val c = newCoordinator()
        var lastCount = 0
        repeat(5) {
            c.addError(classicalError())
            val count = c.snapshot().errors.first().count
            assertTrue("count must never decrease ($lastCount -> $count)", count > lastCount)
            lastCount = count
        }
        assertEquals(5, lastCount)
    }

    @Test
    fun `dismissing a folded entry removes the whole tally, not one occurrence`() {
        val c = newCoordinator()
        c.addError(classicalError())
        c.addError(classicalError())
        c.addError(classicalError())
        val folded = c.snapshot().errors.first()
        assertEquals(3, folded.count)

        c.dismissError(folded.id)

        assertTrue("dismiss must remove the whole folded fact", c.snapshot().errors.isEmpty())
    }
}
