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

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-G2 remediation (Ergonomicus P1, CH-INV-11) — [isIdentitySuspectSoftFill],
 * the predicate [EnrichmentVerdictDetailScreen][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen]'s
 * `FieldRow` reads to decide whether a field needs the "suppressed soft
 * fill" caption ([com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.IDENTITY_SUSPECT_FILL_EXPLANATION]).
 * `memory/proposed/campaign_rite_of_the_common_hand.md` §6 CH-INV-11. Plain
 * JVM test — no Robolectric/Compose runtime needed for a pure predicate.
 */
class EnrichmentVerdictDetailScreenIdentitySuspectFillTest {

    // GENRE (isHardKey = false) — the campaign doc's own motivating example
    // (genre/isrc/composer, `campaign_rite_of_the_common_hand.md` §6
    // CH-INV-11) of a soft field that CH-INV-11 defaults off on a
    // hard-key-conflicted candidate.
    private val conflictedVerdict = EnrichmentVerdict(
        tier = EnrichmentVerdictTier.CONTESTED,
        fills = listOf(EnrichmentField.GENRE, EnrichmentField.ART),
        conflicts = listOf(EnrichmentField.TITLE),
    )

    private val cleanVerdict = EnrichmentVerdict(
        tier = EnrichmentVerdictTier.ATTESTED,
        fills = listOf(EnrichmentField.GENRE),
        conflicts = emptyList(),
    )

    @Test
    fun `an actionable soft FILL field on a conflicted candidate IS identity-suspect`() {
        assertTrue(
            "GENRE is actionable (a FILL), not itself the conflicting field, " +
                "not ART — the exact 'suppressed soft fill' shape CH-INV-11 defaults off",
            isIdentitySuspectSoftFill(
                field = EnrichmentField.GENRE,
                actionable = true,
                isConflict = false,
                verdict = conflictedVerdict,
            ),
        )
    }

    @Test
    fun `predicate is field-agnostic beyond ART — a hard-key field independently classified FILL (blank existing value) is ALSO identity-suspect`() {
        // CH-INV-11's own production gate (EnrichmentReviewViewModel.defaultFieldAcceptState)
        // is NOT restricted to isHardKey=false fields — it defaults OFF any
        // field in `fills` when identitySuspect, hard-key or soft. ALBUM_ARTIST
        // (isHardKey=true) can still independently classify FILL when the
        // file's own value is blank (classifyField's blank-existing rule) —
        // this predicate must match that same scope, not silently narrow it
        // to only isHardKey=false fields.
        val verdictWithHardKeyFill = EnrichmentVerdict(
            tier = EnrichmentVerdictTier.CONTESTED,
            fills = listOf(EnrichmentField.ALBUM_ARTIST),
            conflicts = listOf(EnrichmentField.TITLE),
        )
        assertTrue(
            isIdentitySuspectSoftFill(
                field = EnrichmentField.ALBUM_ARTIST,
                actionable = true,
                isConflict = false,
                verdict = verdictWithHardKeyFill,
            ),
        )
    }

    @Test
    fun `the conflicting hard-key field itself is NOT identity-suspect-soft-fill — it has its own CONFLICT caption`() {
        assertFalse(
            isIdentitySuspectSoftFill(
                field = EnrichmentField.TITLE,
                actionable = true,
                isConflict = true,
                verdict = conflictedVerdict,
            ),
        )
    }

    @Test
    fun `ART is NEVER identity-suspect-soft-fill, even on a conflicted candidate — it has its own standing disclosure`() {
        assertFalse(
            isIdentitySuspectSoftFill(
                field = EnrichmentField.ART,
                actionable = true,
                isConflict = false,
                verdict = conflictedVerdict,
            ),
        )
    }

    @Test
    fun `a non-actionable field is never identity-suspect-soft-fill`() {
        assertFalse(
            isIdentitySuspectSoftFill(
                field = EnrichmentField.GENRE,
                actionable = false,
                isConflict = false,
                verdict = conflictedVerdict,
            ),
        )
    }

    @Test
    fun `a soft FILL field on a NON-conflicted (clean) candidate is never identity-suspect — a normally-declined field stays uncaptioned`() {
        assertFalse(
            isIdentitySuspectSoftFill(
                field = EnrichmentField.GENRE,
                actionable = true,
                isConflict = false,
                verdict = cleanVerdict,
            ),
        )
    }
}
