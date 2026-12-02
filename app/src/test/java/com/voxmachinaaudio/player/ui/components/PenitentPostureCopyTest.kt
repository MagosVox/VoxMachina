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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proof for the PENITENT POSTURE sub-line + GRANTED opacity copy — the exact seam that LIED on the
 * Galaxy S24 Ultra ("internal error at open" for a SHARED downgrade). Exercises the REAL production
 * functions the card calls (Law XXV — no re-modelled predicate). Rite of the Honest Petition.
 */
class PenitentPostureCopyTest {

    // ---- The S24-Ultra regression: SHARED downgrade must NOT read "internal error" ----

    @Test
    fun sharedDowngrade_namesTheTruth_notInternal() {
        // OPEN_TIME is the unmarked baseline — no clumsy "— at open" suffix.
        val line = penitentDeniedSubLine(AAudioRefusalReason.RATE_NOT_HONORED, RefusalPhase.OPEN_TIME)
        assertEquals("Output would not accept the source rate", line)
        assertFalse("SHARED downgrade must never read as an internal error", line.contains("Internal error"))
    }

    @Test
    fun sharedDowngrade_midSession_carriesThePhase() {
        val line = penitentDeniedSubLine(AAudioRefusalReason.RATE_NOT_HONORED, RefusalPhase.MID_SESSION)
        assertEquals("Output would not accept the source rate mid-session", line)
    }

    // ---- Phase honesty: COMMITTING must read "during startup", never "at open" ----

    @Test
    fun committingPhase_readsDuringStartup_notAtOpen() {
        // start()-fail and Arm-0 byte-geometry abort both refuse AFTER exclusive was established.
        val line = penitentDeniedSubLine(AAudioRefusalReason.INTERNAL, RefusalPhase.COMMITTING)
        assertEquals("Internal error during startup", line)
        assertFalse("COMMITTING must not claim 'at open'", line.contains("at open"))
    }

    @Test
    fun phaseSuffix_openTimeIsUnmarked_othersInformative() {
        assertEquals("", penitentRefusalPhaseSuffix(RefusalPhase.OPEN_TIME))
        assertEquals(" during startup", penitentRefusalPhaseSuffix(RefusalPhase.COMMITTING))
        assertEquals(" mid-session", penitentRefusalPhaseSuffix(RefusalPhase.MID_SESSION))
        assertEquals(" — playback stopped", penitentRefusalPhaseSuffix(RefusalPhase.Fallback))
    }

    // ---- Other(code) surfaces the real platform code (was lost to errCode==0 → INTERNAL) ----

    @Test
    fun otherCode_surfacesTheRealPlatformCode() {
        assertEquals("Platform error -895", penitentDeniedReasonLabel(AAudioRefusalReason.Other(-895)))
    }

    // ---- Capitalization discipline: every reason label is sentence-case ----

    @Test
    fun everyReasonLabel_isSentenceCase() {
        val reasons = listOf(
            AAudioRefusalReason.RATE_NOT_HONORED,
            AAudioRefusalReason.INVALID_FORMAT,
            AAudioRefusalReason.UNAVAILABLE,
            AAudioRefusalReason.ROUTE_INELIGIBLE,
            AAudioRefusalReason.RECONNECT_EXHAUSTED,
            AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED,
            AAudioRefusalReason.DEVICE_NOT_CONNECTED,
            AAudioRefusalReason.INTERNAL,
            AAudioRefusalReason.Other(-1),
        )
        for (r in reasons) {
            val label = penitentDeniedReasonLabel(r)
            assertTrue("label '$label' must start with an uppercase letter", label.first().isUpperCase())
        }
    }

    // ---- Only the genuinely-internal reason may read "Internal error" ----

    @Test
    fun onlyInternalReason_readsInternalError() {
        val reasons = listOf(
            AAudioRefusalReason.RATE_NOT_HONORED,
            AAudioRefusalReason.INVALID_FORMAT,
            AAudioRefusalReason.UNAVAILABLE,
            AAudioRefusalReason.ROUTE_INELIGIBLE,
            AAudioRefusalReason.RECONNECT_EXHAUSTED,
            AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED,
            AAudioRefusalReason.DEVICE_NOT_CONNECTED,
            AAudioRefusalReason.Other(-1),
        )
        for (r in reasons) {
            assertFalse(
                "reason $r must not collapse to 'Internal error'",
                penitentDeniedReasonLabel(r) == "Internal error",
            )
        }
        assertEquals("Internal error", penitentDeniedReasonLabel(AAudioRefusalReason.INTERNAL))
    }

