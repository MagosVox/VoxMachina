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

package com.voxmachinaaudio.player.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.voxmachinaaudio.player.audio.assay.AssayResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rite of the Shared Witness, G1 (cure round): row-text parity of the on-screen Assay reveal, before and after the Source Details
 * rows become ONE pure list shared by the Charta's Assay reveal and the share card (the Charta-list extraction's twin).
 *
 * Composes the REAL [AssayReveal] on a sealed PCM result and reads its Text nodes in tree order. The expected labels and values
 * are LITERALS hand-transcribed from base: the labels from `AssayReveal.kt` (as it stood at HEAD), the values from the formats
 * `AssayRowFormat.kt` writes ("%.1f LUFS", "%.1f LU", "%.1f dBTP"; the rest from `AssayRowFormatTest`'s own literals). They are not
 * read from the code under test. GREEN on base; must stay green after the extraction.
 *
 * Fixture (the `AssayRowFormatTest.pcmResult` defaults): strict 20, floor 16, edge 20 kHz, noise floor -92.3 dBFS, peak -3.0 dBFS,
 * RMS -19.0 dBFS, crest 16.0, LUFS -14.2, LRA 6.8, true peak -0.8 dBTP, DC offset [0.0002, -0.0001].
 *
 * ADAPTER (S1): [sharedRows] reads the card's `sourceDetailBlocks` (which now reads the one pure `assayRows` list). The last test asserts it equals the same literals, so the screen and the card are pinned to one expectation.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class AssayRevealRowTextParityTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val result = AssayResult(
        sealed = true,
        isDsd = false,
        effectiveBitDepthStrict = 20,
        effectiveBitDepthFloor = 16,
        monoInStereo = false,
        outOfPhase = false,
        clippedSampleCount = 0L,
        dcOffsetPerChannel = listOf(0.0002, -0.0001),
        peakLinear = 0.7079457843841379,
        rmsLinear = 0.11220184543,
        crestFactor = 6.309573444801932,
        interChannelCorrelation = 0.94,
        spectralEdgeHz = 20_000.0,
        spectralEdgeFloorDbfs = -130.0,
        noiseFloorDbfs = -92.3,
        integratedLoudnessLufs = -14.2,
        loudnessRangeLu = 6.8,
        truePeakDbtp = -0.8,
    )

    /** The two blocks and their rows, in screen order: hand-transcribed literals. */
    private val expected: List<Pair<String, List<Pair<String, String>>>> = listOf(
        "Resolution & Bandwidth" to listOf(
            "Resolution" to "16-bit effective",
            "Bandwidth" to "Content to 20 kHz",
            "Spectral Edge" to "Edge at 20 kHz",
            "Noise Floor" to "\u221292.3 dBFS",
        ),
        "Dynamics & Levels" to listOf(
            "Peak" to "\u22123.0 dBFS",
            "RMS" to "\u221219.0 dBFS",
            "DR (crest)" to "DR 16.0",
            "Loudness" to "\u221214.2 LUFS",
            "Range (LRA)" to "6.8 LU",
            "True Peak" to "\u22120.8 dBTP",
            "DC Offset" to "+0.0002",
        ),
    )

    /** The pure list of Source Details blocks (title, rows) the card reads (`sourceDetailBlocks`), for [r]. */
    private fun sharedRows(r: AssayResult): List<Pair<String, List<Pair<String, String>>>> =
        com.voxmachinaaudio.player.share.sourceDetailBlocks(r).map { b -> b.title to b.rows }

    /**
     * TA1 (what tested): composes the real `AssayReveal` on the sealed PCM fixture; asserts the two section titles appear (upper
     *   case) and that for every expected row the label's text node is followed immediately by the expected value's text node.
     * TA2 (user-observable): the Charta's Assay reveal shows the same Resolution & Bandwidth and Dynamics & Levels labels and
     *   values after the extraction as before it; the listener sees no change on the existing screen.
     * TA3 (semantics): lock section 2 ("`AssayRowFormat` formatters ... data and formatting solved") and G1 cure (one pure row
     *   list shared by the reveal and the card). BITE: a changed label, value, order or dropped row fails the sequence check; a
     *   reveal that reads a different formatter fails a value.
     */
    @Test
    fun theOnScreenAssayRevealRowsAreUnchanged() {
        rule.setContent { MaterialTheme { AssayReveal(result = result, sampleRateHz = 44_100) } }
        rule.waitForIdle()
        val texts = TextTruncationProbe.textNodes(rule).map(TextTruncationProbe::textOf)

        expected.forEach { (title, rows) ->
            assertTrue("section title ${title.uppercase()} in $texts", texts.contains(title.uppercase()))
            rows.forEach { (label, value) ->
                val i = texts.indexOf(label)
                assertTrue("label $label in $texts", i >= 0)
                assertEquals("value of $label", value, texts.getOrNull(i + 1))
            }
        }
        // and in the screen's order: every expected label appears after the previous one
        val order = expected.flatMap { it.second }.map { texts.indexOf(it.first) }
        assertEquals("rows in screen order", order.sorted(), order)
    }

    /**
     * TA1: the shared pure list the card reads, for the same fixture, equals the same literals (titles, labels, values, order).
     * TA2: the picture's Source Details section shows the same rows the Charta shows.
     * TA3: lock G1.5 / I1 (one list, same data on screen and card). BITE: a card list that re-labels, re-orders or drops a row, or
     *   formats a value its own way, fails the equality with the screen's literals.
     */
    @Test
    fun theSharedListEqualsTheScreensLiterals() {
        assertEquals(expected, sharedRows(result))
    }
}
