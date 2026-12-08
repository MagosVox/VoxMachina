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

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EnrichmentVerdictClassifier] — Rite of the Attested Identity, Gate 4
 * ("Matching & verdict engine"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G4, §7 INV-2, INV-6, §11
 * "G4 — pre-build design ruling" (2026-08-02) — the exact tier ladder and
 * fill/conflict rules under test here are that ruling, verbatim.
 */
class EnrichmentVerdictClassifierTest {

    private fun input(
        recordingMbid: String? = "recording-1",
        score: Double? = 0.9,
        releaseMbid: String? = "release-1",
        artLocator: String? = null,
        fields: List<FieldComparison> = emptyList(),
        candidateCount: Int = if (releaseMbid != null) 1 else 0,
    ) = ClassifierInput(
        recordingMbid = recordingMbid,
        score = score,
        releaseMbid = releaseMbid,
        artLocator = artLocator,
        fields = fields,
        candidateCount = candidateCount,
    )

    private fun titleComparison(existing: String?, fetched: String?) =
        FieldComparison(EnrichmentField.TITLE, existingFileValue = existing, fetchedValue = fetched)

    private fun yearComparison(existing: String?, fetched: String?) =
        FieldComparison(EnrichmentField.YEAR, existingFileValue = existing, fetchedValue = fetched)

    private fun isrcComparison(existing: String?, fetched: String?) =
        FieldComparison(EnrichmentField.ISRC, existingFileValue = existing, fetchedValue = fetched)

    private fun composerComparison(existing: String?, fetched: String?) =
        FieldComparison(EnrichmentField.COMPOSER, existingFileValue = existing, fetchedValue = fetched)

    // -- Tier ladder step 1: SILENT --------------------------------------------

    @Test
    fun `null recordingMbid forces SILENT regardless of everything else`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(recordingMbid = null, score = 0.99, releaseMbid = "release-1"),
        )
        assertEquals(EnrichmentVerdictTier.SILENT, verdict.tier)
    }

    @Test
    fun `null score forces SILENT regardless of everything else`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(recordingMbid = "recording-1", score = null, releaseMbid = "release-1"),
        )
        assertEquals(EnrichmentVerdictTier.SILENT, verdict.tier)
    }

    @Test
    fun `SILENT wins over a hard-key conflict — nothing was resolved to contest`() {
        // Defensive: a null recordingMbid/score row should never carry field
        // comparisons in practice, but the ladder's step 1 must still short-
        // circuit ahead of step 2 if it somehow does.
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                recordingMbid = null,
                score = null,
                fields = listOf(titleComparison(existing = "Mine", fetched = "Theirs")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.SILENT, verdict.tier)
    }

    // -- Tier ladder step 2: CONTESTED -----------------------------------------

    @Test
    fun `a hard-key conflict beats a high score — CONTESTED even at score 1_0 with a release`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 1.0,
                releaseMbid = "release-1",
                fields = listOf(titleComparison(existing = "Mine", fetched = "Theirs")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.CONTESTED, verdict.tier)
        assertEquals(listOf(EnrichmentField.TITLE), verdict.conflicts)
    }

    // Match confidence (the raw AcoustID score) is deliberately NOT carried on
    // the verdict — it is surfaced to the UI from EnrichmentCandidate.matchScore,
    // threaded straight off the pending row (INV-15). The
    // confidence-survives-CONTESTED guarantee is asserted there
    // (EnrichmentReviewViewModelPureTest), the layer that actually consumes it.

    @Test
    fun `a soft-field difference does NOT trigger CONTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.9,
                releaseMbid = "release-1",
                fields = listOf(yearComparison(existing = "1999", fetched = "2001")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
        assertTrue(verdict.conflicts.isEmpty())
    }

    // -- R7-A / INV-R1: candidateCount > 1 mechanized CONTESTED ----------------
    // memory/proposed/campaign_rite_of_the_attested_identity_review_remediation.md
    // §7 INV-R1(a)/(c) — the heresy-mechanization gate.

    @Test
    fun `THE LOGIS COUNTEREXAMPLE -- blank hard-key tags, 3 candidates, score 0_90 -- CONTESTED MULTIPLE_CANDIDATES, never batch-approvable`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.90,
                releaseMbid = "release-1",
                candidateCount = 3,
                // Blank file tags -- genuinely NO hard-key conflict possible.
                fields = listOf(titleComparison(existing = null, fetched = "Fetched Title")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.CONTESTED, verdict.tier)
        assertEquals(EnrichmentVerdictClassifier.ContestedReason.MULTIPLE_CANDIDATES, verdict.contestedReason)
        assertTrue("zero hard-key conflicts -- the multi-candidate escalation must fire independently", verdict.conflicts.isEmpty())
        assertEquals(3, verdict.candidateCount)
        // Never a batch-approvable tier: CONTESTED is the ONLY tier a
        // multi-candidate track may occupy, regardless of score/conflicts.
        assertTrue(verdict.tier != EnrichmentVerdictTier.ATTESTED && verdict.tier != EnrichmentVerdictTier.SURMISED)
    }

    @Test
    fun `candidateCount greater than 1 wins over a hard-key conflict too -- contestedReason is MULTIPLE_CANDIDATES, not HARD_KEY_CONFLICT`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.99,
                releaseMbid = "release-1",
                candidateCount = 2,
                fields = listOf(titleComparison(existing = "Mine", fetched = "Theirs")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.CONTESTED, verdict.tier)
        assertEquals(EnrichmentVerdictClassifier.ContestedReason.MULTIPLE_CANDIDATES, verdict.contestedReason)
    }

    @Test
    fun `exactly 1 candidate does NOT force CONTESTED -- a resolved single release is still eligible for ATTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(score = 0.9, releaseMbid = "release-1", candidateCount = 1),
        )
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
        assertEquals(null, verdict.contestedReason)
    }

    @Test
    fun `hard-key conflict still resolves to CONTESTED with HARD_KEY_CONFLICT when only 1 candidate survived`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 1.0,
                releaseMbid = "release-1",
                candidateCount = 1,
                fields = listOf(titleComparison(existing = "Mine", fetched = "Theirs")),
            ),
        )
        assertEquals(EnrichmentVerdictTier.CONTESTED, verdict.tier)
        assertEquals(EnrichmentVerdictClassifier.ContestedReason.HARD_KEY_CONFLICT, verdict.contestedReason)
    }

    @Test
    fun `SILENT still wins over a multi-candidate reading -- nothing was resolved to contest`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(recordingMbid = null, score = null, releaseMbid = "release-1", candidateCount = 5),
        )
        assertEquals(EnrichmentVerdictTier.SILENT, verdict.tier)
        assertEquals(null, verdict.contestedReason)
    }

    // -- Tier ladder step 3: ATTESTED -------------------------------------------

    @Test
    fun `score at or above threshold with a resolved release and no conflict is ATTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(score = EnrichmentVerdictClassifier.ATTESTED_SCORE_THRESHOLD, releaseMbid = "release-1"),
        )
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
    }

    @Test
    fun `boundary — exactly 0_85 is ATTESTED (inclusive threshold)`() {
        val verdict = EnrichmentVerdictClassifier.classify(input(score = 0.85, releaseMbid = "release-1"))
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
    }

    @Test
    fun `boundary — just below 0_85 is SURMISED, not ATTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(input(score = 0.8499999, releaseMbid = "release-1"))
        assertEquals(EnrichmentVerdictTier.SURMISED, verdict.tier)
    }

    // -- Tier ladder step 4: SURMISED ------------------------------------------

    @Test
    fun `score below threshold with a resolved release is SURMISED`() {
        val verdict = EnrichmentVerdictClassifier.classify(input(score = 0.5, releaseMbid = "release-1"))
        assertEquals(EnrichmentVerdictTier.SURMISED, verdict.tier)
    }

    @Test
    fun `score at or above threshold but no release resolved yet is SURMISED, not ATTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(input(score = 0.99, releaseMbid = null))
        assertEquals(EnrichmentVerdictTier.SURMISED, verdict.tier)
    }

    // -- classifyField — fill / conflict / keep-mine / no-op, hard vs soft -----

    @Test
    fun `hard-key field, existing blank, fetched present -- FILL`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "", fetched = "Fetched"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `hard-key field, existing null, fetched present -- FILL`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = null, fetched = "Fetched"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `soft field, existing blank, fetched present -- FILL (fill applies to any field)`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(yearComparison(existing = null, fetched = "1999"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `hard-key field, existing present, fetched differs -- CONFLICT`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "Mine", fetched = "Theirs"))
        assertEquals(FieldOutcome.CONFLICT, outcome)
    }

    @Test
    fun `soft field, existing present, fetched differs -- KEEP_MINE, not a conflict`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(yearComparison(existing = "1999", fetched = "2001"))
        assertEquals(FieldOutcome.KEEP_MINE, outcome)
    }

    // -- R7-A: NO_OP split into MATCH / NO_DATA (remediation doc §7 INV-R3) ----

    @Test
    fun `existing present, fetched equal -- MATCH, not NO_DATA (INV-R3)`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "Same", fetched = "Same"))
        assertEquals(FieldOutcome.MATCH, outcome)
    }

    @Test
    fun `existing present, fetched null -- NO_DATA`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "Mine", fetched = null))
        assertEquals(FieldOutcome.NO_DATA, outcome)
    }

    @Test
    fun `existing blank, fetched null -- NO_DATA (nothing to fill)`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = null, fetched = null))
        assertEquals(FieldOutcome.NO_DATA, outcome)
    }

    @Test
    fun `existing whitespace-only, fetched present -- FILL (existing-side blank-as-absent, Logis counterexample 3)`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "   ", fetched = "Real"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `existing null, fetched empty -- NO_DATA (fetched-side blank normalization, Logis counterexample 4)`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = null, fetched = ""))
        assertEquals(FieldOutcome.NO_DATA, outcome)
    }

    @Test
    fun `hard-key field, existing present, fetched whitespace-only -- NO_DATA, not CONFLICT`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "Mine", fetched = "   "))
        assertEquals(FieldOutcome.NO_DATA, outcome)
    }

    // -- Rite of the Fuller Witness, Gate 3: ISRC/COMPOSER soft posture ---------
    // campaign §6 G3 / §7 FW-INV-1 — same fill/conflict/KEEP_MINE posture as
    // YEAR/GENRE; a differing fetched value is never a wrong-match signal.

    @Test
    fun `ISRC is a soft field -- isHardKey false`() {
        assertEquals(false, EnrichmentField.ISRC.isHardKey)
    }

    @Test
    fun `COMPOSER is a soft field -- isHardKey false`() {
        assertEquals(false, EnrichmentField.COMPOSER.isHardKey)
    }

    @Test
    fun `ISRC, existing blank, fetched present -- FILL`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(isrcComparison(existing = null, fetched = "USRC17607839"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `ISRC, existing present, fetched differs -- KEEP_MINE, never CONTESTED`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(isrcComparison(existing = "USRC17607839", fetched = "GBUM71029604"))
        assertEquals(FieldOutcome.KEEP_MINE, outcome)
    }

    @Test
    fun `ISRC, existing equal fetched -- MATCH`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(isrcComparison(existing = "USRC17607839", fetched = "USRC17607839"))
        assertEquals(FieldOutcome.MATCH, outcome)
    }

    @Test
    fun `COMPOSER, existing blank, fetched present -- FILL`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(composerComparison(existing = null, fetched = "Kevin Shields"))
        assertEquals(FieldOutcome.FILL, outcome)
    }

    @Test
    fun `COMPOSER, existing present, fetched differs -- KEEP_MINE, never CONTESTED`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(composerComparison(existing = "Kevin Shields", fetched = "Bilinda Butcher"))
        assertEquals(FieldOutcome.KEEP_MINE, outcome)
    }

    @Test
    fun `a differing ISRC or COMPOSER never escalates a verdict to CONTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.9,
                releaseMbid = "release-1",
                fields = listOf(
                    isrcComparison(existing = "USRC17607839", fetched = "GBUM71029604"),
                    composerComparison(existing = "Kevin Shields", fetched = "Bilinda Butcher"),
                ),
            ),
        )
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
        assertTrue(verdict.conflicts.isEmpty())
    }

    @Test
    fun `classify populates matches alongside fills and conflicts (INV-R3)`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.9,
                releaseMbid = "release-1",
                fields = listOf(
                    titleComparison(existing = "Same Title", fetched = "Same Title"),
                    FieldComparison(EnrichmentField.ARTIST, existingFileValue = "Mine", fetchedValue = null),
                ),
            ),
        )
        assertEquals(listOf(EnrichmentField.TITLE), verdict.matches)
        assertTrue(verdict.fills.isEmpty())
        assertTrue(verdict.conflicts.isEmpty())
    }

    @Test
    fun `classify populates fills and conflicts from the field comparisons`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(
                score = 0.9,
                releaseMbid = "release-1",
                fields = listOf(
                    titleComparison(existing = null, fetched = "Fetched Title"),
                    FieldComparison(EnrichmentField.ARTIST, existingFileValue = "Mine", fetchedValue = "Mine"),
                    yearComparison(existing = "1999", fetched = "2001"),
                ),
            ),
        )
        assertEquals(listOf(EnrichmentField.TITLE), verdict.fills)
        assertTrue(verdict.conflicts.isEmpty())
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
    }

    // -- aggregateAlbumTier -- crux-bucketing, most-attention-needing wins -----

    @Test
    fun `empty member list aggregates to SILENT`() {
        assertEquals(EnrichmentVerdictTier.SILENT, EnrichmentVerdictClassifier.aggregateAlbumTier(emptyList()))
    }

    @Test
    fun `a single CONTESTED member pulls the whole album to CONTESTED`() {
        val tiers = listOf(EnrichmentVerdictTier.ATTESTED, EnrichmentVerdictTier.CONTESTED, EnrichmentVerdictTier.SILENT)
        assertEquals(EnrichmentVerdictTier.CONTESTED, EnrichmentVerdictClassifier.aggregateAlbumTier(tiers))
    }

    @Test
    fun `SURMISED beats ATTESTED and SILENT when no CONTESTED member exists`() {
        val tiers = listOf(EnrichmentVerdictTier.ATTESTED, EnrichmentVerdictTier.SURMISED, EnrichmentVerdictTier.SILENT)
        assertEquals(EnrichmentVerdictTier.SURMISED, EnrichmentVerdictClassifier.aggregateAlbumTier(tiers))
    }

    @Test
    fun `ATTESTED beats SILENT when no CONTESTED or SURMISED member exists`() {
        val tiers = listOf(EnrichmentVerdictTier.ATTESTED, EnrichmentVerdictTier.SILENT)
        assertEquals(EnrichmentVerdictTier.ATTESTED, EnrichmentVerdictClassifier.aggregateAlbumTier(tiers))
    }

    @Test
    fun `all-SILENT members aggregate to SILENT`() {
        val tiers = listOf(EnrichmentVerdictTier.SILENT, EnrichmentVerdictTier.SILENT)
        assertEquals(EnrichmentVerdictTier.SILENT, EnrichmentVerdictClassifier.aggregateAlbumTier(tiers))
    }

    // -- Common Measure: classifyField agrees under the shared tag fold ---------

    @Test
    fun `hard key differing only by case, edge spaces or accent is MATCH`() {
        for ((mine, theirs) in listOf(
            "the beatles" to "The Beatles",
            "  Mine " to "Mine",
            "Beyonc\u00E9" to "Beyonce",
        )) {
            assertEquals(
                "'$mine' vs '$theirs'",
                FieldOutcome.MATCH,
                EnrichmentVerdictClassifier.classifyField(titleComparison(existing = mine, fetched = theirs)),
            )
        }
    }

    @Test
    fun `soft field GENRE differing only by case or accent is MATCH`() {
        fun genre(a: String, b: String) = EnrichmentVerdictClassifier.classifyField(
            FieldComparison(EnrichmentField.GENRE, existingFileValue = a, fetchedValue = b),
        )
        assertEquals(FieldOutcome.MATCH, genre("rock", "Rock"))
        assertEquals(FieldOutcome.MATCH, genre("Cr\u00E8me", "Creme"))
    }

    @Test
    fun `an apostrophe-glyph-only difference is a real difference, CONFLICT on a hard key and KEEP_MINE on a soft field`() {
        assertEquals(
            FieldOutcome.CONFLICT,
            EnrichmentVerdictClassifier.classifyField(titleComparison(existing = "Don\u2019t Stop", fetched = "Don't Stop")),
        )
        assertEquals(
            FieldOutcome.KEEP_MINE,
            EnrichmentVerdictClassifier.classifyField(
                FieldComparison(EnrichmentField.GENRE, existingFileValue = "Rock\u2019n\u2019Roll", fetchedValue = "Rock'n'Roll"),
            ),
        )
    }

    @Test
    fun `a real difference stays CONFLICT on a hard key and KEEP_MINE on a soft field`() {
        assertEquals(FieldOutcome.CONFLICT, EnrichmentVerdictClassifier.classifyField(titleComparison("Mine", "Theirs")))
        assertEquals(
            FieldOutcome.KEEP_MINE,
            EnrichmentVerdictClassifier.classifyField(
                FieldComparison(EnrichmentField.GENRE, existingFileValue = "Rock", fetchedValue = "Jazz"),
            ),
        )
    }

    @Test
    fun `ART stays raw -- a case-only locator difference is KEEP_MINE, never MATCH`() {
        val outcome = EnrichmentVerdictClassifier.classifyField(
            FieldComparison(EnrichmentField.ART, existingFileValue = "/a/Cover.jpg", fetchedValue = "/a/cover.jpg"),
        )
        assertEquals(FieldOutcome.KEEP_MINE, outcome)
        assertEquals(
            FieldOutcome.MATCH,
            EnrichmentVerdictClassifier.classifyField(
                FieldComparison(EnrichmentField.ART, existingFileValue = "/a/cover.jpg", fetchedValue = "/a/cover.jpg"),
            ),
        )
    }

    @Test
    fun `a case-only title difference is ATTESTED, not CONTESTED`() {
        val verdict = EnrichmentVerdictClassifier.classify(
            input(fields = listOf(titleComparison(existing = "don't stop", fetched = "Don't Stop"))),
        )
        assertEquals(EnrichmentVerdictTier.ATTESTED, verdict.tier)
        assertTrue(verdict.conflicts.isEmpty())
        assertEquals(listOf(EnrichmentField.TITLE), verdict.matches)
    }
}
