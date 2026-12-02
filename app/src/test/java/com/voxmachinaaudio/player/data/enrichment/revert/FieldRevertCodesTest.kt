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

package com.voxmachinaaudio.player.data.enrichment.revert

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FieldRevertCodes] — Rite of the Fuller Witness, Gate 3 (§5 collision
 * coordination, FW-INV-4). `memory/proposed/campaign_rite_of_the_fuller_witness.md`
 * §6 G3, §14 rule #4 (adopted by name from Rite of the Full Concordance's own
 * coordination artifact): "a REQUIRED gate-close attestation... confirmed
 * `FieldRevertCodes` integers against the live file."
 */
class FieldRevertCodesTest {

    @Test
    fun `ISRC maps to code 12 -- the agreed native kFieldIsrc value`() {
        assertEquals(12, FieldRevertCodes.codeOf(EnrichmentField.ISRC))
    }

    @Test
    fun `COMPOSER maps to code 13 -- the agreed native kFieldComposer value`() {
        assertEquals(13, FieldRevertCodes.codeOf(EnrichmentField.COMPOSER))
    }

    @Test
    fun `GENRE keeps its pre-existing code 10 -- no code churn from wiring a second producer`() {
        assertEquals(10, FieldRevertCodes.codeOf(EnrichmentField.GENRE))
    }

    /**
     * §5/§14 rule #4's own rationale, verbatim: "two enum entries mapping to
     * the same Int in `codeOf()` compiles clean in Kotlin (no backstop like
     * the C++ switch) -> silent wrong-key write." This test IS that backstop
     * — every [EnrichmentField] must map to a UNIQUE Int, and code 11
     * (retired `kFieldStyle`) must never be reachable.
     */
    @Test
    fun `every EnrichmentField maps to a unique code, and retired code 11 is never assigned`() {
        val codes = EnrichmentField.entries.map { FieldRevertCodes.codeOf(it) }
        assertEquals(
            "codeOf() must never map two EnrichmentField entries to the same Int",
            codes.size,
            codes.toSet().size,
        )
        assertTrue(
            "code 11 (retired kFieldStyle) must never be assigned to any EnrichmentField",
            11 !in codes,
        )
    }

    @Test
    fun `codesOf builds the IntArray for a selection set, including ISRC and COMPOSER`() {
        val selection = setOf(EnrichmentField.ISRC, EnrichmentField.COMPOSER)
        val codes = FieldRevertCodes.codesOf(selection)
        assertEquals(setOf(12, 13), codes.toSet())
    }

    // =========================================================================
    // Rite of the Full Concordance, Gate 2/3 (`memory/proposed/
    // campaign_rite_of_the_full_concordance.md` §15 ratified write-set, §14
    // rule #4 "confirmed FieldRevertCodes integers against the live file") —
    // explicit pins for codes 14-21, the eight fresh fields this campaign
    // added on top of the pre-existing ISRC=12/COMPOSER=13.
    // =========================================================================

    @Test
    fun `RELEASE_DATE maps to code 14 -- the ratified kFieldReleaseDate value`() {
        assertEquals(14, FieldRevertCodes.codeOf(EnrichmentField.RELEASE_DATE))
    }

    @Test
    fun `STYLE maps to code 15 -- NEVER the retired code 11`() {
        assertEquals(15, FieldRevertCodes.codeOf(EnrichmentField.STYLE))
    }

    @Test
    fun `COUNTRY maps to code 16`() {
        assertEquals(16, FieldRevertCodes.codeOf(EnrichmentField.COUNTRY))
    }

    @Test
    fun `BARCODE maps to code 17`() {
        assertEquals(17, FieldRevertCodes.codeOf(EnrichmentField.BARCODE))
    }

    @Test
    fun `MEDIA maps to code 18`() {
        assertEquals(18, FieldRevertCodes.codeOf(EnrichmentField.MEDIA))
    }

    @Test
    fun `PRODUCER maps to code 19`() {
        assertEquals(19, FieldRevertCodes.codeOf(EnrichmentField.PRODUCER))
    }

    @Test
    fun `ENGINEER maps to code 20`() {
        assertEquals(20, FieldRevertCodes.codeOf(EnrichmentField.ENGINEER))
    }

    @Test
    fun `MIXER maps to code 21`() {
        assertEquals(21, FieldRevertCodes.codeOf(EnrichmentField.MIXER))
    }

    @Test
    fun `codesOf builds the IntArray for the full Full Concordance selection set, codes 14 through 21`() {
        val selection = setOf(
            EnrichmentField.RELEASE_DATE,
            EnrichmentField.STYLE,
            EnrichmentField.COUNTRY,
            EnrichmentField.BARCODE,
            EnrichmentField.MEDIA,
            EnrichmentField.PRODUCER,
            EnrichmentField.ENGINEER,
            EnrichmentField.MIXER,
        )
        val codes = FieldRevertCodes.codesOf(selection)
        assertEquals(setOf(14, 15, 16, 17, 18, 19, 20, 21), codes.toSet())
    }
}
