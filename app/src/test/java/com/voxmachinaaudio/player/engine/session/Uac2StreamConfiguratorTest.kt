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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 (Ancient Voice Coda G2) — LOAD-BEARING UAC2 outcome-identity regression net.
 *
 * The zero-regression proof (Invariant 2 / R2): the UAC2 logic moved into
 * [Uac2StreamConfigurator] must produce outcomes IDENTICAL to the pre-G2 inline trunk
 * (old PSS:903-956 + 999-1110). The transfer-heavy body takes a live
 * [android.hardware.usb.UsbDeviceConnection], which a plain JVM cannot construct. This suite stays
 * a plain-JVM suite by design (no Mockito in the module, no Robolectric runner here); Robolectric
 * 4.13 is in the module and `PacedStreamingSessionRefusedChainTest` scripts a connection that way
 * for the UAC1 path, but no UAC2 body is driven that way. So the decision logic was factored into
 * pure `internal fun` predicates (the codebase pattern:
 * [Uac2StreamConfigurator.shouldAbortOnSelectorFailure],
 * [com.voxmachinaaudio.player.audio.ClockSelectorHelper.buildWIndex]). The configurator
 * body uses these predicates at the exact points the inline code used the equivalent boolean
 * expressions — a naming, not a logic change.
 *
 * Each test below pins one predicate to the EXACT pre-G2 inline condition, with the original
 * PSS line cited. If a future edit drifts the decision logic, these fail.
 */
class Uac2StreamConfiguratorTest {

    // ─── Pre-G2 PSS:948 — setCurSucceeded = setCurResultCode >= 0 ─────────────────

    @Test
    fun `setCurSucceededFor matches the pre-G2 rc greater-equal-zero rule`() {
        // PSS:948 verbatim: success iff controlTransfer rc >= 0.
        assertTrue(Uac2StreamConfigurator.setCurSucceededFor(3))
        assertTrue(Uac2StreamConfigurator.setCurSucceededFor(0))
        assertFalse(Uac2StreamConfigurator.setCurSucceededFor(-1))
        assertFalse(Uac2StreamConfigurator.setCurSucceededFor(Int.MIN_VALUE))
    }

    // ─── Pre-G2 PSS:1002-1004 — REQUIRED enforcement ──────────────────────────────

    @Test
    fun `shouldThrowRequired reproduces the pre-G2 REQUIRED-and-not-succeeded condition`() {
        // PSS:1002-1004: throw iff setCurBehavior == REQUIRED && !setCurSucceeded.
        assertTrue(Uac2StreamConfigurator.shouldThrowRequired(SetCurBehavior.REQUIRED, false))
        assertFalse(Uac2StreamConfigurator.shouldThrowRequired(SetCurBehavior.REQUIRED, true))
        assertFalse(Uac2StreamConfigurator.shouldThrowRequired(SetCurBehavior.OPTIONAL, false))
        assertFalse(Uac2StreamConfigurator.shouldThrowRequired(SetCurBehavior.SKIP, false))
    }

    // ─── Pre-G2 PSS:1016-1017 — fallback-path STALL guard ─────────────────────────

    @Test
    fun `shouldThrowFallbackStall reproduces the pre-G2 four-clause condition`() {
        // PSS:1016-1017: !clockRangeQuerySucceeded && !setCurSucceeded && rc < 0 && rate != baseline.
        // All four true → throw.
        assertTrue(
            Uac2StreamConfigurator.shouldThrowFallbackStall(
                clockRangeQuerySucceeded = false, setCurSucceeded = false,
                setCurResultCode = -1, requestedRateHz = 96000, scanBaselineRateHz = 44100,
            )
        )
        // Rate == baseline → harmless STALL, no throw.
        assertFalse(
            Uac2StreamConfigurator.shouldThrowFallbackStall(
                clockRangeQuerySucceeded = false, setCurSucceeded = false,
                setCurResultCode = -1, requestedRateHz = 44100, scanBaselineRateHz = 44100,
            )
        )
        // clockRangeQuerySucceeded → verified device, no throw.
        assertFalse(
            Uac2StreamConfigurator.shouldThrowFallbackStall(
                clockRangeQuerySucceeded = true, setCurSucceeded = false,
                setCurResultCode = -1, requestedRateHz = 96000, scanBaselineRateHz = 44100,
            )
        )
        // SET_CUR succeeded → no throw.
        assertFalse(
            Uac2StreamConfigurator.shouldThrowFallbackStall(
                clockRangeQuerySucceeded = false, setCurSucceeded = true,
                setCurResultCode = 3, requestedRateHz = 96000, scanBaselineRateHz = 44100,
            )
        )
        // rc >= 0 (not a STALL) → no throw.
        assertFalse(
            Uac2StreamConfigurator.shouldThrowFallbackStall(
                clockRangeQuerySucceeded = false, setCurSucceeded = false,
                setCurResultCode = 0, requestedRateHz = 96000, scanBaselineRateHz = 44100,
            )
        )
    }

