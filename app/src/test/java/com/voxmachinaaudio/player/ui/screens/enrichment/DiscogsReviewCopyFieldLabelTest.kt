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
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [DiscogsReviewCopy.fieldLabel] — Rite of the Full Concordance, Gate 3
 * (`memory/proposed/campaign_rite_of_the_full_concordance.md` §6 G3,
 * "Scrutator forward-flags" item (a)). The eight Full Concordance fields
 * (RELEASE_DATE/STYLE/COUNTRY/BARCODE/MEDIA/PRODUCER/ENGINEER/MIXER) fall
 * through to [EnrichmentReviewCopy.fieldLabel]'s own explicit cases rather
 * than the raw `field.name.lowercase().replaceFirstChar(titlecase)` fallback
 * this file used to have — the load-bearing regression this suite guards is
 * the ugly literal underscore ("Release_date") that fallback would have
 * rendered.
 */
class DiscogsReviewCopyFieldLabelTest {

    @Test
    fun `the six original explicit cases are unchanged`() {
        assertEquals("Album", DiscogsReviewCopy.fieldLabel(EnrichmentField.ALBUM))
        assertEquals("Album Artist", DiscogsReviewCopy.fieldLabel(EnrichmentField.ALBUM_ARTIST))
        assertEquals("Year", DiscogsReviewCopy.fieldLabel(EnrichmentField.YEAR))
        assertEquals("Label", DiscogsReviewCopy.fieldLabel(EnrichmentField.LABEL))
        assertEquals("Catalog Number", DiscogsReviewCopy.fieldLabel(EnrichmentField.CATALOG_NUMBER))
        assertEquals("Genre", DiscogsReviewCopy.fieldLabel(EnrichmentField.GENRE))
    }

    @Test
    fun `every Full Concordance field delegates to EnrichmentReviewCopy's own human-legible label, never a raw underscore fallback`() {
        assertEquals("Release Date", DiscogsReviewCopy.fieldLabel(EnrichmentField.RELEASE_DATE))
        assertEquals("Style", DiscogsReviewCopy.fieldLabel(EnrichmentField.STYLE))
        assertEquals("Country", DiscogsReviewCopy.fieldLabel(EnrichmentField.COUNTRY))
        assertEquals("Barcode", DiscogsReviewCopy.fieldLabel(EnrichmentField.BARCODE))
        assertEquals("Media", DiscogsReviewCopy.fieldLabel(EnrichmentField.MEDIA))
        assertEquals("Producer", DiscogsReviewCopy.fieldLabel(EnrichmentField.PRODUCER))
        assertEquals("Engineer", DiscogsReviewCopy.fieldLabel(EnrichmentField.ENGINEER))
        assertEquals("Mixer", DiscogsReviewCopy.fieldLabel(EnrichmentField.MIXER))
    }

    @Test
    fun `no EnrichmentField label ever contains a raw underscore -- the regression this suite exists to prevent`() {
        for (field in EnrichmentField.entries) {
            val label = DiscogsReviewCopy.fieldLabel(field)
            assertFalse("$field rendered as \"$label\", which still contains a raw underscore", label.contains("_"))
        }
    }

    @Test
    fun `TITLE ARTIST TRACK DISC ART ISRC COMPOSER also delegate correctly via the shared hub`() {
        assertEquals("Title", DiscogsReviewCopy.fieldLabel(EnrichmentField.TITLE))
        assertEquals("Artist", DiscogsReviewCopy.fieldLabel(EnrichmentField.ARTIST))
        assertEquals("Track", DiscogsReviewCopy.fieldLabel(EnrichmentField.TRACK))
        assertEquals("Disc", DiscogsReviewCopy.fieldLabel(EnrichmentField.DISC))
        assertEquals("Cover Art", DiscogsReviewCopy.fieldLabel(EnrichmentField.ART))
        assertEquals("ISRC", DiscogsReviewCopy.fieldLabel(EnrichmentField.ISRC))
        assertEquals("Composer", DiscogsReviewCopy.fieldLabel(EnrichmentField.COMPOSER))
    }
}
