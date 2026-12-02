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
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G1: "Charta list: row-text parity of the track Charta before and after the extraction
 * (Juris P2-3)". Lock section 3 G1.5 / Proof.
 *
 * Composes the REAL [ChartaTagColumn] under Robolectric (the harness [com.voxmachinaaudio.player.ui.components.SoundingLineBandComposeTest]
 * proves; the "no JVM Compose harness" notes in older KDocs are stale) and reads the Text nodes it emits, in tree order.
 * The expected sequence is HAND-TRANSCRIBED from the base source (`NowPlayingScreen.kt`, `ChartaTagColumn`, read at the
 * start of G1): it is a literal list, not a value computed by any code under test. The test is GREEN on base and must stay
 * green after the Fabricator extracts the (group, label, value) list, which is its whole purpose: a before/after witness.
 *
 * Fixture choices: `reduceMotion = true` (static ellipsis rows, no marquee modifier); a non-numeric barcode so the
 * glyph path degrades to its text row ("Barcode: ..."), keeping the whole column text-observable.
 *
 *
 * Each test carries its own TA1/TA2/TA3 block below.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ChartaTagColumnRowTextParityTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val song = Song(
        id = 1L,
        title = "Gymnopedie No. 1",
        artist = "Satie",
        album = "Gymnopedies",
        albumId = 10L,
        durationMs = 0L,
        uri = "content://media/1",
        albumArtUri = null,
        folderPath = "",
        dateAdded = 0L,
    )

    private fun texts(prov: ChartaProvenance?): List<String> {
        rule.setContent {
            MaterialTheme {
                Column { ChartaTagColumn(song = song, provenance = prov, reduceMotion = true) }
            }
        }
        rule.waitForIdle()
        return rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> node.config[SemanticsProperties.Text].joinToString("") { it.text } }
    }

    /**
     * TA1 (what tested): composes ChartaTagColumn(song, fully populated provenance of matching id, reduceMotion = true) and
     *   asserts the ordered list of Text strings equals the literal list: the song head rows, Source Medium (with
     *   "(declared)"), Edition, Cat. No., Label, Composer, Barcode (text row for a non-numeric value), the RECORDING label then
     *   Genre, ISRC, Style, Country, Released, the CREDITS label then Producer, Engineer, Mixer.
     * TA2 (user-observable): the Charta Obscura shows the same provenance lines, labels, wording and order after the
     *   extraction as before it; the listener sees no change on the existing screen.
     * TA3 (semantics): lock G1.5 and Juris P2-3 (row-text parity of the track Charta before and after the extraction);
     *   SL-INV-1/2 (grouped, labelled). BITE: any change of a label, of "(declared)", of the order, or of a section label
     *   fails the equality; a mutant that renders the list in group order instead of Charta order fails it.
     */
    @Test
    fun theTrackChartaRowTextAndOrderAreUnchanged() {
        val prov = ChartaProvenance(
            id = 1L,
            albumMedia = "CD",
            albumVersion = "Remastered",
            albumCatalogNumber = "CAT-1",
            composer = "Erik Satie",
            recordLabel = "Philips",
            albumBarcode = "N/A",
            genre = "Classical",
            isrc = "FRZ039000001",
            style = "Minimalism",
            country = "FR",
            producer = "P. Producer",
            engineer = "E. Engineer",
            mixer = "M. Mixer",
            releaseDate = "1987-03-02",
        )

        val actual = texts(prov)

        assertEquals(
            listOf(
                "Gymnopedie No. 1",
                "Satie",
                "Gymnopedies",
                "Source Medium: CD (declared)",
                "Edition: Remastered",
                "Cat. No.: CAT-1",
                "Label: Philips",
                "Composer: Erik Satie",
                "Barcode: N/A",
                "RECORDING",
                "Genre: Classical",
                "ISRC: FRZ039000001",
                "Style: Minimalism",
                "Country: FR",
                "Released: 1987-03-02",
                "CREDITS",
                "Producer: P. Producer",
                "Engineer: E. Engineer",
                "Mixer: M. Mixer",
            ),
            actual,
        )
    }

    /**
     * TA1: composes the column with a carrier holding a blank, a whitespace-only and several null tags beside two present
     *   ones (Cat. No., Producer); asserts only the head rows, "Cat. No.: CAT-1", the CREDITS label and "Producer: ..." remain,
     *   and no RECORDING label appears.
     * TA2: the Charta never shows an empty row or a heading with nothing under it.
     * TA3: WP-I3 (honest absence), SL-INV-1 (a section label only over present rows). BITE: an extraction that keeps blank
     *   values, or draws RECORDING unconditionally, fails the equality.
     */
    @Test
    fun blankAndNullTagsAreDroppedAndAnEmptyGroupLosesItsLabel() {
        val prov = ChartaProvenance(
            id = 1L,
            albumMedia = "   ",      // blank: dropped
            albumVersion = null,     // null: dropped
            albumCatalogNumber = "CAT-1",
            composer = null,
            recordLabel = "",
            albumBarcode = null,
            genre = null,
            isrc = null,
            style = null,
            country = null,
            producer = "P. Producer",
            engineer = " ",
            mixer = null,
            releaseDate = null,
        )

        val actual = texts(prov)

        assertEquals(
            listOf(
                "Gymnopedie No. 1",
                "Satie",
                "Gymnopedies",
                "Cat. No.: CAT-1",
                // no RECORDING label: no Recording tag is present
                "CREDITS",
                "Producer: P. Producer",
            ),
            actual,
        )
    }

    /**
     * TA1: composes the column for song 1 with a carrier whose id is 2; asserts only the three head rows render.
     * TA2: a track-skip never shows one song's provenance beside another song's title.
     * TA3: WP-I1b (render-time id guard, `prunedChartaProvenance`). BITE: an extraction that reads the carrier without the id
     *   guard prints "Source Medium: Vinyl (declared)" and the other rows and fails the equality.
     */
    @Test
    fun aStaleCarrierOfAnotherSongProducesNoProvenanceRows() {
        val stale = ChartaProvenance(
            id = 2L, albumMedia = "Vinyl", albumVersion = null, albumCatalogNumber = null,
            composer = "Other", recordLabel = null, albumBarcode = null, genre = "Jazz",
        )

        val actual = texts(stale)

        assertEquals(listOf("Gymnopedie No. 1", "Satie", "Gymnopedies"), actual)
    }
}
