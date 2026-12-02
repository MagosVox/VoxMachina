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

import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [DiscogsReviewCopy.confidenceLabel]/`confidenceColor`/`confidenceTierChipLabel`
 * — the `NO_MATCH` surfacing bucket, Rite of the Faithful Concordance, Gate 2
 * (FC-4/FC-6). `memory/proposed/campaign_rite_of_the_faithful_concordance.md`
 * §4 G2, §5 FC-4/FC-6.
 */
class DiscogsReviewCopyNoMatchTest {

    @Test
    fun `confidenceLabel with hasCandidates=false reads NO_MATCH_LABEL, never a fabricated Weak match`() {
        assertEquals(
            DiscogsReviewCopy.NO_MATCH_LABEL,
            DiscogsReviewCopy.confidenceLabel(relevance = 0.0, isExactMatch = false, hasCandidates = false),
        )
    }

    @Test
    fun `confidenceLabel hasCandidates defaults to true -- every pre-G2 call site unchanged`() {
        assertEquals(DiscogsReviewCopy.EXACT_MATCH_LABEL, DiscogsReviewCopy.confidenceLabel(relevance = 0.99, isExactMatch = true))
        assertEquals(DiscogsReviewCopy.POSSIBLE_MATCH_LABEL, DiscogsReviewCopy.confidenceLabel(relevance = 0.7, isExactMatch = false))
        assertEquals(DiscogsReviewCopy.WEAK_MATCH_LABEL, DiscogsReviewCopy.confidenceLabel(relevance = 0.1, isExactMatch = false))
    }

    @Test
    fun `confidenceColor with hasCandidates=false reads the NoMatch color, distinct from the three real-candidate colors`() {
        val noMatchColor = DiscogsReviewCopy.confidenceColor(relevance = 0.0, isExactMatch = false, hasCandidates = false)
        val exactColor = DiscogsReviewCopy.confidenceColor(relevance = 0.99, isExactMatch = true)
        val possibleColor = DiscogsReviewCopy.confidenceColor(relevance = 0.7, isExactMatch = false)
        val weakColor = DiscogsReviewCopy.confidenceColor(relevance = 0.1, isExactMatch = false)

        assertEquals(com.voxmachinaaudio.player.ui.theme.TierNoMatch, noMatchColor)
        org.junit.Assert.assertNotEquals(noMatchColor, exactColor)
        org.junit.Assert.assertNotEquals(noMatchColor, possibleColor)
        org.junit.Assert.assertNotEquals(noMatchColor, weakColor)
    }

    @Test
    fun `confidenceTierChipLabel(NO_MATCH) reuses NO_MATCH_LABEL verbatim, same as the per-row pill`() {
        assertEquals(DiscogsReviewCopy.NO_MATCH_LABEL, DiscogsReviewCopy.confidenceTierChipLabel(DiscogsConfidenceTier.NO_MATCH))
    }

    @Test
    fun `confidenceTierChipLabel null is still All, unaffected by the NO_MATCH addition`() {
        assertEquals("All", DiscogsReviewCopy.confidenceTierChipLabel(null))
    }

    @Test
    fun `confidenceLabel and confidenceTierChipLabel agree on the SAME NO_MATCH wording -- chip and pill never diverge`() {
        val pillLabel = DiscogsReviewCopy.confidenceLabel(relevance = 0.0, isExactMatch = false, hasCandidates = false)
        val chipLabel = DiscogsReviewCopy.confidenceTierChipLabel(DiscogsConfidenceTier.NO_MATCH)
        assertEquals(pillLabel, chipLabel)
    }

    // =========================================================================
    // rowCueLine — [P1, Ergonomicus] G2 gate-close remediation. A genuine
    // NO_MATCH row (hasCandidates = false) must never read "Already
    // complete" — that copy claims "checked, found fine," the opposite of
    // "checked, found nothing." `memory/proposed/
    // campaign_rite_of_the_faithful_concordance.md` §4 G2.
    // =========================================================================

    @Test
    fun `rowCueLine with hasCandidates=false and nothing fillable or conflicted returns null -- the pill stands alone`() {
        assertEquals(null, DiscogsReviewCopy.rowCueLine(fillCount = 0, conflictCount = 0, hasCandidates = false))
    }

    @Test
    fun `rowCueLine with hasCandidates=true and nothing fillable or conflicted still returns Already complete`() {
        assertEquals(
            DiscogsReviewCopy.NOTHING_TO_FILL_LABEL,
            DiscogsReviewCopy.rowCueLine(fillCount = 0, conflictCount = 0, hasCandidates = true),
        )
    }

    @Test
    fun `rowCueLine hasCandidates defaults to true -- every pre-G2 call site unchanged`() {
        assertEquals(DiscogsReviewCopy.NOTHING_TO_FILL_LABEL, DiscogsReviewCopy.rowCueLine(fillCount = 0, conflictCount = 0))
    }

    @Test
    fun `rowCueLine with fillable or conflicted fields is unaffected by hasCandidates, false included`() {
        assertEquals("2 fields to fill", DiscogsReviewCopy.rowCueLine(fillCount = 2, conflictCount = 0, hasCandidates = false))
        assertEquals("1 conflict", DiscogsReviewCopy.rowCueLine(fillCount = 0, conflictCount = 1, hasCandidates = false))
    }
}
