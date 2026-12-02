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

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.share.SHARE_CARD_DENSITY
import com.voxmachinaaudio.player.share.SHARE_CARD_FONT_SCALE
import com.voxmachinaaudio.player.share.SHARE_CARD_WIDTH_PX
import com.voxmachinaaudio.player.share.ShareFixtures
import com.voxmachinaaudio.player.share.ShareWitnessHost
import com.voxmachinaaudio.player.ui.components.TextTruncationProbe
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shared Witness, G1: the pure (group, label, value) track-Charta list (lock section 3 G1.5; Proof: "Charta
 * list: blanks dropped, group order").
 *
 * ADAPTER BLOCK (the ONLY place a production name appears; every test body calls [chartaRows] and nothing else).
 *
 *   chartaRows: the pure function over `ChartaProvenance?` returning the (group, label, value) list, wired to
 *     `chartaTagRows(prov)` in `ui/screens/ChartaTagRows.kt` (`ChartaTagRow(group: ChartaTagGroup, label, value)`, with
 *     `ChartaTagGroup.title` "Release" / "Recording" / "Credits"): `chartaTagRows(prov).map { ChartaRowSeam(it.group.title, it.label, it.value) }`.
 *
 * RULED (coordinator, 2026-11-26): the card follows the track Charta's own list (I1, one list); the mock was illustrative.
 * Pinned here: the Charta's labels, flat order and grouping, Composer under Release included: Release = Source Medium,
 * Edition, Cat. No., Label, Composer, Barcode; Recording = Genre, ISRC, Style, Country, Released; Credits = Producer, Engineer,
 * Mixer (hand-transcribed from base `ChartaTagColumn`, whose flat order is also pinned by `ChartaTagColumnRowTextParityTest`).
 *
 * cardRows: the (group, label, value) rows the SHARE CARD's Provenance section renders for a carrier, read from the
 * composed card (the scan runs from the first group title to the next section's numeral "II"; the barcode chip sits
 * beneath the columns and is read as the last row of Release); one test asserts it equals [chartaRows] row for row.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class ChartaTrackRowsListTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private data class ChartaRowSeam(val group: String, val label: String, val value: String)

    private fun chartaRows(prov: ChartaProvenance?): List<ChartaRowSeam> =
        chartaTagRows(prov).map { ChartaRowSeam(it.group.title, it.label, it.value) }

    private fun cardRows(prov: ChartaProvenance?): List<ChartaRowSeam> =
        run {
            val request = ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, provenance = prov)
            rule.setContent {
                CompositionLocalProvider(LocalDensity provides Density(SHARE_CARD_DENSITY, SHARE_CARD_FONT_SCALE)) {
                    Box(Modifier.width((SHARE_CARD_WIDTH_PX / SHARE_CARD_DENSITY).dp)) { ShareWitnessHost(request) }
                }
            }
            rule.waitForIdle()
            // The Provenance section: group headings in capitals, rows as "label  value". The barcode is a chip drawn
            // beneath all the columns (its digits read in retail groups, "5 099902 988726") and belongs to Release, the
            // last row of that group in the Charta's list. The scan begins at the first group title and ends at "II",
            // the next section's numeral, so nothing after Provenance is read.
            val texts = TextTruncationProbe.textNodes(rule).map(TextTruncationProbe::textOf)
            val titles = setOf("Release", "Recording", "Credits")
            val start = texts.indexOfFirst { t -> titles.any { it.uppercase() == t } }
            val end = texts.indexOf("II").let { if (it < 0) texts.size else it }
            val rows = mutableListOf<ChartaRowSeam>()
            var group: String? = null
            var barcode: ChartaRowSeam? = null
            if (start >= 0) {
                for (t in texts.subList(start, maxOf(start, end))) {
                    val title = titles.firstOrNull { it.uppercase() == t }
                    val g = group
                    when {
                        title != null -> group = title
                        g == null -> Unit
                        Regex("\\d \\d{6} \\d{6}").matches(t) -> barcode = ChartaRowSeam("Release", "Barcode", t.replace(" ", ""))
                        t.contains("  ") -> rows += ChartaRowSeam(g, t.substringBefore("  "), t.substringAfter("  "))
                    }
                }
            }
            barcode?.let { bc ->
                rows.add(rows.indexOfLast { it.group == "Release" } + 1, bc)
            }
            rows
        }

    private fun full(id: Long = 1L) = ChartaProvenance(
        id = id, albumMedia = "CD", albumVersion = "Remastered", albumCatalogNumber = "CAT-1",
        composer = "Erik Satie", recordLabel = "Philips", albumBarcode = "5099902988726",
        genre = "Classical", isrc = "FRZ039000001", style = "Minimalism", country = "FR",
        producer = "P. Producer", engineer = "E. Engineer", mixer = "M. Mixer", releaseDate = "1987-03-02",
    )

    /**
     * TA1 (what tested): a fully populated carrier yields the fourteen rows in the base Charta's flat order, with the
     *   Edition, Cat. No., Label, Composer and Barcode rows in "Release", Genre, ISRC, Style, Country and Released in "Recording",
     *   Producer, Engineer and Mixer in "Credits", and the declared values untouched.
     * TA2 (user-observable): the Gallery card and the Charta list the same tags, in the same order, in their own groups.
     * TA3 (semantics): lock G1.5 (one pure list, same data on screen and card); SL-INV-1/2 (grouped, labelled). BITE: a list
     *   sorted by group or label fails the order assertion; a mislabelled or mis-grouped tag fails the membership assertions.
     */
    @Test
    fun aFullCarrierYieldsEveryRowInChartaOrderWithItsGroup() {
        val rows = chartaRows(full())

        assertEquals(
            listOf(
                "Source Medium", "Edition", "Cat. No.", "Label", "Composer", "Barcode",
                "Genre", "ISRC", "Style", "Country", "Released", "Producer", "Engineer", "Mixer",
            ),
            rows.map { it.label },
        )
        val byLabel = rows.associateBy { it.label }
        listOf("Edition", "Cat. No.", "Label", "Composer", "Barcode").forEach {
            assertEquals("$it belongs to Release", "Release", byLabel.getValue(it).group)
        }
        listOf("Genre", "ISRC", "Style", "Country", "Released").forEach {
            assertEquals("$it belongs to Recording", "Recording", byLabel.getValue(it).group)
        }
        listOf("Producer", "Engineer", "Mixer").forEach {
            assertEquals("$it belongs to Credits", "Credits", byLabel.getValue(it).group)
        }
        assertEquals("5099902988726", byLabel.getValue("Barcode").value)
        assertEquals("Philips", byLabel.getValue("Label").value)
        assertEquals("Erik Satie", byLabel.getValue("Composer").value)
    }

    /**
     * TA1: blank, whitespace-only and null tags yield no row; a null carrier yields an empty list.
     * TA2: the card never prints an empty label ("ISRC:" with nothing after it).
     * TA3: WP-I3 (honest absence), lock section 1 V ("empty tags dropped"). BITE: a list that keeps blank values fails the
     *   label and value equalities.
     */
    @Test
    fun blanksAreDroppedAndNoCarrierIsAnEmptyList() {
        val sparse = ChartaProvenance(
            id = 1L, albumMedia = " ", albumVersion = null, albumCatalogNumber = "CAT-1",
            composer = "", recordLabel = null, albumBarcode = null,
            genre = null, isrc = "FRZ039000001", style = "  ", country = null,
            producer = null, engineer = null, mixer = "M. Mixer", releaseDate = null,
        )

        val rows = chartaRows(sparse)

        assertEquals(listOf("Cat. No.", "ISRC", "Mixer"), rows.map { it.label })
        assertEquals(listOf("CAT-1", "FRZ039000001", "M. Mixer"), rows.map { it.value })
        assertTrue("no row carries a blank value", rows.none { it.value.isBlank() })
        assertEquals(emptyList<ChartaRowSeam>(), chartaRows(null))
    }

    /**
     * TA1: the groups of a full carrier appear in the order Release, Recording, Credits and are contiguous (no group
     *   reappears after a later one has begun).
     * TA2: the card's Provenance section reads Release, then Recording, then Credits, in three unbroken blocks.
     * TA3: lock section 1 V ("Release / Recording / Credits"); I1 (one list, the Charta's own order). BITE: a list in label
     *   or hash order puts a later group first or interleaves, and fails.
     */
    @Test
    fun groupsAppearInTheOrderReleaseRecordingCreditsWithoutInterleaving() {
        val groups = chartaRows(full()).map { it.group }
        assertEquals(listOf("Release", "Recording", "Credits"), groups.distinct())
        val collapsed = groups.fold(mutableListOf<String>()) { acc, g -> if (acc.lastOrNull() != g) acc.add(g); acc }
        assertEquals("contiguous groups", groups.distinct(), collapsed)
    }

    /**
     * TA1: for a full carrier, the rows the share card renders equal the track Charta's list row for row
     *   (group, label, value, order).
     * TA2: the picture shows the same provenance the Charta shows, in the same order and groups.
     * TA3: lock G1.5 and I1 ("the card and the track Charta show the same data"; one list). BITE: a card that re-sorts, regroups
     *   (e.g. the mock's Composer under Recording), renames "Source Medium" or keeps blanks fails the equality.
     */
    @Test
    fun theCardRendersTheSameListAsTheTrackCharta_fullCarrier() {
        assertEquals(chartaRows(full()), cardRows(full()))
    }

    /**
     * TA1: as the full-carrier test, for a sparse carrier (blanks dropped, one tag per several groups).
     * TA2: the picture drops empty tags exactly as the Charta does.
     * TA3: lock G1.5, I1, WP-I3. BITE: a card that keeps blank rows fails the equality.
     */
    @Test
    fun theCardRendersTheSameListAsTheTrackCharta_sparseCarrier() {
        val sparse = ChartaProvenance(
            id = 1L, albumMedia = "CD", albumVersion = null, albumCatalogNumber = "CAT-1", composer = "Erik Satie",
            recordLabel = null, albumBarcode = null, isrc = "FRZ039000001", mixer = "M. Mixer",
        )
        assertEquals(chartaRows(sparse), cardRows(sparse))
    }

    /**
     * TA1: a group with no tags contributes no row, so the first-appearance list of a carrier with only credits is
     *   exactly ["Credits"].
     * TA2: the card shows no empty group heading's worth of rows.
     * TA3: WP-I3; lock section 1 V ("empty tags dropped"). BITE: a list that emits placeholder rows per group fails.
     */
    @Test
    fun aGroupWithNoTagsContributesNoRows() {
        val creditsOnly = ChartaProvenance(
            id = 1L, albumMedia = null, albumVersion = null, albumCatalogNumber = null, composer = null,
            recordLabel = null, albumBarcode = null, producer = "P. Producer",
        )

        assertEquals(listOf("Credits"), chartaRows(creditsOnly).map { it.group }.distinct())
    }
}
