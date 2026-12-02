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

package com.voxmachinaaudio.player.ui.screens.enrichment

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [EnrichmentReviewCopy] — consistent match-outcome tier frame +
 * [EnrichmentReviewCopy.acoustIdMatchLine] (Regent directive, 2026-08-03,
 * INV-15). Plain JVM tests — no Robolectric, no Compose runtime needed for
 * string derivations.
 */
class EnrichmentReviewCopyTest {

    // -- tierCopy — one consistent match-strength axis across all four ---------
    // Every label reads "<X> match": no tier is described on a different axis
    // than the others (the correctness/completeness nuance lives in the cue).

    @Test
    fun `ATTESTED label is Strong match`() {
        assertEquals("Strong match", EnrichmentReviewCopy.tierCopy(EnrichmentVerdictTier.ATTESTED).label)
    }

    @Test
    fun `SURMISED label is Partial match`() {
        assertEquals("Partial match", EnrichmentReviewCopy.tierCopy(EnrichmentVerdictTier.SURMISED).label)
    }

    @Test
    fun `CONTESTED label is Conflicting match`() {
        assertEquals("Conflicting match", EnrichmentReviewCopy.tierCopy(EnrichmentVerdictTier.CONTESTED).label)
    }

    @Test
    fun `SILENT label is No match`() {
        assertEquals("No match", EnrichmentReviewCopy.tierCopy(EnrichmentVerdictTier.SILENT).label)
    }

    @Test
    fun `every tier label names the match-strength axis`() {
        EnrichmentVerdictTier.entries.forEach { tier ->
            assertEquals(
                "tier $tier label must end in 'match' (one consistent axis)",
                true,
                EnrichmentReviewCopy.tierCopy(tier).label.endsWith("match"),
            )
        }
    }

    // -- EXPLAINER_BODY echoes tierCopy verbatim, plus one basis line ----------

    @Test
    fun `EXPLAINER_BODY leads with the confidence basis line`() {
        assertEquals(
            "Confidence comes from AcoustID's acoustic-fingerprint match score.",
            EnrichmentReviewCopy.EXPLAINER_BODY.lines().first(),
        )
    }

    @Test
    fun `EXPLAINER_BODY mirrors all four tier labels`() {
        val body = EnrichmentReviewCopy.EXPLAINER_BODY
        assertEquals(true, body.contains("Strong match"))
        assertEquals(true, body.contains("Partial match"))
        assertEquals(true, body.contains("Conflicting match"))
        assertEquals(true, body.contains("No match"))
    }

    // -- acoustIdMatchLine — rounded percentage ---------------------------------

    @Test
    fun `acoustIdMatchLine formats score as a rounded percentage`() {
        assertEquals("AcoustID match: 92%", EnrichmentReviewCopy.acoustIdMatchLine(0.92))
        assertEquals("AcoustID match: 100%", EnrichmentReviewCopy.acoustIdMatchLine(1.0))
        assertEquals("AcoustID match: 0%", EnrichmentReviewCopy.acoustIdMatchLine(0.0))
    }

    // -- manifestBody — [Ergonomicus P1-b, Regent-approved] Veritas remediation
    // ("honest mode-aware confirm copy"). Campaign B (Rite of the Common Hand),
    // Gate 3. isOverwrite forks the second sentence between a genuine "will be
    // replaced" claim and a "left untouched" heads-up. -------------------------

    @Test
    fun `manifestBody isOverwrite=true keeps the pre-existing replace claim`() {
        val body = EnrichmentReviewCopy.manifestBody(fieldCount = 5, songCount = 3, conflictSongCount = 2, isOverwrite = true)
        assertEquals(
            "This updates 5 fields across 3 songs. " +
                "2 of them replace info your files already have — the rest fill in what was missing.",
            body,
        )
    }

    @Test
    fun `manifestBody isOverwrite=false with conflicts is a heads-up, never claims a replace`() {
        val body = EnrichmentReviewCopy.manifestBody(fieldCount = 5, songCount = 3, conflictSongCount = 2, isOverwrite = false)
        assertEquals(false, body.contains("replace"))
        assertEquals(true, body.contains("left as they are"))
        assertEquals(true, body.contains("nothing already in your tags is touched"))
    }

    @Test
    fun `manifestBody isOverwrite=false with zero conflicts renders no dangling conflict clause`() {
        val body = EnrichmentReviewCopy.manifestBody(fieldCount = 4, songCount = 2, conflictSongCount = 0, isOverwrite = false)
        assertEquals(
            "This fills in 4 fields across 2 songs — nothing already in your tags is touched.",
            body,
        )
    }

    @Test
    fun `manifestBody defaults to the safe isOverwrite=false framing when unspecified`() {
        assertEquals(
            EnrichmentReviewCopy.manifestBody(fieldCount = 1, songCount = 1, conflictSongCount = 0, isOverwrite = false),
            EnrichmentReviewCopy.manifestBody(fieldCount = 1, songCount = 1, conflictSongCount = 0),
        )
    }

