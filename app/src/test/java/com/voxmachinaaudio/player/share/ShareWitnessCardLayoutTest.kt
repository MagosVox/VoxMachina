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

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import com.voxmachinaaudio.player.ui.components.TextTruncationProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shared Witness, G1: the WHOLE card (lock section 3 G1.3 and Proof "share-mode clipping ... no truncated row,
 * height >= 9:16", with I2 and I4).
 *
 * The Pipeline Card alone is covered by `PipelineCardShareModeTest`; this file composes the finished share card inside the
 * share host (fixed width 540 dp at density 2 = 1080 px, font scale `SHARE_CARD_FONT_SCALE` = 1.15 since Amendment A, Regular) for three snapshots and asserts the image
 * geometry and that no row anywhere on it is truncated. Each card is wrapped in a probe `Box` whose `onSizeChanged` records the
 * card's own measured size (not the test window's root), so the window height cannot flatter the result: the window is
 * "w540dp-h8000dp-xhdpi", taller than any card here, and the heights asserted are the cards' own.
 *
 * [ShareCardUnderTest] composes the production share host wrapping the card for a fixed
 * snapshot of the named kind. Kinds are the fixtures the lock names: a short bit-perfect track with no tags, the USB
 * all-DSP chain with long values and every Charta tag, and a Heretical session. Wired to the production card and snapshot
 * (`ShareWitnessHost` / `ShareWitnessCard(request)` in `share/ShareWitnessCard.kt`, `ShareWitnessSnapshot`); the snapshot fixtures
 * are built from the same literals as `PipelineCardShareModeTest`.
 *
 * NAMED MUTANTS: L1 the card's root has no `heightIn(min = 16/9 x width)`; L2 the Pipeline Card keeps its default bounded
 * height so a long chain scrolls inside a short root (the all-DSP card is no taller than the minimal card); L3 any
 * truncating row survives share mode.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class ShareWitnessCardLayoutTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Composable
    private fun ShareCardUnderTest(kind: ShareFixtures.Kind, given: ShareRenderRequest? = null) {
        val request = remember(kind, given) { given ?: ShareFixtures.request(kind) }
        CompositionLocalProvider(LocalDensity provides Density(SHARE_CARD_DENSITY, SHARE_CARD_FONT_SCALE)) {
            Box(Modifier.width((SHARE_CARD_WIDTH_PX / SHARE_CARD_DENSITY).dp).wrapContentHeight(Alignment.Top, unbounded = true)) { ShareWitnessHost(request) }
        }
    }


    private class Probe {
        val w = AtomicInteger(0)
        val h = AtomicInteger(0)
    }

    @Composable
    private fun Measured(probe: Probe, content: @Composable () -> Unit) {
        Box(Modifier.onSizeChanged { probe.w.set(it.width); probe.h.set(it.height) }) { content() }
    }

    private fun setReduceMotion(on: Boolean) {
        rule.activityRule.scenario.onActivity { a ->
            val s = if (on) 0f else 1f
            Settings.Global.putFloat(a.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, s)
        }
    }

    private fun checkCard(kind: ShareFixtures.Kind, reduce: Boolean) {
        setReduceMotion(reduce)
        val probe = Probe()
        rule.setContent { Measured(probe) { ShareCardUnderTest(kind) } }
        rule.waitForIdle()
        assertEquals("1080 px wide", 1080, probe.w.get())
        assertTrue("height ${probe.h.get()} must be at least 9:16 (1920)", probe.h.get() >= 1920)
        assertEquals(
            "truncated rows on the card ($kind, reduceMotion=$reduce)",
            emptyList<String>(),
            TextTruncationProbe.truncatedRows(rule),
        )
    }

    /**
     * TA1 (what tested): the finished card for the minimal bit-perfect snapshot, reduce-motion OFF; asserts its own measured
     *   width is 1080 px, its height at least 1920 px (9:16), and no Text row on it is truncated.
     * TA2 (user-observable): a short track still shares as a tall portrait picture of at least 9:16, with nothing cut off.
     * TA3 (semantics): lock G1.3 (1080 px wide, `heightIn(min = 16/9 x width)`), I2, I4. Literals: 1080 = 540 dp x 2; 1920 =
     *   1080 x 16 / 9. BITE: mutant L1 fails the 1920 floor; L3 fails the truncation list.
     */
    @Test fun minimalBitPerfect_reduceOff() = checkCard(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, reduce = false)

    /**
     * TA1: the same card with reduce-motion ON; asserts the same width, floor and no truncation.
     * TA2: the picture is the same whatever the phone's reduce-motion setting.
     * TA3: lock G1.4 (the device setting must not reach the image), I4. BITE: mutant S3 leaves static ellipsis rows with reduce-motion ON.
     */
    @Test fun minimalBitPerfect_reduceOn() = checkCard(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, reduce = true)

    /**
     * TA1: the USB all-DSP card, reduce-motion OFF; asserts width 1080 px, height at least 1920 px and no truncated row.
     * TA2: a fully loaded chain shares whole: every stage, every value, nothing cut off.
     * TA3: lock I2 (the image grows), G1.3 (`heightIn(max = 20 000.dp)` on the Pipeline Card). BITE: mutants L2 and L3.
     */
    @Test fun usbAllDsp_reduceOff() = checkCard(ShareFixtures.Kind.USB_ALL_DSP, reduce = false)

    /**
     * TA1: the USB all-DSP card, reduce-motion ON; asserts the same.
     * TA2: a listener with reduce-motion on shares the same complete picture.
     * TA3: lock G1.4 (reduce-motion branch overridden), I2. BITE: mutant S3.
     */
    @Test fun usbAllDsp_reduceOn() = checkCard(ShareFixtures.Kind.USB_ALL_DSP, reduce = true)

    /**
     * TA1: the Heretical card, reduce-motion OFF; asserts width 1080 px, height at least 1920 px and no truncated row.
     * TA2: a Heretical or Penitent session shares whole as well, with its Output Path section and no VID or PID.
     * TA3: lock I2, G1.3, section 1 II (Output Path). BITE: mutants L1 and L3.
     */
    @Test fun heretical_reduceOff() = checkCard(ShareFixtures.Kind.HERETICAL, reduce = false)

    /**
     * TA1: the Heretical card, reduce-motion ON; asserts the same.
     * TA2: reduce-motion never shortens or cuts the Heretical picture.
     * TA3: lock G1.4 (Heretical `maxLines` rows and the reduce-motion branch overridden), I2. BITE: mutant S3.
     */
    @Test fun heretical_reduceOn() = checkCard(ShareFixtures.Kind.HERETICAL, reduce = true)

    /**
     * TA1: composes the minimal card and the all-DSP card in ONE composition (so both share one window and one set of host
     *   values) and compares their own measured heights; asserts the all-DSP card is strictly taller than the minimal card.
     * TA2: a long chain makes the picture taller instead of cutting stages off.
     * TA3: lock G1.3 ("the image can get taller"; the Pipeline Card's finite `heightIn(max = 20 000.dp)` so its scroll wraps to
     *   content). The comparison uses no literal height from the mock, only the two fixtures' own measurements.
     *   BITE: mutant L2 (bounded Pipeline Card inside a minimum-height root) leaves both at the floor, equal, and fails.
     */
    @Test
    fun theAllDspCardIsTallerThanTheMinimalCard() {
        setReduceMotion(false)
        val minimal = Probe()
        val allDsp = Probe()
        rule.setContent {
            Column {
                Measured(minimal) { ShareCardUnderTest(ShareFixtures.Kind.BIT_PERFECT_MINIMAL) }
                Measured(allDsp) { ShareCardUnderTest(ShareFixtures.Kind.USB_ALL_DSP) }
            }
        }
        rule.waitForIdle()
        assertTrue(
            "all-DSP height ${allDsp.h.get()} must exceed minimal height ${minimal.h.get()}",
            allDsp.h.get() > minimal.h.get(),
        )
    }

    /**
     * TA1: the card with a ~110 char title (one 40 char unbroken token), a ~80 char artist and a ~105 char album; for each of the
     *   three texts asserts every line is whole (no ellipsis, the last line ends at the text's end, no line wider than its box,
     *   no height overflow), the title wraps to more than one line, and each text's box starts right of the cover (112 dp + 16 dp
     *   gap = 256 px from the Row's left edge, which is at least the card's 84 px side padding) and ends inside the card width.
     * TA2: a long track name, artist or album shares in full, wrapped beside the cover, never cut off or run over it.
     * TA3: lock G1.3 / I2 (no truncated row), identity block of section I. BITE: `maxLines`/`overflow = Ellipsis` on any of the three Texts.
     */
    @Test
    fun longIdentityWrapsWholeBesideTheCover() {
        setReduceMotion(false)
        rule.setContent { ShareCardUnderTest(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, ShareFixtures.longIdentityRequest()) }
        rule.waitForIdle()
        assertEquals("truncated rows", emptyList<String>(), TextTruncationProbe.truncatedRows(rule))
        val nodes = TextTruncationProbe.textNodes(rule)
        val report = StringBuilder()
        for ((label, text) in listOf(
            "title" to ShareFixtures.LONG_IDENTITY_TITLE,
            "artist" to ShareFixtures.LONG_IDENTITY_ARTIST,
            "album" to ShareFixtures.LONG_IDENTITY_ALBUM,
        )) {
            val node = nodes.single { TextTruncationProbe.textOf(it) == text }
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()
            val b = node.boundsInRoot
            report.append("$label: lines=${layout.lineCount} bounds=$b size=${node.size} lineRights=" +
                (0 until layout.lineCount).map { layout.getLineRight(it) } + "\n")
            assertFalse("$label ellipsized", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
            assertEquals("$label's last line ends at the text's end", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
            assertFalse("$label overflows its height", layout.didOverflowHeight)
            assertFalse("$label overflows its width", layout.didOverflowWidth)
            for (i in 0 until layout.lineCount) {
                assertTrue("$label line $i right ${layout.getLineRight(i)} past its box ${node.size.width}", layout.getLineRight(i) <= node.size.width + 1f)
            }
            assertTrue("$label left ${b.left} overlaps the cover (needs >= 256)", b.left >= 256f)
            assertTrue("$label right ${b.right} runs past the card width $SHARE_CARD_WIDTH_PX", b.right <= SHARE_CARD_WIDTH_PX.toFloat())
            assertTrue("$label text height ${layout.size.height} exceeds its box ${node.size.height}", layout.size.height <= node.size.height)
            if (label == "title") assertTrue("title wraps to more than one line (${layout.lineCount})", layout.lineCount > 1)
        }
        println("LONG_IDENTITY_REPORT\n$report")
    }

    /**
     * The card layer of [request]: the captured card (`ShareWitnessRenderer.captureCard`) on its transparent ground, copied before
     * the production `finishPng` consumes it; the whole path runs. G2 (named amendment): the backdrop now lights the ground with the
     * same magenta cover (and tints the cog's rim with it), so the cover's top is read on the card layer, where only the card's own
     * cover is magenta.
     */
    private fun renderBitmap(request: ShareRenderRequest): android.graphics.Bitmap {
        val (png, layer) = ShareWitnessTestRender.renderWithLayer(rule.activity, request)
        assertEquals("the finished PNG is the card layer's height", layer.height, png.height)
        return layer
    }

    /**
     * TA1: the long-identity card with a solid magenta cover; asserts the cover's top edge (first magenta row less the 2 px border) is
     *   within 1 px of the title box's top, and that the title wraps to more than one line.
     * TA2: the cover and the title start on one line (flush-left, top-aligned).
     * TA3: Regent ruling "Flush-left, top-aligned": ListeningNow's Row is top-aligned. BITE: CenterVertically puts the cover
     *   (224 px) below the taller identity column's top.
     */
    @Test
    fun longIdentityCoverTopMeetsTitleTop() {
        setReduceMotion(false)
        val cover = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(255, 0, 255)) }
        val base = ShareFixtures.longIdentityRequest()
        val request = ShareRenderRequest(base.snapshot.copy(cover = cover), base.assay, struckAtMillis = base.struckAtMillis)
        rule.setContent { ShareCardUnderTest(ShareFixtures.Kind.BIT_PERFECT_MINIMAL, request) }
        rule.waitForIdle()
        val nodes = TextTruncationProbe.textNodes(rule)
        val title = nodes.single { TextTruncationProbe.textOf(it) == ShareFixtures.LONG_IDENTITY_TITLE }
        val bmp = renderBitmap(request)
        val cx = (title.boundsInRoot.left - 32f - 112f).toInt()   // a column through the cover: the cover's right edge is title.left - 16 dp (32 px)
        var firstMagenta = -1
        for (y in 0 until minOf(bmp.height, 1200)) {
            val c = bmp.getPixel(cx, y)
            if (android.graphics.Color.red(c) > 200 && android.graphics.Color.green(c) < 60 && android.graphics.Color.blue(c) > 200) { firstMagenta = y; break }
        }
        assertTrue("no magenta cover pixel found in column $cx", firstMagenta >= 0)
        val coverTop = firstMagenta - 2f   // the 1 dp (2 px) border sits over the cover's first rows
        val titleTop = title.boundsInRoot.top
        println("COVER_TOP_REPORT coverTop=$coverTop (first magenta row $firstMagenta) titleTop=$titleTop")
        assertTrue("cover top $coverTop must equal the title top $titleTop within 1 px", kotlin.math.abs(coverTop - titleTop) <= 1f)
        val layouts = mutableListOf<TextLayoutResult>()
        title.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        assertTrue("title wraps", layouts.single().lineCount > 1)
    }

    /**
     * TA1: the all-tags card with a long composer and record label so Charta tag rows wrap; asserts those rows wrap onto more than
     *   one line and none is truncated.
     * TA2: a long Charta tag shares whole, wrapped, never cut off.  TA3: lock I2 (no truncated row). BITE: maxLines/Ellipsis on a tag row.
     */
    @Test
    fun wrappedChartaTagRowsWrapWhole() {
        setReduceMotion(false)
        val longComposer = "Erik Satie, Claude Debussy, Maurice Ravel, Gabriel Faure and Francis Poulenc"
        val longLabel = "Philips Classics International Recordings Limited"
        val prov = ShareFixtures.FULL_PROVENANCE.copy(composer = longComposer, recordLabel = longLabel)
        val request = ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP, provenance = prov)
        rule.setContent { ShareCardUnderTest(ShareFixtures.Kind.USB_ALL_DSP, request) }
        rule.waitForIdle()
        assertEquals("truncated rows", emptyList<String>(), TextTruncationProbe.truncatedRows(rule))
        val tagNodes = TextTruncationProbe.textNodes(rule).filter {
            val t = TextTruncationProbe.textOf(it); t.contains(longComposer) || t.contains(longLabel)
        }
        assertEquals("the two long tag rows are found", 2, tagNodes.size)
        var wrapped = 0
        for (node in tagNodes) {
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            if (layouts.single().lineCount > 1) wrapped++
        }
        assertEquals("both long tag rows wrap onto more than one line", 2, wrapped)
        println("TAG_WRAP_REPORT wrapped=$wrapped")
    }
}
