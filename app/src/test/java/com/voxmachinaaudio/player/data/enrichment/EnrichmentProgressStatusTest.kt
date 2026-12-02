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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EnrichmentProgressStatus.fromInputs] — Rite of the Legible Vigil, Gate 1,
 * Logis P0 build-mode cure (no proof artifacts), extended at Gate 3 for the
 * Errant/Scrutator-Primus pre-merge scour fixes. `memory/proposed/
 * campaign_rite_of_the_legible_vigil.md` §5 G1, §6 G1-INV-3/INV-4/INV-7.
 *
 * Proves the FULL 8-state precedence table (that companion function's own
 * KDoc, checked in this exact order — rank 4 [MissingPrerequisite] is the
 * Gate 3 LV-1 [P1] addition, RAISED above the throttle/offline tiers in the
 * Fix-2 rework per Ergonomicus P1: a toggle left off never self-resolves, so
 * a stale throttle/offline signal must never mask it) at every boundary, the
 * Gate 3 "every variant carries the live (x, y) reading" fix (Errant top
 * finding), plus [formatRetryCountdown]'s own floor/rollover boundaries.
 * Pure JVM — no Android/Room dependency, no [RunWith] annotation needed.
 */
class EnrichmentProgressStatusTest {

    // -------------------------------------------------------------------
    // G1-INV-7 precedence — rank 1: y <= 0 wins over EVERYTHING else.
    // -------------------------------------------------------------------

