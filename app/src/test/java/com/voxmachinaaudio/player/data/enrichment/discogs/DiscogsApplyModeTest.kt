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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Campaign B (Rite of the Common Hand), Gate 3 — [DiscogsReviewCandidate.softConflictFields]/
 * [DiscogsReviewCandidate.hardKeyConflictFields]/[DiscogsReviewCandidate.bulkDispatchFields],
 * the CH-INV-10 BUILD SCOPE partition (`memory/proposed/
 * campaign_rite_of_the_common_hand.md` §6). Plain JVM tests — pure
 * predicates over already-built [DiscogsFieldComparison] lists, no
 * Robolectric/Compose runtime needed.
 *
 * Pins the campaign's own anti-footgun ruling verbatim: "do NOT implement the
 * split as a blanket 'exclude all conflictFields from bulk' — that wrongly
 * drops soft conflicts too, making Replace a button that does nothing beyond
 * Fill."
 */
class DiscogsApplyModeTest {

    private fun candidateWith(comparisons: List<DiscogsFieldComparison>) = DiscogsReviewCandidate(
        songId = 1L,
        songTitle = "Geogaddi",
        songArtist = "Boards Of Canada",
        discogsReleaseId = 100L,
        candidateTitle = "Boards Of Canada - Geogaddi",
        comparisons = comparisons,
        relevance = 0.9,
        isExactMatch = false,
        genres = "Electronic",
        styles = "",
        labels = "Warp Records",
        catalogNumber = "WARPCD177",
        country = null,
    )

    // ALBUM/ALBUM_ARTIST/TITLE/ARTIST are EnrichmentField.isHardKey = true;
    // GENRE/LABEL/CATALOG_NUMBER/YEAR (and every other Discogs field) are
    // soft (isHardKey = false) — see EnrichmentVerdictClassifier.kt's own
    // enum declarations, pinned indirectly through these fixtures.
    private val hardKeyConflict = DiscogsFieldComparison(EnrichmentField.ALBUM, "My Album", "Discogs Album")
    private val softConflict = DiscogsFieldComparison(EnrichmentField.GENRE, "Rock", "Electronic")
    private val plainFill = DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records")
    private val match = DiscogsFieldComparison(EnrichmentField.YEAR, "2002", "2002")

    // ── softConflictFields / hardKeyConflictFields — the partition itself ──

    @Test
    fun `softConflictFields excludes a hard-key conflict, includes a soft one`() {
        val candidate = candidateWith(listOf(hardKeyConflict, softConflict, plainFill, match))
        assertEquals(setOf(EnrichmentField.GENRE), candidate.softConflictFields)
    }

    @Test
    fun `hardKeyConflictFields is the exact complement — only the hard-key conflict`() {
        val candidate = candidateWith(listOf(hardKeyConflict, softConflict, plainFill, match))
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.hardKeyConflictFields)
    }

    @Test
    fun `soft and hard conflict sets partition conflictFields exactly, no overlap, no loss`() {
        val candidate = candidateWith(listOf(hardKeyConflict, softConflict, plainFill, match))
        assertEquals(
            "the union of the two subsets must equal the whole conflictFields set — no field lost",
            candidate.conflictFields,
            candidate.softConflictFields + candidate.hardKeyConflictFields,
        )
        assertTrue(
            "the two subsets must never overlap — a field is hard-key XOR soft, never both",
            (candidate.softConflictFields intersect candidate.hardKeyConflictFields).isEmpty(),
        )
    }

    @Test
    fun `a candidate with only a hard-key conflict has an EMPTY softConflictFields, not a fabricated soft entry`() {
        val candidate = candidateWith(listOf(hardKeyConflict, plainFill))
        assertTrue(candidate.softConflictFields.isEmpty())
        assertEquals(setOf(EnrichmentField.ALBUM), candidate.hardKeyConflictFields)
    }

    // ── bulkDispatchFields — the mode-aware dispatch set both the Screen's
    // preview/manifest AND the ViewModel's own performAccept fork must agree
    // with (KDoc on bulkDispatchFields). ──

    @Test
    fun `FILL_ONLY dispatches exactly fillableFields, never touches any conflict field`() {
        val candidate = candidateWith(listOf(hardKeyConflict, softConflict, plainFill, match))
        assertEquals(candidate.fillableFields, candidate.bulkDispatchFields(DiscogsApplyMode.FILL_ONLY))
        assertEquals(setOf(EnrichmentField.LABEL), candidate.bulkDispatchFields(DiscogsApplyMode.FILL_ONLY))
    }

    @Test
    fun `FILL_AND_REPLACE dispatches fillableFields plus the SOFT conflict, excludes the hard-key one`() {
        val candidate = candidateWith(listOf(hardKeyConflict, softConflict, plainFill, match))
        val dispatched = candidate.bulkDispatchFields(DiscogsApplyMode.FILL_AND_REPLACE)
        assertEquals(setOf(EnrichmentField.LABEL, EnrichmentField.GENRE), dispatched)
        assertTrue(
            "the hard-key conflict (ALBUM) must NEVER appear in a bulk dispatch set, any mode (CH-INV-10/INV-6)",
            EnrichmentField.ALBUM !in dispatched,
        )
    }

    @Test
    fun `anti-footgun - a soft-conflict-ONLY row (no independent fill) is a no-op under FILL_ONLY but genuinely dispatches under FILL_AND_REPLACE`() {
        // This is the exact case the campaign's own anti-footgun ruling
        // guards: if the partition were implemented as "exclude every
        // conflictFields member from bulk," this row would dispatch NOTHING
        // under either mode — Replace would be indistinguishable from Fill.
        val candidate = candidateWith(listOf(softConflict, match))
        assertTrue(
            "FILL_ONLY correctly does nothing here (no fillable field at all)",
            candidate.bulkDispatchFields(DiscogsApplyMode.FILL_ONLY).isEmpty(),
        )
        assertEquals(
            "FILL_AND_REPLACE must NOT be a no-op button beyond Fill for this row — the soft " +
                "conflict is the only thing worth Replacing here",
            setOf(EnrichmentField.GENRE),
            candidate.bulkDispatchFields(DiscogsApplyMode.FILL_AND_REPLACE),
        )
    }

    @Test
    fun `a hard-key-conflict-ONLY row (no fill, no soft conflict) never dispatches in bulk under either mode`() {
        val candidate = candidateWith(listOf(hardKeyConflict, match))
        assertTrue(candidate.bulkDispatchFields(DiscogsApplyMode.FILL_ONLY).isEmpty())
        assertTrue(
            "a purely hard-key-conflicted row stays per-file even under Replace — CH-INV-10/INV-6",
            candidate.bulkDispatchFields(DiscogsApplyMode.FILL_AND_REPLACE).isEmpty(),
        )
    }

    @Test
    fun `a clean row (no conflicts at all) behaves identically under both modes`() {
        val candidate = candidateWith(listOf(plainFill, match))
        assertEquals(
            candidate.bulkDispatchFields(DiscogsApplyMode.FILL_ONLY),
            candidate.bulkDispatchFields(DiscogsApplyMode.FILL_AND_REPLACE),
        )
    }
}