    // -- manifestBody isWeakTier — Rite of the Faithful Concordance, Gate 2
    // (Ergonomicus, "tier-aware apply friction"). `memory/proposed/
    // campaign_rite_of_the_faithful_concordance.md` §4 G2. Appended AFTER the
    // existing isOverwrite fork, independent axis. ------------------------

    @Test
    fun `manifestBody isWeakTier=true appends the low-confidence caveat`() {
        val body = EnrichmentReviewCopy.manifestBody(fieldCount = 4, songCount = 2, conflictSongCount = 0, isWeakTier = true)
        assertEquals(true, body.contains(EnrichmentReviewCopy.WEAK_TIER_MANIFEST_CAVEAT))
        assertEquals(
            "This fills in 4 fields across 2 songs — nothing already in your tags is touched. " +
                EnrichmentReviewCopy.WEAK_TIER_MANIFEST_CAVEAT,
            body,
        )
    }

    @Test
    fun `manifestBody isWeakTier=false renders unchanged, no caveat text`() {
        val body = EnrichmentReviewCopy.manifestBody(fieldCount = 4, songCount = 2, conflictSongCount = 0, isWeakTier = false)
        assertEquals(false, body.contains(EnrichmentReviewCopy.WEAK_TIER_MANIFEST_CAVEAT))
        assertEquals(
            "This fills in 4 fields across 2 songs — nothing already in your tags is touched.",
            body,
        )
    }

    @Test
    fun `manifestBody isWeakTier defaults to false, unspecified call sites stay unworded`() {
        assertEquals(
            EnrichmentReviewCopy.manifestBody(fieldCount = 1, songCount = 1, conflictSongCount = 0, isWeakTier = false),
            EnrichmentReviewCopy.manifestBody(fieldCount = 1, songCount = 1, conflictSongCount = 0),
        )
    }

    @Test
    fun `manifestBody isWeakTier and isOverwrite are independent axes -- the caveat appends regardless of the overwrite fork`() {
        val overwriteWithCaveat = EnrichmentReviewCopy.manifestBody(
            fieldCount = 5, songCount = 3, conflictSongCount = 2, isOverwrite = true, isWeakTier = true,
        )
        assertEquals(true, overwriteWithCaveat.contains("replace info your files already have"))
        assertEquals(true, overwriteWithCaveat.contains(EnrichmentReviewCopy.WEAK_TIER_MANIFEST_CAVEAT))
    }

    @Test
    fun `manifestConflictListHeader forks the same way as manifestBody`() {
        assertEquals("Replaces existing info on:", EnrichmentReviewCopy.manifestConflictListHeader(isOverwrite = true))
        assertEquals(
            "Also differs from your tags (left untouched):",
            EnrichmentReviewCopy.manifestConflictListHeader(isOverwrite = false),
        )
    }

    // -- Rite of the Settled Ledger, Gate 4 (Forge World Juris [P1]) — the
    // ART disclosure must never claim a "replace" on an art-less track (the
    // dishonest-confirm-copy class this gate closes), and must keep the
    // genuine "replaces existing art" claim for the offered-swap case. -------

    @Test
    fun `ART_REPLACE_EXPLANATION genuinely claims a replace`() {
        assertEquals(true, EnrichmentReviewCopy.ART_REPLACE_EXPLANATION.contains("replaces"))
    }

    @Test
    fun `ART_ADD_EXPLANATION never claims a replace — nothing exists yet to replace`() {
        assertEquals(false, EnrichmentReviewCopy.ART_ADD_EXPLANATION.contains("replace"))
    }

    @Test
    fun `ART_ADD_EXPLANATION and ART_REPLACE_EXPLANATION are distinct strings`() {
        assertEquals(false, EnrichmentReviewCopy.ART_ADD_EXPLANATION == EnrichmentReviewCopy.ART_REPLACE_EXPLANATION)
    }

    // -- Fixup re-verify (Linguistica [P2]) — NEW_COVER_ART_QUEUE_ROW_LABEL,
    // the art-only-offered queue row cue, under the same drift-guard as its
    // ART_ADD/ART_REPLACE_EXPLANATION siblings above. The row cue only ever
    // ROUTES to detail (Ergonomicus) — ART itself stays opt-in — so it must
    // never itself claim the swap is already applied or forced. -------------

    @Test
    fun `NEW_COVER_ART_QUEUE_ROW_LABEL is non-empty`() {
        assertEquals(false, EnrichmentReviewCopy.NEW_COVER_ART_QUEUE_ROW_LABEL.isBlank())
    }

    @Test
    fun `NEW_COVER_ART_QUEUE_ROW_LABEL never claims the swap is already applied or forced`() {
        val label = EnrichmentReviewCopy.NEW_COVER_ART_QUEUE_ROW_LABEL.lowercase()
        assertEquals(false, label.contains("replaced"))
        assertEquals(false, label.contains("applied"))
    }
}
