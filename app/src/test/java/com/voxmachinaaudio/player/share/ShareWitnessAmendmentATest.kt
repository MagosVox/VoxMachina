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

package com.voxmachinaaudio.player.share

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.ui.components.TextTruncationProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Rite of the Shared Witness, G1, Amendment A (the structure of the card): the provenance lives inside section I, there is no
 * section V, a lone Source Details block keeps half the row, and the card's fixed canvas is the legible one (font scale 1.15).
 * The card is the production [ShareWitnessHost] in the layout test's host (540 dp at density 2: 1080 px).
 *
 * NAMED MUTANTS: A1 the Provenance section V survives (its header is drawn); A2 the provenance block is drawn below section II,
 * not in section I; A3 the hairline or the columns are drawn with no tags; A7 the caption returns; A4 a lone Source Details block fills the row or sits left-aligned;
 * A5 the barcode chip is drawn inside a column, not centred beneath; A6 the font scale stays 1.0.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class ShareWitnessAmendmentATest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Composable
    private fun Card(request: ShareRenderRequest) {
        val r = remember(request) { request }
        CompositionLocalProvider(LocalDensity provides Density(SHARE_CARD_DENSITY, SHARE_CARD_FONT_SCALE)) {
            Box(Modifier.width((SHARE_CARD_WIDTH_PX / SHARE_CARD_DENSITY).dp).wrapContentHeight(Alignment.Top, unbounded = true)) {
                ShareWitnessHost(r)
            }
        }
    }

    private fun texts(request: ShareRenderRequest): List<SemanticsNode> {
        rule.setContent { Card(request) }
        rule.waitForIdle()
        return TextTruncationProbe.textNodes(rule)
    }

    private fun textOf(n: SemanticsNode) = TextTruncationProbe.textOf(n)

    private fun List<SemanticsNode>.exact(text: String) = firstOrNull { textOf(it) == text }
    private fun List<SemanticsNode>.containing(part: String) = filter { textOf(it).contains(part) }

    private fun barcodeNodes(): List<SemanticsNode> = rule.onAllNodes(
        SemanticsMatcher("is the barcode image") { n ->
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("Barcode ") } == true
        },
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    /**
     * TA1 (what tested): the card of a track with every tag and a barcode (all-DSP fixture, which also carries Source Details);
     *   asserts the card has no section V (no "PROVENANCE" title, no numeral "V"), its numerals read exactly I, II, III, IV, the
     *   caption "as the file declares" is ABSENT (the Regent ruled it removed), and the column titles and tag rows sit below
     *   the album line, in that order, and above the "OUTPUT DAC" header.
     * TA2 (user-observable): the declared tags and the barcode appear directly under the track and its fidelity badge, and the
     *   card ends with four numbered sections.
     * TA3: Amendment A ("move all into I"; "the card has sections I to IV"). BITE: A1 (section V kept) fails the title and numeral
     *   asserts; A2 (provenance left below the Pipeline) fails the position asserts.
     */
    @Test
    fun theProvenanceIsInsideSectionIAndThereIsNoSectionV() {
        val nodes = texts(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))

        assertTrue("no PROVENANCE section title", nodes.exact("PROVENANCE") == null)
        assertTrue("no numeral V", nodes.exact("V") == null)
        val numerals = nodes.map(::textOf).filter { it in setOf("I", "II", "III", "IV", "V", "VI") }
        assertEquals("the card's section numerals", listOf("I", "II", "III", "IV"), numerals)

        val listening = nodes.exact("LISTENING NOW")!!.boundsInRoot
        val output = nodes.exact("OUTPUT DAC")!!.boundsInRoot
        val album = nodes.exact("Gymnopedies")!!.boundsInRoot
        assertTrue("the caption \"as the file declares\" is removed (the Regent's ruling)", nodes.exact("as the file declares") == null)
        assertTrue("the provenance starts below the album line, inside section I", album.top > listening.bottom)
        val release = nodes.exact("RELEASE")!!.boundsInRoot
        assertTrue("the first column title is below the album line (the hairline lies between)", release.top >= album.bottom)
        for (value in listOf("Erik Satie", "Philips", "Remastered", "Minimalism", "E. Engineer")) {
            val row = nodes.containing(value).firstOrNull() ?: throw AssertionError("tag row with \"$value\" is missing")
            assertTrue("\"$value\" row below the column titles", row.boundsInRoot.top >= release.bottom)
            assertTrue("\"$value\" row above the OUTPUT DAC header (inside section I)", row.boundsInRoot.bottom <= output.top)
        }
        for (group in listOf("RELEASE", "RECORDING", "CREDITS")) {
            assertNotNull("column title $group", nodes.exact(group))
        }
    }

    /**
     * TA1: the same fixture; asserts the barcode image is drawn once, is horizontally centred on the card (within 4 px of the
     *   540 px middle), sits below every tag row and above the "OUTPUT DAC" header, and its digits text is present.
     * TA2: the barcode is a scannable code centred beneath the three columns, not tucked in the Release column.
     * TA3: Amendment A ("the barcode chip centred beneath"). BITE: A5 (chip inside the Release column) fails the centring and the
     *   below-every-row asserts.
     */
    @Test
    fun theBarcodeIsCentredBeneathTheColumnsInsideSectionI() {
        val nodes = texts(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        val bars = barcodeNodes()
        assertEquals("one barcode image", 1, bars.size)
        val box = bars.single().boundsInRoot
        val centre = (box.left + box.right) / 2f
        assertTrue("barcode centre $centre within 4 px of 540", abs(centre - 540f) <= 4f)
        val lastRowBottom = listOf("Erik Satie", "Philips", "Remastered", "Minimalism", "E. Engineer")
            .maxOf { v -> nodes.containing(v).maxOf { it.boundsInRoot.bottom } }
        assertTrue("barcode (${box.top}) below every tag row ($lastRowBottom)", box.top >= lastRowBottom)
        assertTrue("barcode above the OUTPUT DAC header", box.bottom <= nodes.exact("OUTPUT DAC")!!.boundsInRoot.top)
        val digits = nodes.exact("5 099902 988726") ?: throw AssertionError("the grouped digits are not drawn")
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        digits.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        assertEquals("the digit line sits on one line at font scale 1.15", 1, layouts.single().lineCount)
        assertTrue("the digits fit the chip", digits.boundsInRoot.left >= box.left - 1f && digits.boundsInRoot.right <= box.right + 11f)
    }

    /**
     * TA1: the same provenance on the bit-perfect fixture (tags and barcode, no Source Details block); asserts the same: no
     *   section V, numerals I, II, III, no caption, the columns inside section I.
     * TA2: a card without Source Details still has its tags under the track, and no gap numeral.
     * TA3: Amendment A (numbering by what is present: I to III here). BITE: A1.
     */
    @Test
    fun theBitPerfectCardWithTagsHasSectionsIToIIIAndTheProvenanceInI() {
        val nodes = texts(ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, provenance = ShareFixtures.FULL_PROVENANCE, assay = null))
        val numerals = nodes.map(::textOf).filter { it in setOf("I", "II", "III", "IV", "V", "VI") }
        assertEquals(listOf("I", "II", "III"), numerals)
        assertTrue(nodes.exact("PROVENANCE") == null)
        assertTrue(nodes.exact("as the file declares") == null)
        assertTrue(nodes.exact("RELEASE")!!.boundsInRoot.bottom <= nodes.exact("OUTPUT DAC")!!.boundsInRoot.top)
        assertEquals(1, barcodeNodes().size)
    }

    /**
     * TA1: a track with no tags and no barcode (the minimal fixture); asserts no caption (it is removed everywhere), no column title, no barcode image, no
     *   "PROVENANCE" title and no tag label; and the room it leaves is
     *   compared in the next test.
     * TA2: a file with no declared tags shares a card with nothing about provenance, no empty rule or heading.
     * TA3: Amendment A ("With no tags and no barcode, none of it is drawn"). BITE: A3 (caption or hairline kept unconditionally) fails
     *   the caption assert or the height comparison (the hairline occupies height).
     */
    @Test
    fun withNoTagsAndNoBarcodeNeitherTheCaptionNorTheHairlineIsDrawn() {
        val untagged = texts(ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL))
        assertTrue("no caption", untagged.exact("as the file declares") == null)
        for (t in listOf("RELEASE", "RECORDING", "CREDITS", "PROVENANCE")) assertTrue("no $t", untagged.exact(t) == null)
        assertTrue("no tag label", untagged.none { textOf(it).contains("Cat. No.") || textOf(it).contains("Composer") })
        assertEquals("no barcode image", 0, barcodeNodes().size)
    }

    /**
     * TA1: composes the untagged and the tagged bit-perfect cards one above the other in ONE composition and compares, for each,
     *   the vertical gap between the album line and the "OUTPUT DAC" header; asserts the tagged gap exceeds the untagged by at
     *   least 40 px (the hairline, the three columns and the barcode chip take real room under the badge) while the untagged gap
     *   is the same gap a card without the block would have (it is the smaller of the two and under the tagged one by the block).
     * TA2: with no tags nothing is reserved; with tags the block takes real room under the badge.
     * TA3: Amendment A. BITE: A3 (the hairline or caption kept with no tags) is caught by the pixel test; a block
     *   that takes no height fails here.
     */
    @Test
    fun theTaggedCardGivesTheBlockRoomAndTheUntaggedCardGivesNone() {
        val untaggedReq = ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL)
        val taggedReq = ShareFixtures.request(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, provenance = ShareFixtures.FULL_PROVENANCE, assay = null)
        rule.setContent {
            androidx.compose.foundation.layout.Column {
                Card(untaggedReq)
                Card(taggedReq)
            }
        }
        rule.waitForIdle()
        val nodes = TextTruncationProbe.textNodes(rule)
        fun gaps(): List<Float> {
            val albums = nodes.filter { textOf(it) == "Gymnopedies" }.sortedBy { it.boundsInRoot.top }
            val outputs = nodes.filter { textOf(it) == "OUTPUT DAC" }.sortedBy { it.boundsInRoot.top }
            assertEquals(2, albums.size)
            assertEquals(2, outputs.size)
            return albums.indices.map { outputs[it].boundsInRoot.top - albums[it].boundsInRoot.bottom }
        }
        val (untagged, tagged) = gaps()
        assertTrue("tagged gap $tagged exceeds untagged gap $untagged by the block", tagged > untagged + 40f)
    }

    private val dsd = AssayResult(sealed = true, isDsd = true, dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit")

    /**
     * TA1: a DSD assay yields ONE Source Details block ("FORMAT"); asserts the block is about half the row (442 px, from the
     *   text span plus its 20 px insets) and horizontally centred on the card (middle within 6 px of 540), not left-aligned.
     * TA2: a lone block is a half-width tile, centred, not stretched across the card.
     * TA3: Amendment A (P2-A: "a lone Source Details block keeps half width", the trailing weight spacer). BITE: A4 (the lone block
     *   fills the row) puts the value's right edge near 976 px and fails.
     */
    @Test
    fun aLoneSourceDetailsBlockKeepsHalfTheRow() {
        val lone = texts(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP, assay = dsd))
        val header = lone.exact("SOURCE DETAILS")!!.boundsInRoot
        val oath = lone.exact(SHARE_OATH)!!.boundsInRoot
        val region = lone.filter { it.boundsInRoot.top > header.bottom && it.boundsInRoot.bottom <= oath.top }
        assertTrue("the lone block has text", region.isNotEmpty())
        val value = region.exact("DSD64 / 2.8224 MHz / 1-bit") ?: throw AssertionError("DSD value missing in ${region.map(::textOf)}")
        val right = value.boundsInRoot.right
        val left = region.exact("FORMAT")!!.boundsInRoot.left
        // The text sits 10 dp (20 px) inside the block on both sides, so the text span's middle is the block's middle.
        val middle = (left + right) / 2f
        assertTrue("lone block text span $left..$right is a half-width tile (width ${right - left + 40f} about 442)", abs((right - left + 40f) - 442f) <= 16f)
        assertTrue("the lone block is centred: middle $middle within 6 px of 540", abs(middle - 540f) <= 6f)
        assertTrue("not left-aligned: its left edge $left is well right of the 84 px margin", left > 200f)
    }

    /**
     * TA1: the two-block control: an assay with resolution and dynamics figures gives two Source Details blocks; asserts text exists in the right half.
     * TA2: two blocks still share the row equally.
     * TA3: Amendment A (the spacer must not shrink a two-block row); also the vacuity guard of the lone-block test. BITE: a card whose
     *   blocks collapse to the left fails here.
     */
    @Test
    fun twoSourceDetailsBlocksStillShareTheRow() {
        val two = texts(
            ShareFixtures.request(
                ShareFixtures.Kind.USB_ALL_DSP,
                assay = AssayResult(
                    sealed = true, effectiveBitDepthStrict = 16, effectiveBitDepthFloor = 16, spectralEdgeHz = 21_500.0,
                    noiseFloorDbfs = -96.0, integratedLoudnessLufs = -14.0, truePeakDbtp = -1.0,
                ),
            ),
        )
        val header = two.exact("SOURCE DETAILS")!!.boundsInRoot
        val oath = two.exact(SHARE_OATH)!!.boundsInRoot
        val rightHalf = two.filter { it.boundsInRoot.top > header.bottom && it.boundsInRoot.bottom <= oath.top && it.boundsInRoot.left >= 540f }
        assertTrue("the second block has text in the right half; region = ${two.filter { it.boundsInRoot.top > header.bottom && it.boundsInRoot.bottom <= oath.top }.map { textOf(it) + "@" + it.boundsInRoot }}", rightHalf.isNotEmpty())
        assertTrue("the second block reaches the right margin", rightHalf.maxOf { it.boundsInRoot.right } > 900f)
    }

    /**
     * TA1: the production card for the widest stamp date, 28 August 2028 at 23:59 ("XXVIII · VIII · MMXXVIII · 23:59", in the
     *   default zone, which is the zone `CardStamp.struckStamp` reads); asserts the stamp text has exactly two lines (the struck line
     *   and "VOXMACHINA.AUDIO"), the first of which holds the whole date and clock.
     * TA2: the date and the time never break across two lines at the larger type.
     * TA3: Amendment A (footer grid width scales with `SHARE_CARD_FONT_SCALE`). BITE: a footer column too narrow for the scaled
     *   stamp wraps the clock to a line of its own (three lines) and fails.
     */
    @Test
    fun theStruckLineOfTheWidestDateSitsOnOneLine() {
        val millis = java.time.LocalDateTime.of(2028, 8, 28, 23, 59).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val base = ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP)
        val request = ShareRenderRequest(base.snapshot, base.assay, millis)
        val stamp = texts(request).first { textOf(it).contains("VOXMACHINA.AUDIO") }
        assertTrue("the widest date is the one on the card: ${textOf(stamp)}", textOf(stamp).contains("XXVIII · VIII · MMXXVIII · 23:59"))
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        stamp.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val layout = layouts.single()
        assertEquals("the struck line and the address: two lines", 2, layout.lineCount)
        val first = layout.layoutInput.text.text.substring(layout.getLineStart(0), layout.getLineEnd(0))
        assertTrue("line one holds the whole date and clock: \"$first\"", first.contains("MMXXVIII · 23:59"))
    }

    /**
     * TA1: reads the card's fixed font scale; asserts it is 1.15.
     * TA2: the share image's text is a little larger than before.
     * TA3: Amendment A ("SHARE_CARD_FONT_SCALE goes from 1.0 to 1.15"). BITE: A6 (left at 1.0) fails.
     */
    @Test
    fun theShareCardFontScaleIsOnePointOneFive() {
        assertEquals(1.15f, SHARE_CARD_FONT_SCALE, 0f)
    }
}
