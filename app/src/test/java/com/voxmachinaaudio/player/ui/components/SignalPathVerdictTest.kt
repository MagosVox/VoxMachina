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

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate A host-test matrix for [deriveSignalPathVerdict].
 *
 * Each test corresponds to one row of the §10 result matrix (A–H). The matrix IS the spec:
 * input combinations → expected (claim, confidence) per property + verdict headline. Exercises
 * the REAL production function per Law XXV (no re-modelled predicate).
 *
 * ## Matrix rows (§10)
 * | # | Scenario | Sharing | Transport | Mixer | Verdict |
 * |---|---|---|---|---|---|
 * | A | EXCLUSIVE · native · small burst · API≥34 fwConv=1 | Exclusive·Inf | Fast path·Prob | No conversion (HW)·Wit | No alteration indicated |
 * | B | EXCLUSIVE · native · small burst · pre-34 (24/48, 96) | Exclusive·Inf | Fast path·Prob | Presence unwitnessed·Unv | No alteration indicated |
 * | C | EXCLUSIVE · >192 kHz · large burst · pre-34 (DSD→352.8, 7056) | Exclusive·Inf | Framework-direct·Inf | Not mixer-resampled·Inf | No alteration indicated |
 * | D | EXCLUSIVE · >192 kHz · API≥34 fwConv=1 | Exclusive·Inf | Framework-direct·Inf | No conversion (HW)·Wit | No alteration indicated |
 * | E | SHARED · ≤192 kHz · non-native · large burst (16/44.1, 882) | Shared·Inf | Buffered·Prob | In path (shared)·Prob | Altered by the system |
 * | F | Any · API≥34 fwConv=2 | (either) | (per burst/rate) | Framework/HAL conversion·Wit | Altered by the system |
 * | G | EXCLUSIVE · native · large burst · pre-34 | Exclusive·Inf | Buffered·Prob | Indeterminate·Unv | Path undetermined |
 * | H | EXCLUSIVE · non-native ≤192 kHz · small burst · pre-34 | Exclusive·Inf | Fast path·Prob | Presence unwitnessed·Unv | Path undetermined |
 *
 * LG G8 calibration:
 *  - 24/48 → 96: row B.
 *  - 16/44.1 → 882: row E.
 *  - DSD64 → 352800 → 7056: row C.
 *
 * Rite of the Witnessed Path — Gate A.
 */
class SignalPathVerdictTest {

    // ── Test helpers ────────────────────────────────────────────────────────────

    private val EXCLUSIVE = HereticalPosture.PenitentGranted(transformation = null)
    private val SHARED    = HereticalPosture.PenitentNative(transformation = null)

    /** Device fast-path at 48k: 96 frames = 2 ms. */
    private val DEVICE_FAST_FRAMES  = 96
    /** Device low-latency rate. */
    private val DEVICE_RATE_HZ      = 48_000

    private fun exclusive(
        framesPerBurst: Int,
        realizedRateHz: Int,
        frameworkConversion: Int = 0,
        apiLevel: Int = 30,
        deviceFastPathFrames: Int = DEVICE_FAST_FRAMES,
        deviceLowLatencyRateHz: Int = DEVICE_RATE_HZ,
    ) = deriveSignalPathVerdict(
        posture                 = EXCLUSIVE,
        framesPerBurst          = framesPerBurst,
        realizedRateHz          = realizedRateHz,
        frameworkConversion     = frameworkConversion,
        apiLevel                = apiLevel,
        deviceFastPathFrames    = deviceFastPathFrames,
        deviceLowLatencyRateHz  = deviceLowLatencyRateHz,
    )

