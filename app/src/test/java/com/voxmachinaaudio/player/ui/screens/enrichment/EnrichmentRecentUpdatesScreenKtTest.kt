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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [parseAppliedFields] — Rite of the Attested Identity, Gate 7. `memory/
 * proposed/campaign_rite_of_the_attested_identity.md` §6 G7. Round-trips
 * against [com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson]'s
 * own [EnrichmentField.name.lowercase] key convention (D directive).
 */
class EnrichmentRecentUpdatesScreenKtTest {

    @Test
    fun `parses lowercase EnrichmentField keys back to the enum`() {
        val parsed = parseAppliedFields("""{"album_artist":"New Value","title":"Other"}""")
        assertEquals(setOf(EnrichmentField.ALBUM_ARTIST, EnrichmentField.TITLE), parsed)
    }

    @Test
    fun `null blank and unparseable json all resolve to empty (fail-open on unknown keys)`() {
        assertTrue(parseAppliedFields(null).isEmpty())
        assertTrue(parseAppliedFields("").isEmpty())
        assertTrue(parseAppliedFields("not json").isEmpty())
    }

    @Test
    fun `unrecognized keys are silently skipped, not thrown`() {
        val parsed = parseAppliedFields("""{"unknown_key":"x","artist":"Y"}""")
        assertEquals(setOf(EnrichmentField.ARTIST), parsed)
    }
}
