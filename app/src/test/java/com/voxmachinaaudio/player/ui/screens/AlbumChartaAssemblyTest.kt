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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [assembleAlbumChartaProvenance] (Rite of the Album Charta — Gate A Veritas
 * fixup, Logis [P0]/[P1] + Scrutator [P1]).
 *
 * Extracted from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.albumChartaProvenance]
 * so the VM's six-field fan-out is testable in isolation. The primary risk this guards
 * against is a **field-swap**: [AlbumChartaProvenanceRow] and [AlbumChartaProvenance] both
 * carry six `String?` fields in the same conceptual order, which is exactly the shape a
 * copy-paste transposition slips through silently (every field individually type-checks; only
 * a value-level assertion per field catches a swap).
 *
 * Kept pure (no Compose, no Robolectric, no Android/DB dependency) — plain-JVM per the Lean
 * Window / co-location discipline [unanimousOrNull] already follows.
 */
class AlbumChartaAssemblyTest {

    /**
     * The field-swap guard: all six columns hold DISTINCT unanimous values across every row,
     * so if the assembly transposed any two fields, at least one assertion below would fail
     * against a neighboring field's value instead of its own.
     */
    @Test
    fun `each of the six DAO columns maps onto its own carrier field, not a neighbor's`() {
        val rows = listOf(
            AlbumChartaProvenanceRow(
                albumMbid = "MBID-VALUE",
                albumMedia = "MEDIA-VALUE",
                albumVersion = "VERSION-VALUE",
                albumCatalogNumber = "CATALOG-VALUE",
                recordLabel = "LABEL-VALUE",
                albumBarcode = "BARCODE-VALUE",
            ),
            AlbumChartaProvenanceRow(
                albumMbid = "MBID-VALUE",
                albumMedia = "MEDIA-VALUE",
                albumVersion = "VERSION-VALUE",
                albumCatalogNumber = "CATALOG-VALUE",
                recordLabel = "LABEL-VALUE",
                albumBarcode = "BARCODE-VALUE",
            ),
        )

        val result = assembleAlbumChartaProvenance(rows)

        assertEquals("MBID-VALUE", result.albumMbid)
        assertEquals("MEDIA-VALUE", result.albumMedia)
        assertEquals("VERSION-VALUE", result.albumVersion)
        assertEquals("CATALOG-VALUE", result.albumCatalogNumber)
        assertEquals("LABEL-VALUE", result.recordLabel)
        assertEquals("BARCODE-VALUE", result.albumBarcode)
    }

    /**
     * Rite of the Shown Ledger — Gate C-G1 field-swap guard, extended to the seven new
     * columns the same way the original six are proven above: every field holds a
     * DISTINCT unanimous value, so a transposition would fail against a neighbor's
     * assertion instead of its own.
     */
    @Test
    fun `each of the seven Shown Ledger columns maps onto its own carrier field, not a neighbor's`() {
        val rows = listOf(
            AlbumChartaProvenanceRow(
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                recordLabel = null,
                albumBarcode = null,
                genre = "GENRE-VALUE",
                style = "STYLE-VALUE",
                country = "COUNTRY-VALUE",
                producer = "PRODUCER-VALUE",
                engineer = "ENGINEER-VALUE",
                mixer = "MIXER-VALUE",
                releaseDate = "RELEASEDATE-VALUE",
            ),
            AlbumChartaProvenanceRow(
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                recordLabel = null,
                albumBarcode = null,
                genre = "GENRE-VALUE",
                style = "STYLE-VALUE",
                country = "COUNTRY-VALUE",
                producer = "PRODUCER-VALUE",
                engineer = "ENGINEER-VALUE",
                mixer = "MIXER-VALUE",
                releaseDate = "RELEASEDATE-VALUE",
            ),
        )

        val result = assembleAlbumChartaProvenance(rows)

        assertEquals("GENRE-VALUE", result.genre)
        assertEquals("STYLE-VALUE", result.style)
        assertEquals("COUNTRY-VALUE", result.country)
        assertEquals("PRODUCER-VALUE", result.producer)
        assertEquals("ENGINEER-VALUE", result.engineer)
        assertEquals("MIXER-VALUE", result.mixer)
        assertEquals("RELEASEDATE-VALUE", result.releaseDate)
    }

    /**
     * A conflict isolated to ONE field must null only that field — the other five fields'
     * unanimous values must survive untouched. Proves the six reductions are independent,
     * not coupled (e.g. a shared early-return that would null the whole carrier).
     */
    @Test
    fun `a per-field conflict nulls only that field, the other five remain unanimous`() {
        val rows = listOf(
            AlbumChartaProvenanceRow(
                albumMbid = "MBID-VALUE",
                albumMedia = "CD",
                albumVersion = "VERSION-VALUE",
                albumCatalogNumber = "CATALOG-VALUE",
                recordLabel = "LABEL-VALUE",
                albumBarcode = "BARCODE-VALUE",
            ),
            AlbumChartaProvenanceRow(
                albumMbid = "MBID-VALUE",
                albumMedia = "Vinyl", // conflicts with "CD" above
                albumVersion = "VERSION-VALUE",
                albumCatalogNumber = "CATALOG-VALUE",
                recordLabel = "LABEL-VALUE",
                albumBarcode = "BARCODE-VALUE",
            ),
        )

        val result = assembleAlbumChartaProvenance(rows)

        assertEquals("MBID-VALUE", result.albumMbid)
        assertNull("conflicting field must be the ONLY one nulled", result.albumMedia)
        assertEquals("VERSION-VALUE", result.albumVersion)
        assertEquals("CATALOG-VALUE", result.albumCatalogNumber)
        assertEquals("LABEL-VALUE", result.recordLabel)
        assertEquals("BARCODE-VALUE", result.albumBarcode)
    }

    /**
     * Lenient agreement through the full assembly: an untagged (blank) track for one field
     * does not veto that field's row when another track carries the tag.
     */
    @Test
    fun `partial tagging across tracks still yields a value via lenient agreement`() {
        val rows = listOf(
            AlbumChartaProvenanceRow(
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                recordLabel = null,
                albumBarcode = "012345678905",
            ),
            AlbumChartaProvenanceRow(
                albumMbid = "MBID-VALUE",
                albumMedia = "",
                albumVersion = "  ",
                albumCatalogNumber = null,
                recordLabel = null,
                albumBarcode = null,
            ),
        )

        val result = assembleAlbumChartaProvenance(rows)

        assertEquals("MBID-VALUE", result.albumMbid)
        assertNull(result.albumMedia)
        assertNull(result.albumVersion)
        assertNull(result.albumCatalogNumber)
        assertNull(result.recordLabel)
        assertEquals("012345678905", result.albumBarcode)
    }

    @Test
    fun `an empty row list yields a carrier with every field null`() {
        val result = assembleAlbumChartaProvenance(emptyList())

        assertNull(result.albumMbid)
        assertNull(result.albumMedia)
        assertNull(result.albumVersion)
        assertNull(result.albumCatalogNumber)
        assertNull(result.recordLabel)
        assertNull(result.albumBarcode)
        assertNull(result.genre)
        assertNull(result.style)
        assertNull(result.country)
        assertNull(result.producer)
        assertNull(result.engineer)
        assertNull(result.mixer)
        assertNull(result.releaseDate)
    }
}