    private fun shared(
        framesPerBurst: Int,
        realizedRateHz: Int,
        frameworkConversion: Int = 0,
        apiLevel: Int = 30,
        deviceFastPathFrames: Int = DEVICE_FAST_FRAMES,
        deviceLowLatencyRateHz: Int = DEVICE_RATE_HZ,
    ) = deriveSignalPathVerdict(
        posture                 = SHARED,
        framesPerBurst          = framesPerBurst,
        realizedRateHz          = realizedRateHz,
        frameworkConversion     = frameworkConversion,
        apiLevel                = apiLevel,
        deviceFastPathFrames    = deviceFastPathFrames,
        deviceLowLatencyRateHz  = deviceLowLatencyRateHz,
    )

    // ── Row A: EXCLUSIVE · native · small burst · API≥34 fwConv=1 ──────────────
    // 48k, 96 frames = 2 ms burst. Device rate = 48k (native). API≥34 + fwConv=1.
    // Expected: Sharing=Exclusive·Inf, Transport=Fast path·Prob, Mixer=No conversion·Wit.
    // Verdict: No alteration indicated (Witnessed).

    @Test
    fun rowA_exclusive_native_smallBurst_api34_fwConv1_sharing() {
        val v = exclusive(
            framesPerBurst        = 96,
            realizedRateHz        = 48_000,
            frameworkConversion   = 1,
            apiLevel              = 34,
        )
        assertEquals(Confidence.INFERRED, v.sharing.confidence)
        assertTrue(
            "Sharing claim must contain 'Exclusive' — got '${v.sharing.claim}'",
            v.sharing.claim.contains("Exclusive", ignoreCase = true),
        )
    }

    @Test
    fun rowA_exclusive_native_smallBurst_api34_fwConv1_transport() {
        val v = exclusive(
            framesPerBurst        = 96,
            realizedRateHz        = 48_000,
            frameworkConversion   = 1,
            apiLevel              = 34,
        )
        assertEquals(Confidence.PROBABLE, v.transport.confidence)
        assertTrue(
            "Transport claim must indicate fast path — got '${v.transport.claim}'",
            v.transport.claim.contains("Fast", ignoreCase = true) ||
            v.transport.claim.contains("fast", ignoreCase = true),
        )
    }

    @Test
    fun rowA_exclusive_native_smallBurst_api34_fwConv1_mixer() {
        val v = exclusive(
            framesPerBurst        = 96,
            realizedRateHz        = 48_000,
            frameworkConversion   = 1,
            apiLevel              = 34,
        )
        assertEquals(Confidence.WITNESSED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must indicate no conversion at HW — got '${v.mixer.claim}'",
            v.mixer.claim.contains("No conversion", ignoreCase = true) ||
            v.mixer.claim.contains("no conversion", ignoreCase = true),
        )
    }

    @Test
    fun rowA_exclusive_native_smallBurst_api34_fwConv1_verdict() {
        val v = exclusive(
            framesPerBurst        = 96,
            realizedRateHz        = 48_000,
            frameworkConversion   = 1,
            apiLevel              = 34,
        )
        assertEquals("No alteration indicated", v.verdictHeadline)
        assertEquals(Confidence.WITNESSED, v.verdictConfidence)
    }

    // ── Row B: EXCLUSIVE · native · small burst · pre-34 (24/48k, 96 frames) ──
    // LG G8 field case: 96 frames burst at 48k = 2 ms. Native rate. Pre-API-34.
    // Expected: Sharing=Exclusive·Inf, Transport=Fast path·Prob, Mixer=Presence unwitnessed·Unv.
    // Verdict: No alteration indicated (Unverified).

    @Test
    fun rowB_exclusive_native_smallBurst_pre34_sharing() {
        val v = exclusive(framesPerBurst = 96, realizedRateHz = 48_000, apiLevel = 30)
        assertEquals(Confidence.INFERRED, v.sharing.confidence)
        assertTrue(v.sharing.claim.contains("Exclusive", ignoreCase = true))
    }

    @Test
    fun rowB_exclusive_native_smallBurst_pre34_transport() {
        val v = exclusive(framesPerBurst = 96, realizedRateHz = 48_000, apiLevel = 30)
        assertEquals(Confidence.PROBABLE, v.transport.confidence)
        assertTrue(v.transport.claim.contains("Fast", ignoreCase = true))
    }