    // ---- GRANTED opacity: only the witnessed-negative (2) may claim the mixer is in the path ----

    @Test
    fun grantedOpacity_divergedIsWitnessedNegative() {
        assertEquals("Mixer in the path — system converting", penitentGrantedOpacityLabel(2))
    }

    @Test
    fun grantedOpacity_unknownAndMatched_stayOpaque_neverClaimBypass() {
        val unknown = penitentGrantedOpacityLabel(0)  // pre-API-34 / not queryable
        val matched = penitentGrantedOpacityLabel(1)  // API 34+ hardware params match
        // Both must confess opacity and must NEVER assert "bypass" — mixer bypass is unwitnessable.
        assertEquals("Exclusive stream — path past the buffer unwitnessed", unknown)
        assertEquals(unknown, matched)
        assertFalse(unknown.lowercase().contains("bypass"))
        assertTrue(unknown.contains("unwitnessed"))
    }

    // ════════════════════════════════════════════════════════════════════════════════════════
    // Rite of the Native Petition Gate C — SHARED-native (PenitentNative) confessional copy
    // ════════════════════════════════════════════════════════════════════════════════════════
    //
    // TA1 (what tested): exercises the REAL [penitentNativeOpacityLabel] and the REAL
    //   [penitentDeniedReasonLabel] for [AAudioRefusalReason.RATE_NOT_HONORED] (the decline reason
    //   the Native Petition's rate-equality gate raises). Asserts the exact ruled strings AND sweeps
    //   the PenitentNative-tier strings for forbidden over-claiming tokens.
    // TA2 (user-observable behavior protected): a SHARED-native session puts the mixer structurally in
    //   the path, so the disclosure must confess the path past the mixer is unwitnessed and must NOT
    //   imply bit-perfect delivery, contamination-free output, or acceptance "by the output" (the DAC
    //   pins are never witnessed). A listener reading "Native rate — path past the mixer unwitnessed"
    //   is told the truth: native rate witnessed at the Engine handoff, nothing claimed past it.
    // TA3 (semantics preserved): Native Petition campaign §IV claim discipline — confessional register
    //   only; "bit-perfect" reserved for USB-iso; "contamination-free" / "accepted by the output"
    //   struck as over-reading on the target cohort.

    @Test
    fun nativeOpacity_isTheRuledConfessionalString() {
        assertEquals(
            "Native rate — path past the mixer unwitnessed",
            penitentNativeOpacityLabel(),
        )
    }

    @Test
    fun rateNotHonored_isTheRuledDeclineLabel() {
        // The native petition declines when realized rate ≠ requested → RATE_NOT_HONORED.
        assertEquals(
            "Output would not accept the source rate",
            penitentDeniedReasonLabel(AAudioRefusalReason.RATE_NOT_HONORED),
        )
    }

    @Test
    fun nativeTierStrings_carryNoForbiddenOverClaim() {
        // The PenitentNative-tier disclosure must never over-imply DAC delivery. These tokens are
        // struck by campaign §IV: "bit-perfect" (reserved for USB-iso), "contamination-free" and
        // "accepted by the output" (both over-imply post-HAL truth the witness cannot reach).
        val forbidden = listOf("bit-perfect", "contamination-free", "accepted by the output")
        val nativeStrings = listOf(
            penitentNativeOpacityLabel(),
            // RATE_NOT_HONORED is the PenitentNative-decline disclosure (no granted PenitentNative
            // sub-line yet routes through penitentDeniedReasonLabel, but the decline path does).
            penitentDeniedReasonLabel(AAudioRefusalReason.RATE_NOT_HONORED),
        )
        for (s in nativeStrings) {
            val lower = s.lowercase()
            for (tok in forbidden) {
                assertFalse(
                    "PenitentNative-tier string '$s' must NOT contain the forbidden over-claim token '$tok'",
                    lower.contains(tok),
                )
            }
        }
        // Positive confession: the opacity label must own the "unwitnessed" register.
        assertTrue(
            "PenitentNative opacity label must confess the path is unwitnessed",
            penitentNativeOpacityLabel().contains("unwitnessed"),
        )
    }
}
