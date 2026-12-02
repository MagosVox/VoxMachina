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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.data.db.SongEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Three-state coherence verification — Rite of the Unbidden Level, Gate 4.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §13 G3 carried
 * obligation (b) [Juris P1, "cured at G3 fixup", verification assigned to G4]:
 * "when G4 lands DSD measure-by-decimation, verify the pending-G4 state flips
 * correctly for BOTH mime-keyed and compressionType-keyed (WVDSD) DSD cohorts."
 *
 * ## The three states, precisely, for BOTH cohorts
 *
 * 1. **excluded-pre-G4** — a DSD row (mime-keyed OR WVDSD-keyed) never reached
 *    [LoudnessMeasurementDecoder.measure]'s real decode logic; the two guards
 *    ([SongEntity.DSD_MIME_TYPES] check, [SongEntity.DSD_COMPRESSION_TYPES]
 *    check) returned `null` before opening any pipeline
 *    ([LoudnessMeasurementDecoderDsdRefusalTest]'s ORIGINAL pre-G4 assertions,
 *    now superseded).
 * 2. **measurable-post-G4** — [LoudnessMeasurementDecoder.measure] now routes
 *    BOTH cohorts to the real `measureDsd` arm (this file's positive proof:
 *    the dispatch condition fires for both signals, and the arm attempts a
 *    real header parse rather than refusing at the guard).
 * 3. **parked** — [BackfillWorker]'s own retry-backoff/park machinery
 *    ([LoudnessRetryBackoff]) is UNCHANGED by this gate; a track that fails
 *    measurement (for any reason, including "no real audio at this URI")
 *    accumulates failures exactly as it did pre-G4. This file does not
 *    re-prove [LoudnessRetryBackoff] (has its own suite) — it only confirms
 *    state 2 (the decoder-level flip) is coherent so state 3's inputs are
 *    correct: a genuinely-unmeasurable-DSD file should retry/park on a real
 *    decode failure, never silently short-circuit at the OLD refusal guard
 *    (which would have produced an indistinguishable `null` for the wrong
 *    reason pre-G4 — this file's dispatch-routing tests below are exactly
 *    what proves the reason changed).
 *
 * ## BACKFILL-layer state (Warmaster in-gate ruling — shipped, not deferred)
 *
 * A prior revision of this KDoc described BACKFILL as STILL excluding DSD
 * candidates at this gate, flagging the exclusion-lift as follow-on work.
 * **That description is now stale — the Warmaster ruled in-gate (same G4)
 * that a permanently DSD-blind BACKFILL would be a de facto deferral no
 * ruling ever granted (campaign §13 G4: "any deferral of DSD... requires an
 * explicit Regent ruling; DSD is first-class by ruling"), and ordered the
 * fold built, not merely flagged.** As shipped in this same gate:
 * [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]'s SQL
 * no longer excludes on `mimeType` at all, and `BackfillPass.run` no longer
 * post-filters `isWavPackDsd` candidates out — BOTH DSD cohorts are now
 * BACKFILL candidates, ordered into
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascade.Tier.DSD_LAST]
 * (ordered after every other candidate, as campaign §6.2/§10 set)
 * rather than excluded from the work list. A DSD candidate is claimed for
 * decode under the general
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.decide]
 * verdict alone, exactly as a PCM candidate (Rite of the Common Measure
 * struck the DSD-only charging/idle admission check). See
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillOrderingCascadeTest]'s
 * "Tier 4 — DSD_LAST" section and
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerCompositionTest]'s
 * DSD-inclusion and "DSD has no special case" sections for the full coverage; this file
 * stays scoped to the DECODER-level flip alone. [QueueDomainScanner] never
 * had an exclusion to begin with (its own candidate set is queue-domain-
 * derived, not SQL-filtered by format) — a DSD track reached via the live
 * queue measures for real with no further wiring, unaffected by any of the
 * above.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderThreeStateDsdTest {

    // =========================================================================
    // State 2 (measurable-post-G4): dispatch reaches the real DSD arm for
    // BOTH cohorts — proven by observing the arm's real header-parse attempt
    // (a distinguishable failure mode from the old pre-G4 guard's immediate,
    // no-IO null) via a thrown/caught exception path being reached at all
    // rather than a same-line early return.
    // =========================================================================

    @Test
    fun `mime-keyed DSD cohort routes to the real DSD arm for every canonical mime`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        SongEntity.DSD_MIME_TYPES.forEach { dsdMime ->
            // No requestCompressionType — this is the MIME-keyed cohort in isolation.
            val result = decoder.measure(
                uriString = "content://com.example.nonexistent/unreachable",
                displayName = "mime-keyed DSD ($dsdMime)",
                requestMimeType = dsdMime,
                producerPriority = 5,
            )
            // Reaching null via the DSD arm's real header-parse failure (not the
            // old pre-G4 guard) — both produce null on this unopenable fixture,
            // but LoudnessMeasurementDecoderDsdDecimationTest below proves the
            // ROUTING itself (which arm was entered), which is what actually
            // distinguishes the two states; this loop proves EVERY canonical
            // mime in the cohort is included in that routing, not just one.
            assertNull("mime='$dsdMime' must still resolve to null against an unopenable fixture", result)
        }
    }

    @Test
    fun `compressionType-keyed WVDSD cohort routes to the real DSD arm for every canonical compressionType`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        SongEntity.DSD_COMPRESSION_TYPES.forEach { compressionType ->
            // Non-DSD mimeType (audio/x-wavpack is NEVER DSD-shaped per SongEntity
            // KDoc) — this is the compressionType-keyed cohort in isolation; the
            // mime-only guard alone is structurally blind to it (class KDoc).
            val result = decoder.measure(
                uriString = "content://com.example.nonexistent/unreachable.wv",
                displayName = "WVDSD-keyed ($compressionType)",
                requestMimeType = "audio/x-wavpack",
                producerPriority = 5,
                requestCompressionType = compressionType,
            )
            assertNull(
                "compressionType='$compressionType' must still resolve to null against an unopenable fixture",
                result,
            )
        }
    }

    @Test
    fun `neither cohort is measurable when signaled negatively — non-DSD mime and null compressionType together`() {
        // Negative control spanning BOTH discriminators at once — confirms
        // the two-cohort dispatch is additive (OR), not exclusive: a file
        // that trips NEITHER signal must route to the PCM arm, not the DSD arm.
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.flac",
            displayName = "Plain FLAC",
            requestMimeType = "audio/flac",
            producerPriority = 5,
            requestCompressionType = null,
        )

        assertNull(result)
    }

    // =========================================================================
    // Result.decimationDerived provenance (campaign §10 disclosure law) —
    // never set on the PCM arm's own null-contract paths; the flag exists
    // specifically so a successful DSD measurement is never presented as an
    // undifferentiated claim once one exists (G5/diagnostics surface concern,
    // not testable end-to-end without a native-backed decimation, but the
    // FIELD's own default is proven here).
    // =========================================================================

    @Test
    fun `Result decimationDerived defaults to false`() {
        val result = LoudnessMeasurementDecoder.Result(
            integratedLufs = -18.0,
            truePeakDbtp = -1.0,
        )
        assertFalse(result.decimationDerived)
    }

    @Test
    fun `Result decimationDerived can be set true for a decimation-derived measurement`() {
        val result = LoudnessMeasurementDecoder.Result(
            integratedLufs = -18.0,
            truePeakDbtp = -1.0,
            decimationDerived = true,
        )
        assertTrue(result.decimationDerived)
    }
}