    @Test
    fun rowB_exclusive_native_smallBurst_pre34_mixer() {
        val v = exclusive(framesPerBurst = 96, realizedRateHz = 48_000, apiLevel = 30)
        assertEquals(Confidence.UNVERIFIED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must be 'Presence unwitnessed' — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Presence unwitnessed"),
        )
        // The word "absence" is FORBIDDEN (§10 ruling 4 — bit-perfect-misread risk).
        assertFalse(
            "Mixer claim must NOT contain the word 'absence'",
            v.mixer.claim.lowercase().contains("absence"),
        )
    }

    @Test
    fun rowB_exclusive_native_smallBurst_pre34_verdict() {
        val v = exclusive(framesPerBurst = 96, realizedRateHz = 48_000, apiLevel = 30)
        assertEquals("No alteration indicated", v.verdictHeadline)
        assertEquals(Confidence.UNVERIFIED, v.verdictConfidence)
    }

    // ── Row C: EXCLUSIVE · >192 kHz · large burst · pre-34 (DSD→352.8k, 7056) ──
    // LG G8 field case: 7056 frames at 352,800 Hz = 20 ms burst. >192k = DIRECT endpoint.
    // Expected: Sharing=Exclusive·Inf, Transport=Framework-direct·Inf, Mixer=Not mixer-resampled·Inf.
    // Verdict: No alteration indicated (Inferred).

    @Test
    fun rowC_exclusive_highRate_largeBurst_pre34_transport() {
        val v = exclusive(
            framesPerBurst     = 7056,
            realizedRateHz     = 352_800,
            apiLevel           = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.INFERRED, v.transport.confidence)
        assertTrue(
            "Transport claim must indicate framework-direct — got '${v.transport.claim}'",
            v.transport.claim.contains("Framework-direct", ignoreCase = true) ||
            v.transport.claim.contains("framework-direct", ignoreCase = true),
        )
    }

    @Test
    fun rowC_exclusive_highRate_largeBurst_pre34_mixer() {
        val v = exclusive(
            framesPerBurst     = 7056,
            realizedRateHz     = 352_800,
            apiLevel           = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.INFERRED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must indicate 'Not mixer-resampled' — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Not mixer-resampled"),
        )
    }

