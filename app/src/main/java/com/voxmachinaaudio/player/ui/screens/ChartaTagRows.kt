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

import com.voxmachinaaudio.player.data.db.ChartaProvenance

/**
 * The track Charta's tag groups, in the Charta's own order. [RELEASE] is the Charta's
 * unlabelled first block (the pressing rows); the Charta draws a section label for
 * [RECORDING] and [CREDITS] only, while the share-witness card names all three.
 */
internal enum class ChartaTagGroup(val title: String) {
    RELEASE("Release"),
    RECORDING("Recording"),
    CREDITS("Credits"),
}

/**
 * One declared tag of the track Charta: the screen draws it as `"$label: $value"`.
 * [value] is the declared text, unchanged (the Source Medium row carries its
 * "(declared)" qualifier here).
 */
internal data class ChartaTagRow(
    val group: ChartaTagGroup,
    val label: String,
    val value: String,
)

/** The [ChartaTagRow.label] of the barcode row, which the Charta draws as a glyph when the digits encode. */
internal const val CHARTA_BARCODE_LABEL = "Barcode"

/**
 * The track Charta's declared tags as one pure list, read by both the Charta
 * ([ChartaTagColumn]) and the share-witness card, which therefore show the same data.
 * Blank and absent tags are dropped; the order is the
 * Charta's own: Release (Source Medium, Edition, Cat. No., Label, Composer, Barcode),
 * Recording (Genre, ISRC, Style, Country, Released), Credits (Producer, Engineer, Mixer).
 *
 * The caller passes the carrier already id-guarded ([prunedChartaProvenance]); this
 * function reads nothing else. The album Charta (`AlbumChartaRows.kt`, a different type)
 * is not read here.
 */
internal fun chartaTagRows(prov: ChartaProvenance?): List<ChartaTagRow> {
    if (prov == null) return emptyList()
    return buildList {
        fun tag(group: ChartaTagGroup, label: String, value: String?, suffix: String = "") {
            if (!value.isNullOrBlank()) add(ChartaTagRow(group, label, value + suffix))
        }
        tag(ChartaTagGroup.RELEASE, "Source Medium", prov.albumMedia, " (declared)")
        tag(ChartaTagGroup.RELEASE, "Edition", prov.albumVersion)
        tag(ChartaTagGroup.RELEASE, "Cat. No.", prov.albumCatalogNumber)
        tag(ChartaTagGroup.RELEASE, "Label", prov.recordLabel)
        tag(ChartaTagGroup.RELEASE, "Composer", prov.composer)
        tag(ChartaTagGroup.RELEASE, CHARTA_BARCODE_LABEL, prov.albumBarcode)
        tag(ChartaTagGroup.RECORDING, "Genre", prov.genre)
        tag(ChartaTagGroup.RECORDING, "ISRC", prov.isrc)
        tag(ChartaTagGroup.RECORDING, "Style", prov.style)
        tag(ChartaTagGroup.RECORDING, "Country", prov.country)
        tag(ChartaTagGroup.RECORDING, "Released", prov.releaseDate)
        tag(ChartaTagGroup.CREDITS, "Producer", prov.producer)
        tag(ChartaTagGroup.CREDITS, "Engineer", prov.engineer)
        tag(ChartaTagGroup.CREDITS, "Mixer", prov.mixer)
    }
}