    @Test
    fun `y less-equal 0 yields NothingToIdentify even when every other input would otherwise fire a different state`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 999, // x >= y would otherwise fire AllProcessed
            y = 0,
            haltReason = ScanGovernor.HaltReason.THERMAL_CEILING, // would otherwise fire Paused
            isOnline = false, // would otherwise fire Offline
            suspensionRemainingMs = 5_000L, // would otherwise fire RateLimited
            pacingWidenMs = 1_000L, // would otherwise fire PacingThrottled
            missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF, // would otherwise fire MissingPrerequisite
        )
        assertEquals(EnrichmentProgressStatus.NothingToIdentify, status)
    }

    @Test
    fun `a negative y also yields NothingToIdentify`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 0,
            y = -1,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertEquals(EnrichmentProgressStatus.NothingToIdentify, status)
    }

    // -------------------------------------------------------------------
    // G1-INV-7 precedence — rank 2: x >= y (y > 0) wins over Paused/Offline/
    // throttle/MissingPrerequisite.
    // -------------------------------------------------------------------

    @Test
    fun `x greater-equal y with y greater than 0 yields AllProcessed even under a halt, offline, throttle, and toggle disagreement`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 10,
            y = 10,
            haltReason = ScanGovernor.HaltReason.NOT_CHARGING,
            isOnline = false,
            suspensionRemainingMs = 5_000L,
            pacingWidenMs = 1_000L,
            missingToggle = EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
        )
        assertEquals(EnrichmentProgressStatus.AllProcessed(total = 10), status)
    }

    @Test
    fun `x strictly greater than y still yields AllProcessed carrying y as total, not x`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 15,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertEquals(EnrichmentProgressStatus.AllProcessed(total = 10), status)
    }

    @Test
    fun `x one less than y does NOT yield AllProcessed — the boundary just below the threshold`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 9,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertTrue(status is EnrichmentProgressStatus.Identifying)
    }

    // -------------------------------------------------------------------
    // G1-INV-7 precedence — rank 3: haltReason != null wins over Offline/
    // RateLimited/PacingThrottled/MissingPrerequisite.
    // -------------------------------------------------------------------

    @Test
    fun `a non-null haltReason yields Paused even while offline, throttled, and toggle-disagreeing`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = ScanGovernor.HaltReason.BATTERY_SAVER,
            isOnline = false,
            suspensionRemainingMs = 5_000L,
            pacingWidenMs = 1_000L,
            missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
        )
        assertEquals(
            EnrichmentProgressStatus.Paused(x = 1, y = 10, reason = LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY),
            status,
        )
    }

    @Test
    fun `every ScanGovernor HaltReason constant round-trips through Paused via LoudnessAcquisitionStatus fromVerdict`() {
        val expectations = mapOf(
            ScanGovernor.HaltReason.THERMAL_CEILING to LoudnessAcquisitionStatus.PAUSED_FOR_HEAT,
            ScanGovernor.HaltReason.NOT_CHARGING to LoudnessAcquisitionStatus.WAITING_FOR_CHARGER,
            ScanGovernor.HaltReason.ASSAY_IN_FLIGHT to LoudnessAcquisitionStatus.PAUSED_DURING_PLAYBACK,
            ScanGovernor.HaltReason.BATTERY_SAVER to LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY,
            ScanGovernor.HaltReason.LOW_BATTERY to LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY,
        )
        expectations.forEach { (reason, expectedInner) ->
            val status = EnrichmentProgressStatus.fromInputs(
                x = 0,
                y = 10,
                haltReason = reason,
                isOnline = true,
                suspensionRemainingMs = 0L,
                pacingWidenMs = 0L,
            )
            assertEquals(
                "HaltReason.$reason must translate to Paused($expectedInner)",
                EnrichmentProgressStatus.Paused(x = 0, y = 10, reason = expectedInner),
                status,
            )
        }
    }

    // -------------------------------------------------------------------
    // Gate 3, LV-1 [P1] Fix-2 rework (Ergonomicus P1) — rank 4:
    // missingToggle non-null wins over Offline/RateLimited/PacingThrottled
    // (ranks 5-7) — RAISED above the throttle/offline tiers because a toggle
    // left off never self-resolves; a stale "resuming in 2 hr"/"waiting for
    // a connection" signal must never mask the true actionable root.
    // -------------------------------------------------------------------

    @Test
    fun `a non-null missingToggle yields MissingPrerequisite even while offline, suspended, AND throttled — Gate 3 precedence raise`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 0,
            y = 500,
            haltReason = null,
            isOnline = false,
            suspensionRemainingMs = 5_000L,
            pacingWidenMs = 1_000L,
            missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
        )
        assertEquals(
            EnrichmentProgressStatus.MissingPrerequisite(
                x = 0,
                y = 500,
                missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            ),
            status,
        )
    }

    @Test
    fun `the symmetric fingerprint-on egress-off direction also yields MissingPrerequisite, named correctly, over a throttle signal`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 3,
            y = 40,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 42L,
            missingToggle = EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
        )
        assertEquals(
            EnrichmentProgressStatus.MissingPrerequisite(
                x = 3,
                y = 40,
                missingToggle = EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
            ),
            status,
        )
    }

    @Test
    fun `a null missingToggle (both toggles agree, or the Discogs single-toggle leg) falls through past rank 4 unaffected`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 3,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
            missingToggle = null,
        )
        assertEquals(EnrichmentProgressStatus.Identifying(x = 3, y = 10), status)
    }

    // -------------------------------------------------------------------
    // G1-INV-7 precedence — rank 5: !isOnline wins over RateLimited/
    // PacingThrottled (but NOT over a rank-4 missingToggle — proven above).
    // -------------------------------------------------------------------

    @Test
    fun `offline with no halt and no toggle disagreement yields Offline even while suspended and throttled`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = null,
            isOnline = false,
            suspensionRemainingMs = 5_000L,
            pacingWidenMs = 1_000L,
        )
        assertEquals(EnrichmentProgressStatus.Offline(x = 1, y = 10), status)
    }

    // -------------------------------------------------------------------
    // G1-INV-4 — the suspend-first ordering: rank 6 (RateLimited) wins over
    // rank 7 (PacingThrottled) when both are positive (but NOT over a
    // rank-4 missingToggle — proven above).
    // -------------------------------------------------------------------

    @Test
    fun `suspensionRemainingMs greater than 0 yields RateLimited even when pacingWidenMs is ALSO positive — G1-INV-4 suspend-first`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 12_345L,
            pacingWidenMs = 999_999L,
        )
        assertEquals(EnrichmentProgressStatus.RateLimited(x = 1, y = 10, remainingMs = 12_345L), status)
    }

    @Test
    fun `a suspensionRemainingMs of exactly 0 does NOT trip RateLimited — the strict greater-than-0 boundary`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertTrue(status is EnrichmentProgressStatus.Identifying)
    }

    // -------------------------------------------------------------------
    // G1-INV-4 tier 2 — rank 7: pacingWidenMs > 0 (with suspension at 0)
    // yields PacingThrottled.
    // -------------------------------------------------------------------

    @Test
    fun `pacingWidenMs greater than 0 with no suspension yields PacingThrottled`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 42L,
        )
        assertEquals(EnrichmentProgressStatus.PacingThrottled(x = 1, y = 10), status)
    }

    @Test
    fun `a pacingWidenMs of exactly 0 does NOT trip PacingThrottled — the strict greater-than-0 boundary`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 1,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertTrue(status is EnrichmentProgressStatus.Identifying)
    }

    // -------------------------------------------------------------------
    // Rank 8 — the else/default: genuinely nothing else in flight.
    // -------------------------------------------------------------------

    @Test
    fun `no halt, online, no suspension, no throttle, no toggle disagreement yields Identifying carrying x and y`() {
        val status = EnrichmentProgressStatus.fromInputs(
            x = 3,
            y = 10,
            haltReason = null,
            isOnline = true,
            suspensionRemainingMs = 0L,
            pacingWidenMs = 0L,
        )
        assertEquals(EnrichmentProgressStatus.Identifying(x = 3, y = 10), status)
        assertEquals("Identifying… (3 of 10)", status.listenerLabel)
    }

    // -------------------------------------------------------------------
    // Gate 3 Errant top finding — EVERY non-hidden variant carries the live
    // (x, y) reading it was derived from (no variant silently drops to a
    // held/stale/zeroed pair).
    // -------------------------------------------------------------------

    @Test
    fun `every reachable variant except the forced-zero NothingToIdentify carries the SAME live x and y it was derived from`() {
        val cases = listOf(
            EnrichmentProgressStatus.fromInputs(x = 3, y = 10, haltReason = null, isOnline = true, suspensionRemainingMs = 0L, pacingWidenMs = 0L),
            EnrichmentProgressStatus.fromInputs(x = 3, y = 10, haltReason = null, isOnline = true, suspensionRemainingMs = 5_000L, pacingWidenMs = 0L),
            EnrichmentProgressStatus.fromInputs(x = 3, y = 10, haltReason = null, isOnline = true, suspensionRemainingMs = 0L, pacingWidenMs = 500L),
            EnrichmentProgressStatus.fromInputs(x = 3, y = 10, haltReason = ScanGovernor.HaltReason.THERMAL_CEILING, isOnline = true, suspensionRemainingMs = 0L, pacingWidenMs = 0L),
            EnrichmentProgressStatus.fromInputs(x = 3, y = 10, haltReason = null, isOnline = false, suspensionRemainingMs = 0L, pacingWidenMs = 0L),
            EnrichmentProgressStatus.fromInputs(
                x = 3, y = 10, haltReason = null, isOnline = true, suspensionRemainingMs = 0L, pacingWidenMs = 0L,
                missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
            ),
        )
        cases.forEach { status ->
            assertEquals("${status::class.simpleName} must carry x=3", 3, status.x)
            assertEquals("${status::class.simpleName} must carry y=10", 10, status.y)
        }
    }

    @Test
    fun `AllProcessed carries x and y both equal to total`() {
        val status = EnrichmentProgressStatus.fromInputs(x = 10, y = 10, haltReason = null, isOnline = true, suspensionRemainingMs = 0L, pacingWidenMs = 0L)
        assertEquals(10, status.x)
        assertEquals(10, status.y)
    }

    @Test
    fun `NothingToIdentify carries the forced-zero x and y — the bar is hidden for this state regardless`() {
        assertEquals(0, EnrichmentProgressStatus.NothingToIdentify.x)
        assertEquals(0, EnrichmentProgressStatus.NothingToIdentify.y)
    }

    // -------------------------------------------------------------------
    // listenerLabel content — Identifying and RateLimited carry data into
    // their label; the rest are fixed strings. Wording below is the Gate 2
    // SANCTIONED Linguistica pass (campaign §13 "pre-staged for Gate 2" +
    // Gate 2 build brief) — no longer Fabricator placeholder text.
    // -------------------------------------------------------------------

    @Test
    fun `RateLimited listenerLabel embeds the formatted countdown`() {
        val status = EnrichmentProgressStatus.RateLimited(x = 1, y = 10, remainingMs = 90_000L)
        assertEquals("Paced by the server — resuming in 1 min 30 sec", status.listenerLabel)
    }

    @Test
    fun `RateLimited listenerLabel floors to resuming-shortly rather than a degenerate 0 sec countdown`() {
        val status = EnrichmentProgressStatus.RateLimited(x = 1, y = 10, remainingMs = 400L)
        assertEquals("Paced by the server — resuming shortly", status.listenerLabel)
    }

    @Test
    fun `PacingThrottled listenerLabel matches RateLimited's own floor wording — one shared meaning`() {
        assertEquals(
            EnrichmentProgressStatus.PacingThrottled(x = 1, y = 10).listenerLabel,
            EnrichmentProgressStatus.RateLimited(x = 1, y = 10, remainingMs = 0L).listenerLabel,
        )
    }

    @Test
    fun `MissingPrerequisite listenerLabel names the OFF toggle, distinctly per direction, on-vocabulary (never the retired word Fingerprinting)`() {
        val fingerprintOff = EnrichmentProgressStatus.MissingPrerequisite(
            x = 0, y = 10, missingToggle = EnrichmentProgressStatus.MissingToggle.FINGERPRINT_COMPUTE_OFF,
        )
        val lookupOff = EnrichmentProgressStatus.MissingPrerequisite(
            x = 0, y = 10, missingToggle = EnrichmentProgressStatus.MissingToggle.NETWORK_LOOKUP_OFF,
        )
        assertEquals("Acoustic signature is off — turn it on to identify", fingerprintOff.listenerLabel)
        assertEquals("The open music archives are off — turn them on to identify", lookupOff.listenerLabel)
        assertTrue(
            "the retired word 'fingerprint' must never appear (Gate C Linguistica ruling)",
            !fingerprintOff.listenerLabel.contains("fingerprint", ignoreCase = true),
        )
        assertTrue("the two directions must have DISTINCT wording", fingerprintOff.listenerLabel != lookupOff.listenerLabel)
    }

    // =========================================================================
    // formatRetryCountdown — internal formatter, exercised directly (same
    // module, `internal` visibility). Gate 2 sanctioned format: "{h} hr {m}
    // min" / "{m} min {s} sec" / "{s} sec"; floors to `null` (never "0 sec").
    // =========================================================================

    @Test
    fun `formatRetryCountdown floors a zero reading to null — never a degenerate 0 sec`() {
        assertEquals(null, formatRetryCountdown(0L))
    }

    @Test
    fun `formatRetryCountdown floors a negative reading to null — the one-tick display edge`() {
        assertEquals(null, formatRetryCountdown(-500L))
    }

    @Test
    fun `formatRetryCountdown floors a sub-second reading to null`() {
        assertEquals(null, formatRetryCountdown(400L))
    }

    @Test
    fun `formatRetryCountdown renders seconds-only below one minute`() {
        assertEquals("59 sec", formatRetryCountdown(59_000L))
    }

    @Test
    fun `formatRetryCountdown rounds down a sub-second remainder`() {
        assertEquals("1 sec", formatRetryCountdown(1_999L))
    }

    @Test
    fun `formatRetryCountdown renders minutes-and-seconds at exactly one minute`() {
        assertEquals("1 min 0 sec", formatRetryCountdown(60_000L))
    }

    @Test
    fun `formatRetryCountdown renders minutes-and-seconds below one hour`() {
        assertEquals("59 min 59 sec", formatRetryCountdown(3_599_000L))
    }

    @Test
    fun `formatRetryCountdown renders hours-and-minutes at exactly one hour, DROPPING seconds`() {
        assertEquals("1 hr 0 min", formatRetryCountdown(3_600_000L))
    }

    @Test
    fun `formatRetryCountdown renders hours-and-minutes for a multi-hour reading`() {
        assertEquals("2 hr 5 min", formatRetryCountdown(2L * 3_600_000L + 5L * 60_000L + 30_000L))
    }
}