    @Test
    fun rowC_exclusive_highRate_largeBurst_pre34_verdict() {
        val v = exclusive(
            framesPerBurst     = 7056,
            realizedRateHz     = 352_800,
            apiLevel           = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals("No alteration indicated", v.verdictHeadline)
        assertEquals(Confidence.INFERRED, v.verdictConfidence)
    }

    // ── Row D: EXCLUSIVE · >192 kHz · API≥34 fwConv=1 ─────────────────────────
    // Best high-rate case: structural exclusion + HW getter corroboration.
    // Expected: Transport=Framework-direct·Inf, Mixer=Not mixer-resampled (no conversion HW)·Wit.
    // Verdict: No alteration indicated (Witnessed) — best available.

    @Test
    fun rowD_exclusive_highRate_api34_fwConv1_mixer() {
        val v = exclusive(
            framesPerBurst       = 7056,
            realizedRateHz       = 352_800,
            frameworkConversion  = 1,
            apiLevel             = 34,
        )
        assertEquals(Confidence.WITNESSED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must mention 'Not mixer-resampled' and HW corroboration — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Not mixer-resampled"),
        )
    }

    @Test
    fun rowD_exclusive_highRate_api34_fwConv1_verdict() {
        val v = exclusive(
            framesPerBurst       = 7056,
            realizedRateHz       = 352_800,
            frameworkConversion  = 1,
            apiLevel             = 34,
        )
        assertEquals("No alteration indicated", v.verdictHeadline)
        assertEquals(Confidence.WITNESSED, v.verdictConfidence)
    }

    // ── Row E: SHARED · ≤192 kHz · non-native · large burst (16/44.1k, 882) ──
    // LG G8 field case: 882 frames at 44,100 Hz = 20 ms burst. Non-native rate (44.1k ≠ 48k).
    // Worst fidelity: mixed + resampled. Mixer = In path (Probable); verdict = Altered.
    // Expected: Sharing=Shared·Inf, Transport=Buffered·Prob, Mixer=In path·Prob.
    // Verdict: Altered by the system (Probable).

    @Test
    fun rowE_shared_nonNative_largeBurst_sharing() {
        val v = shared(
            framesPerBurst         = 882,
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.INFERRED, v.sharing.confidence)
        assertTrue(v.sharing.claim.contains("Shared", ignoreCase = true))
    }

    @Test
    fun rowE_shared_nonNative_largeBurst_transport() {
        val v = shared(
            framesPerBurst         = 882,
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.PROBABLE, v.transport.confidence)
        assertTrue(
            "Transport claim must indicate buffered — got '${v.transport.claim}'",
            v.transport.claim.contains("Buffered", ignoreCase = true),
        )
    }

    @Test
    fun rowE_shared_nonNative_largeBurst_mixer() {
        val v = shared(
            framesPerBurst         = 882,
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.PROBABLE, v.mixer.confidence)
        assertTrue(
            "Mixer claim must indicate 'In path' — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("In path"),
        )
    }

    @Test
    fun rowE_shared_nonNative_largeBurst_verdict() {
        val v = shared(
            framesPerBurst         = 882,
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals("Altered by the system", v.verdictHeadline)
        assertEquals(Confidence.PROBABLE, v.verdictConfidence)
    }

    // ── Row F: Any · API≥34 fwConv=2 ───────────────────────────────────────────
    // Framework/HAL conversion confirmed (witnessed-negative). Verdict = Altered (Witnessed).
    // The fwConv=2 dominator fires regardless of posture or rate.

    @Test
    fun rowF_any_api34_fwConv2_mixer() {
        val vExclusive = exclusive(
            framesPerBurst       = 96,
            realizedRateHz       = 48_000,
            frameworkConversion  = 2,
            apiLevel             = 34,
        )
        assertEquals(Confidence.WITNESSED, vExclusive.mixer.confidence)
        assertTrue(
            "Mixer claim must indicate conversion confirmed — got '${vExclusive.mixer.claim}'",
            vExclusive.mixer.claim.startsWith("Framework/HAL conversion confirmed"),
        )
    }

    @Test
    fun rowF_any_api34_fwConv2_verdict() {
        val vExclusive = exclusive(
            framesPerBurst       = 96,
            realizedRateHz       = 48_000,
            frameworkConversion  = 2,
            apiLevel             = 34,
        )
        assertEquals("Altered by the system", vExclusive.verdictHeadline)
        assertEquals(Confidence.WITNESSED, vExclusive.verdictConfidence)
    }

    @Test
    fun rowF_shared_api34_fwConv2_alsoFires() {
        val vShared = shared(
            framesPerBurst       = 882,
            realizedRateHz       = 44_100,
            frameworkConversion  = 2,
            apiLevel             = 34,
        )
        assertEquals(Confidence.WITNESSED, vShared.mixer.confidence)
        assertEquals("Altered by the system", vShared.verdictHeadline)
    }

    @Test
    fun rowF_highRate_api34_fwConv2_witnessedConversionWins() {
        // Scrutator seam: at >192 kHz with a confirmed HW conversion, the fwConv=2 dominator must
        // win over the >192 kHz "framework-direct" arm (a HAL/firmware SRC can convert below the
        // framework's direct routing). Conversion confirmed → Altered, not "not mixer-resampled".
        val v = exclusive(
            framesPerBurst       = 7056,
            realizedRateHz       = 352_800,
            frameworkConversion  = 2,
            apiLevel             = 34,
        )
        assertEquals(Confidence.WITNESSED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must be conversion confirmed even at >192 kHz — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Framework/HAL conversion confirmed"),
        )
        assertEquals("Altered by the system", v.verdictHeadline)
    }

    // ── Row G: EXCLUSIVE · native · large burst · pre-34 ──────────────────────
    // Conflicting signals: exclusive grant (suggests bypass) but large burst (≤192k ambiguity).
    // Expected: Mixer=Indeterminate·Unv. Verdict: Path undetermined.

    @Test
    fun rowG_exclusive_native_largeBurst_pre34_mixer() {
        val v = exclusive(
            framesPerBurst         = 960,   // 20 ms at 48k
            realizedRateHz         = 48_000,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.UNVERIFIED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must be 'Indeterminate' — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Indeterminate"),
        )
    }

    @Test
    fun rowG_exclusive_native_largeBurst_pre34_verdict() {
        val v = exclusive(
            framesPerBurst         = 960,
            realizedRateHz         = 48_000,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals("Path undetermined", v.verdictHeadline)
        assertEquals(Confidence.UNVERIFIED, v.verdictConfidence)
    }

    // ── Row H: EXCLUSIVE · non-native ≤192 kHz · small burst · pre-34 ─────────
    // Likely resampled despite exclusive (rate mismatch). Presence unwitnessed + resampling note.
    // Expected: Mixer=Presence unwitnessed·Unv. Verdict: Path undetermined (§11 — resampling flips the bucket).

    @Test
    fun rowH_exclusive_nonNative_smallBurst_pre34_mixer() {
        val v = exclusive(
            framesPerBurst         = 96,    // 2 ms at 48k
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        assertEquals(Confidence.UNVERIFIED, v.mixer.confidence)
        assertTrue(
            "Mixer claim must be 'Presence unwitnessed' — got '${v.mixer.claim}'",
            v.mixer.claim.startsWith("Presence unwitnessed"),
        )
        // §10 #12: the raw resampling rates are NOT in the row claim — the resampling sub-signal
        // is disclosed via the static Mixer ⓘ body and drives the verdict bucket (see verdict test).
    }

    @Test
    fun rowH_exclusive_nonNative_smallBurst_pre34_verdict() {
        val v = exclusive(
            framesPerBurst         = 96,
            realizedRateHz         = 44_100,
            apiLevel               = 30,
            deviceLowLatencyRateHz = 48_000,
        )
        // §11 ruling: a probable-resample signal with an unwitnessed mixer cannot honestly read
        // "no alteration" — the verdict is "Path undetermined" (the rate mismatch flips the bucket).
        assertEquals("Path undetermined", v.verdictHeadline)
        assertEquals(Confidence.UNVERIFIED, v.verdictConfidence)
    }

    // ── Invariant: "absence" is NEVER in any mixer claim (§10 ruling 4) ─────────

    @Test
    fun mixerClaim_neverContainsWordAbsence() {
        val cases = listOf(
            exclusive(framesPerBurst = 96,  realizedRateHz = 48_000, apiLevel = 30),
            exclusive(framesPerBurst = 960, realizedRateHz = 48_000, apiLevel = 30),
            exclusive(framesPerBurst = 96,  realizedRateHz = 44_100, apiLevel = 30, deviceLowLatencyRateHz = 48_000),
            exclusive(framesPerBurst = 96,  realizedRateHz = 48_000, frameworkConversion = 1, apiLevel = 34),
            exclusive(framesPerBurst = 96,  realizedRateHz = 48_000, frameworkConversion = 2, apiLevel = 34),
            exclusive(framesPerBurst = 7056, realizedRateHz = 352_800, apiLevel = 30),
            shared(framesPerBurst = 882, realizedRateHz = 44_100, apiLevel = 30, deviceLowLatencyRateHz = 48_000),
            shared(framesPerBurst = 882, realizedRateHz = 44_100, frameworkConversion = 2, apiLevel = 34),
        )
        for (v in cases) {
            assertFalse(
                "Mixer claim '${v.mixer.claim}' must NOT contain the word 'absence' (§10 ruling 4)",
                v.mixer.claim.lowercase().contains("absence"),
            )
        }
    }

    // ── Invariant: "bit-perfect" must not appear anywhere in verdict or claims ──

    @Test
    fun noClaim_containsBitPerfect() {
        // "bit-perfect" is reserved for the USB-iso Sacred Paths only (Native Petition Gate E).
        val cases = listOf(
            exclusive(framesPerBurst = 96,   realizedRateHz = 48_000, apiLevel = 30),
            exclusive(framesPerBurst = 7056, realizedRateHz = 352_800, apiLevel = 30),
            exclusive(framesPerBurst = 96,   realizedRateHz = 48_000, frameworkConversion = 1, apiLevel = 34),
        )
        for (v in cases) {
            val allText = listOf(
                v.sharing.claim, v.transport.claim, v.mixer.claim, v.verdictHeadline,
            ).joinToString(" ")
            assertFalse(
                "No claim or headline may contain 'bit-perfect' (reserved term) — got '$allText'",
                allText.lowercase().contains("bit-perfect"),
            )
        }
    }

    // ── Invariant: SHARED posture always produces "Altered by the system" OR uses mixer
    //    in path phrasing — never "No alteration indicated" unless >192k or fwConv=1 overrides ──

    @Test
    fun sharedPosture_normalRate_verdictIsAltered() {
        val v = shared(framesPerBurst = 882, realizedRateHz = 44_100, apiLevel = 30, deviceLowLatencyRateHz = 48_000)
        assertEquals("Altered by the system", v.verdictHeadline)
    }

    // ── Confidence enum ordinal: WITNESSED=0 (strongest), UNVERIFIED=3 (weakest) ──

    @Test
    fun confidence_ordinalOrder_witnessedStrongest() {
        assertTrue(Confidence.WITNESSED.ordinal < Confidence.INFERRED.ordinal)
        assertTrue(Confidence.INFERRED.ordinal < Confidence.PROBABLE.ordinal)
        assertTrue(Confidence.PROBABLE.ordinal < Confidence.UNVERIFIED.ordinal)
    }

    @Test
    fun confidence_cappedTo_neverStrengthens() {
        // cappedTo must never return a stronger tier than the ceiling.
        assertEquals(Confidence.UNVERIFIED, Confidence.WITNESSED.cappedTo(Confidence.UNVERIFIED))
        assertEquals(Confidence.PROBABLE,   Confidence.WITNESSED.cappedTo(Confidence.PROBABLE))
        assertEquals(Confidence.INFERRED,   Confidence.WITNESSED.cappedTo(Confidence.INFERRED))
        assertEquals(Confidence.WITNESSED,  Confidence.WITNESSED.cappedTo(Confidence.WITNESSED))
        // Weaker-than-ceiling: returns self unchanged.
        assertEquals(Confidence.UNVERIFIED, Confidence.UNVERIFIED.cappedTo(Confidence.WITNESSED))
        assertEquals(Confidence.PROBABLE,   Confidence.PROBABLE.cappedTo(Confidence.WITNESSED))
    }

    // ── Confidence tag user-facing labels match §11 locked copy ─────────────────
    // These are the display names used in the card (single-word caps).

    @Test
    fun confidence_names_matchLockedCopy() {
        // §11: WITNESSED / INFERRED / PROBABLE / UNVERIFIED (single-word caps).
        assertEquals("WITNESSED",  Confidence.WITNESSED.name)
        assertEquals("INFERRED",   Confidence.INFERRED.name)
        assertEquals("PROBABLE",   Confidence.PROBABLE.name)
        assertEquals("UNVERIFIED", Confidence.UNVERIFIED.name)
    }
}