    // ─── Pre-G2 PSS:1053 — clock readback mismatch ────────────────────────────────

    @Test
    fun `isClockReadbackMismatch reproduces the pre-G2 non-null-and-differs condition`() {
        // PSS:1053: throw iff readback != null && readback != requested.
        assertTrue(Uac2StreamConfigurator.isClockReadbackMismatch(48000, 96000))
        assertFalse(Uac2StreamConfigurator.isClockReadbackMismatch(96000, 96000)) // match
        assertFalse(Uac2StreamConfigurator.isClockReadbackMismatch(null, 96000))  // unsupported (non-fatal)
    }

    // ─── Pre-G2 selector-abort policy parity ──────────────────────────────────────

    @Test
    fun `shouldAbortOnSelectorFailure matches the PSS companion policy`() {
        // Parity with PacedStreamingSession.Companion.shouldAbortOnSelectorFailure:
        // REQUIRED → abort; OPTIONAL/SKIP → continue.
        assertTrue(Uac2StreamConfigurator.shouldAbortOnSelectorFailure(SetCurBehavior.REQUIRED))
        assertFalse(Uac2StreamConfigurator.shouldAbortOnSelectorFailure(SetCurBehavior.OPTIONAL))
        assertFalse(Uac2StreamConfigurator.shouldAbortOnSelectorFailure(SetCurBehavior.SKIP))
        assertEquals(
            PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.REQUIRED),
            Uac2StreamConfigurator.shouldAbortOnSelectorFailure(SetCurBehavior.REQUIRED),
        )
        assertEquals(
            PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.OPTIONAL),
            Uac2StreamConfigurator.shouldAbortOnSelectorFailure(SetCurBehavior.OPTIONAL),
        )
    }

    // ─── Outcome field mapping (the write-once shape PSS reads) ───────────────────

    @Test
    fun `Uac2SetCurOutcome carries the full UAC2 telemetry the inline trunk wrote`() {
        // A succeeded=true/rc=0 outcome shape with inert defaults for the telemetry a
        // no-selector, no-readback session never populates (Rite of the Fresh Witness:
        // no pre-confirmation skip exists anymore — every UAC2_PROVISIONAL-adjacent
        // outcome now comes from an unconditional SET_CUR).
        val outcome = Uac2SetCurOutcome(
            succeeded = true, resultCode = 0,
            clockReadbackRateHz = null,
            clockValidPollResult = ClockValidPollResult.UNSUPPORTED,
            clockValidPollElapsedMs = 0L,
            selectorControlsIssued = 0, selectorControlsFailed = 0,
        )
        assertTrue(outcome.succeeded)
        assertEquals(0, outcome.resultCode)
        assertEquals(null, outcome.clockReadbackRateHz)
        assertEquals(ClockValidPollResult.UNSUPPORTED, outcome.clockValidPollResult)
        assertEquals(0L, outcome.clockValidPollElapsedMs)
        assertEquals(0, outcome.selectorControlsIssued)
        assertEquals(0, outcome.selectorControlsFailed)
    }

    @Test
    fun `Uac2SetCurOutcome is a SetCurOutcomeCommon — write-once base contract`() {
        val outcome: SetCurOutcomeCommon = Uac2SetCurOutcome(
            succeeded = true, resultCode = 3,
            clockReadbackRateHz = 96000,
            clockValidPollResult = ClockValidPollResult.VALID,
            clockValidPollElapsedMs = 42L,
            selectorControlsIssued = 1, selectorControlsFailed = 0,
        )
        assertTrue(outcome.succeeded)
        assertEquals(3, outcome.resultCode)
    }
}
