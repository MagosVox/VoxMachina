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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.voxmachinaaudio.player.share.PixelRecordingPdfDocument.CanvasCall
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.CogMetalRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Rite of the Kindred Seal G2 and Amendment B (the look and the gear train): the page-level proofs of G2.2, G2.3, G2.4, G2.5
 * and invariants G-I1, I3, I4.
 *
 * TA1 (what tested), through the production `renderToPdf` under [PixelRecordingPdfDocument] (bitmap-backed pages, whose canvas
 *   logs the renderer's own calls; it proves pixels and geometry, not the real PDF canvas, which the G8 witnesses):
 *   (1) G-I1: on the smallest card's pages, on a full 5760 px page and on a hard-cut page, the frame's hairline bars, the four
 *   filigree marks, the content clip and the footer numeral are pairwise disjoint and inside the page, no page is taller than
 *   5760 px, and no content ink reaches the columns the side bars occupy.
 *   (2) the gear train runs on across the card: the rows either side of every page join (outside the frame, where only the
 *   train is drawn) change no more than neighbouring rows do; no two pages of a multi-page card show the same backdrop pixels;
 *   and each page draws ground, then train, then content, then chrome.
 *   (3) G2.3: a metal paint that throws (an exception or an OutOfMemoryError) strikes every page plain on matte black with no
 *   train draw; a CancellationException propagates and yields no page; a supplied metal is released when `renderToPdf` returns.
 *   (4) panels: on the composed card laid on a transparent bitmap, no reported break candidate has panel fill on both rows that
 *   straddle it; the detector is proven on a known mid-panel row; a laurel with priors reports no candidate inside it.
 * TA2 (user-observable): every page of a sealed card is a stretch of one gear train on black, joining its neighbours, under
 *   text that no hairline, clip or page numeral crosses, and no page break slices a panel through its middle; a Wheel that
 *   cannot be made leaves plain black pages, not a failed seal.
 * TA3 (semantics): lock G2.2, G2.3, G2.4, G2.5, G-I1 (campaign doc 6) and Amendment B (13). BITE: a frame inset smaller than the
 *   clip, a numeral inside the clip, a train repeated per page (identical page regions) or broken at a join, a train drawn after
 *   the content, a catch that swallows cancellation or leaves the metal unreleased, a plain path that still draws the train, or
 *   a break hint inside a panel each fail one assertion below; the panel detector's control row proves the probe sees panels.
 * The tower fixture is rendered once per test; every test stays under 30 s alone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w1080dp-h8000dp-xxhdpi", shadows = [PixelRecordingPdfDocument::class])
class SanctumShareKindredG2Test {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    // ── fixtures ──

    private fun stats(laurels: List<String>, priors: List<List<SanctumShareSnapshot.PriorRank>> = emptyList(), rich: Boolean = true) =
        SanctumShareSnapshot.Stats(
            audibleHours = 12.5, daysKindled = 9, tracksHeardWhole = 31,
            calendarStreakBest = 4, bpStreakCurrent = 2, bpStreakBest = 3,
            formatRows = if (rich) listOf(SanctumShareSnapshot.HistogramRow("FLAC", 10.0, 80.0)) else emptyList(),
            fidelityRows = if (rich) listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 10.0, 80.0)) else emptyList(),
            hardware = if (rich) listOf(SanctumShareSnapshot.DacEntry(name = "Topping E50", hours = 10.0, laurels = emptyList())) else emptyList(),
            topAlbums = if (rich) listOf("Music for Airports") else emptyList(),
            topArtists = if (rich) listOf("Brian Eno") else emptyList(),
            topTracks = if (rich) listOf("Lichen") else emptyList(),
            laurels = laurels,
            laurelPriorRanks = priors,
        )

    private fun snap(stats: SanctumShareSnapshot.Stats) = SanctumShareSnapshot(name = "Marti", issued = 1716307200L, stats = stats)

    private fun priorList(n: Int) = List(n) { SanctumShareSnapshot.PriorRank("Acolyte of the Long Vigil $it", 1_700_000_000_000L + it) }

    /** The smallest card: no section but the Vigil; one page. */
    private val minimal get() = snap(stats(laurels = emptyList(), rich = false))

    /**
     * One laurel whose priors alone exceed a page stride (one unbreakable unit taller than a page: hard-cut as today), among
     * ordinary laurels; the cut yields full 5760 px pages and a short page after.
     */
    private val tower get() = snap(
        stats(
            laurels = listOf("Magister of the Long Vigil", "Acolyte of the Unhastened") + List(3) { "Keeper of Catalog $it" },
            priors = listOf(priorList(90), priorList(2)) + List(3) { emptyList() },
        ),
    )

    // ── harness ──

    private var contentSet = false
    private fun ensureContent() { if (!contentSet) { rule.setContent { Box {} }; contentSet = true } }

    private fun <T> onWorker(block: suspend () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val worker = thread {
            try { result.set(runBlocking { block() }) } catch (t: Throwable) { error.set(t) }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (worker.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
        error.get()?.let { throw it }
        return result.get() ?: throw AssertionError("the render did not finish within 25 s")
    }

    /** What a test keeps of a finished page: its size, the renderer's canvas calls and the strips it compares (never the page). */
    private class Page(
        val index: Int,
        val width: Int,
        val height: Int,
        val calls: List<CanvasCall>,
        val left: IntArray,       // columns 0 until STRIP_W of rows 0 until leftRows
        val leftRows: Int,
        val top: IntArray,        // rows 0 until topRows, full width
        val topRows: Int,
        val bottomLeft: IntArray, // columns 0 until STRIP_W of the lowest STRIP_W rows
        val bottom: IntArray,     // the lowest bottomRows rows, full width
        val bottomRows: Int,
    )


    /** [metal] is the renderer seam (wheelMetal): the cog metal for the train, or a failure standing in for it. */
    private fun renderPages(snapshot: SanctumShareSnapshot, metal: (suspend (Float) -> CogMetal)? = null): List<Page> {
        val pages = java.util.Collections.synchronizedList(ArrayList<Page>())
        PixelRecordingPdfDocument.reset(keep = false)
        PixelRecordingPdfDocument.pageHook = { index, bmp, calls ->
            val w = bmp.width
            val h = bmp.height
            val leftRows = minOf(h, STRIP_ROWS)
            val left = IntArray(STRIP_W * leftRows).also { bmp.getPixels(it, 0, STRIP_W, 0, 0, STRIP_W, leftRows) }
            val topRows = minOf(h, STRIP_W)
            val top = IntArray(w * topRows).also { bmp.getPixels(it, 0, w, 0, 0, w, topRows) }
            val bottomRows = minOf(h, STRIP_W)
            val bottomLeft = IntArray(STRIP_W * bottomRows).also { bmp.getPixels(it, 0, STRIP_W, 0, h - bottomRows, STRIP_W, bottomRows) }
            val bottom = IntArray(w * bottomRows).also { bmp.getPixels(it, 0, w, 0, h - bottomRows, w, bottomRows) }
            pages.add(Page(index, w, h, calls.toList(), left, leftRows, top, topRows, bottomLeft, bottom, bottomRows))
        }
        ensureContent()
        val activity = rule.activity
        try {
            onWorker { if (metal == null) SanctumShareRenderer.renderToPdf(activity, snapshot) else SanctumShareRenderer.renderToPdf(activity, snapshot, wheelMetal = metal) }
        } finally {
            PixelRecordingPdfDocument.pageHook = null
        }
        assertEquals("every finished page reached the hook", PixelRecordingPdfDocument.pageHeights.size, pages.size)
        return pages.sortedBy { it.index }
    }

    // ── a page's geometry, read from the renderer's own calls ──

    private class Geo(val page: Page) {
        private val calls = page.calls
        /** The renderer's content clip: the last full-width, symmetric, inset clip the very next call translates under (the train's gear windows come before it). */
        val clipIndex: Int = calls.indices.lastOrNull { i ->
            val c = calls[i] as? CanvasCall.Clip
            c != null && calls.getOrNull(i + 1) is CanvasCall.Translate && c.rect.left <= 0f && c.rect.right >= page.width.toFloat() &&
                c.rect.top > 0f && kotlin.math.abs(c.rect.top - (page.height - c.rect.bottom)) < 0.5f
        } ?: -1
        val contentClip: RectF? = (calls.getOrNull(clipIndex) as? CanvasCall.Clip)?.rect
        val translate: CanvasCall.Translate? = calls.getOrNull(clipIndex + 1) as? CanvasCall.Translate

        /** Index of the restore that closes the content clip's save (calls.size when it never closes). */
        val contentEnd: Int = run {
            if (clipIndex < 0) return@run -1
            val d = calls[clipIndex].depth
            (clipIndex + 1 until calls.size).firstOrNull { calls[it] is CanvasCall.Restore && calls[it].depth < d } ?: calls.size
        }

        /** The frame and footer: only what is drawn after the content phase closes (the train, drawn before it, holds stroked shapes too). */
        private val frameCalls: List<CanvasCall> = if (clipIndex < 0) calls else calls.drop(contentEnd + 1)

        /** The train: every draw the renderer made between the ground and the content clip, and every gear window's own clip. */
        val trainCalls: List<Pair<Int, CanvasCall>> = if (clipIndex < 0) emptyList() else calls.withIndex()
            .filter { (i, c) -> i < clipIndex && (c is CanvasCall.Image || c is CanvasCall.Clip || c is CanvasCall.Text || (c is CanvasCall.Shape && !isGroundCall(c))) }
            .map { it.index to it.value }

        /** Index of the full-page ground fill (the first call of the page), or -1. */
        val groundIndex: Int = calls.indexOfFirst { isGroundCall(it) }

        private fun isGroundCall(c: CanvasCall) = c is CanvasCall.Shape && !c.stroke && c.kind == "rect" &&
            c.bounds.width() >= page.width * 0.9f && c.bounds.height() >= page.height * 0.9f

        private val w = page.width.toFloat()
        private val h = page.height.toFloat()

        /** The frame's hairline segments, each inflated by half its stroke: stroked shapes and lines of the chrome. */
        val hairline: List<RectF> = frameCalls.filterIsInstance<CanvasCall.Shape>()
            .filter { !isGroundCall(it) && (it.stroke || it.kind == "line") }
            .flatMap { s ->
                val half = maxOf(s.strokeWidth, 1f) / 2f
                val b = s.bounds
                if (s.kind == "path" && b.width() >= w * 0.5f && b.height() >= h * 0.5f) {
                    // The frame is one path of four segments (the canvas log keeps a path's bounds only): its four edge bars.
                    listOf(
                        RectF(b.left - half, b.top - half, b.right + half, b.top + half),
                        RectF(b.left - half, b.bottom - half, b.right + half, b.bottom + half),
                        RectF(b.left - half, b.top - half, b.left + half, b.bottom + half),
                        RectF(b.right - half, b.top - half, b.right + half, b.bottom + half),
                    )
                } else listOf(RectF(b.left - half, b.top - half, b.right + half, b.bottom + half))
            }

        /** The frame's top and bottom bars; the side bars run beside the full-width clip (see [assertDisjoint]). */
        val horizontalBars: List<RectF> get() = hairline.filter { it.width() >= it.height() }

        /** The frame's side bars. */
        val verticalBars: List<RectF> get() = hairline.filter { it.width() < it.height() }

        /** The filigree marks in the corner gaps: short text runs of the chrome that are not the numeral. */
        val marks: List<RectF> = frameCalls.filterIsInstance<CanvasCall.Text>().filter { !it.text.contains('/') }.map { it.bounds }

        /** The footer numeral: the chrome's text run holding the "n / N" slash. */
        val numeral: RectF? = frameCalls.filterIsInstance<CanvasCall.Text>().firstOrNull { it.text.contains('/') }?.bounds


        /** The pixel bounds of the frame band: the outermost edge of every hairline segment. */
        val frameOuter: RectF? = hairline.takeIf { it.isNotEmpty() }?.let { segs ->
            RectF(segs.minOf { it.left }, segs.minOf { it.top }, segs.maxOf { it.right }, segs.maxOf { it.bottom })
        }
    }

    private fun intersects(a: RectF, b: RectF) = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    /** G-I1 on one page: hairline, content clip and numeral are present, inside the page and pairwise disjoint. */
    private fun assertDisjoint(page: Page, where: String) {
        val g = Geo(page)
        val tag = "$where page ${page.index + 1} (${page.width}x${page.height})"
        val bounds = RectF(0f, 0f, page.width.toFloat(), page.height.toFloat())
        val clip = checkNotNull(g.contentClip) { "$tag: the renderer's content clip (a clip then a translate) was not found" }
        val numeral = checkNotNull(g.numeral) { "$tag: the footer numeral (a text run with '/') was not drawn outside the content" }
        assertTrue("$tag: the frame's hairline is drawn (segments: ${g.hairline.size})", g.hairline.isNotEmpty())
        assertTrue("$tag: page is at most 5760 px", page.height <= PAGE_CEILING)
        assertTrue("$tag: the content clip lies inside the page ($clip)", bounds.contains(clip))
        assertTrue("$tag: the numeral lies inside the page ($numeral)", bounds.contains(numeral))
        assertEquals("$tag: the frame's four edge bars", 4, g.hairline.size)
        g.hairline.forEachIndexed { i, seg ->
            assertTrue("$tag: hairline segment $i lies inside the page ($seg)", bounds.contains(seg))
            assertFalse("$tag: hairline segment $i $seg crosses the footer numeral $numeral", intersects(seg, numeral))
        }
        // The clip spans the page's full width, so it runs beside the side bars: those are proven by the content-ink margin
        // test (no content ink in the columns the side bars occupy). The top and bottom bars and the marks must not meet it.
        g.horizontalBars.forEach { assertFalse("$tag: hairline bar $it crosses the content clip $clip", intersects(it, clip)) }
        assertEquals("$tag: four filigree marks", 4, g.marks.size)
        g.marks.forEach {
            assertFalse("$tag: filigree mark $it crosses the content clip $clip", intersects(it, clip))
            assertFalse("$tag: filigree mark $it crosses the footer numeral $numeral", intersects(it, numeral))
        }
        g.verticalBars.forEach { assertTrue("$tag: side bar $it lies within the ink-free margin of $SIDE_INK_FREE_PX px", it.right <= SIDE_INK_FREE_PX + 0.5f || it.left >= page.width - SIDE_INK_FREE_PX - 0.5f) }
        assertFalse("$tag: the footer numeral $numeral crosses the content clip $clip", intersects(numeral, clip))
        assertTrue("$tag: the numeral stands below the content clip (numeral $numeral, clip $clip)", numeral.top >= clip.bottom)
    }

    // ── (1) G-I1 ──

    @Test
    fun theHairlineTheContentClipAndTheNumeralAreDisjointOnTheSmallestCardsPage() {
        val pages = renderPages(minimal)
        assertTrue("the smallest card runs over ${pages.size} pages (heights ${pages.map { it.height }})", pages.isNotEmpty())
        pages.forEach { assertDisjoint(it, "smallest card") }
    }

    @Test
    fun theHairlineTheContentClipAndTheNumeralAreDisjointOnAFullPageAndAHardCutPage() {
        val pages = renderPages(tower)
        val heights = pages.map { it.height }
        assertTrue("the tower runs over several pages (heights $heights)", pages.size >= 3)
        val full = pages.filter { it.height == PAGE_CEILING }
        assertTrue("a full 5760 px page is produced, the hard cut (heights $heights)", full.isNotEmpty())
        pages.forEach { assertDisjoint(it, "tower") }
        // The hard-cut page's content clip is the whole stride: it is the tallest clip of the card, and the page after it still
        // carries content (nothing lost across the slices, I3): the next page's translate picks up where this clip ended.
        val g = pages.map { Geo(it) }
        for (i in 0 until pages.size - 1) {
            if (pages[i].height != PAGE_CEILING) continue
            val thisEnd = g[i].translate!!.dy.let { -it + g[i].contentClip!!.bottom }   // layer Y the page's clip bottom shows
            val nextStart = -g[i + 1].translate!!.dy + g[i + 1].contentClip!!.top       // layer Y the next page's clip top shows
            assertEquals("page ${i + 1} to ${i + 2}: no content row is lost or repeated at the cut", thisEnd, nextStart, 0.5f)
        }
    }

    // ── (2) Amendment B: one gear train down the card, continuous across page joins ──

    /** Sum of absolute channel differences between two equal-length pixel rows. */
    private fun rowDiff(a: IntArray, aOff: Int, b: IntArray, bOff: Int, n: Int): Long {
        var s = 0L
        for (i in 0 until n) {
            val p = a[aOff + i]; val q = b[bOff + i]
            s += kotlin.math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF)) + kotlin.math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF)) + kotlin.math.abs((p and 0xFF) - (q and 0xFF))
        }
        return s
    }

    @Test
    fun theTrainIsContinuousAcrossEveryPageJoin() {
        val pages = renderPages(tower)
        assertTrue("several pages (heights ${pages.map { it.height }})", pages.size >= 3)
        // The pages stack: page i+1 top row sits directly under page i last row in the card stacked coordinates. Both rows lie
        // outside the frame (the bottom band below the frame bottom bar, the top band above its top bar), where the content never
        // reaches, so what they hold is the train alone. A continuous train changes across the join no more than it does between
        // two neighbouring rows inside either band.
        val colours = HashSet<Int>()
        for (i in 0 until pages.size - 1) {
            val a = pages[i]; val b = pages[i + 1]
            val w = a.width
            val last = (a.bottomRows - 1) * w
            val prev = (a.bottomRows - 2) * w
            val seam = rowDiff(a.bottom, last, b.top, 0, w)
            val inA = rowDiff(a.bottom, prev, a.bottom, last, w)
            val inB = rowDiff(b.top, 0, b.top, w, w)
            // Allow the larger neighbour step doubled, plus slack for antialiasing (3 channels * 255 * 8 px).
            val allowed = 2 * maxOf(inA, inB) + 3L * 255 * 8
            assertTrue("join ${i + 1}|${i + 2}: seam row difference $seam exceeds twice the larger in-band step ($inA, $inB)", seam <= allowed)
            for (x in 0 until w step 7) { colours.add(a.bottom[last + x]); colours.add(b.top[x]) }
        }
        assertTrue("the join rows are not vacuous: they hold ${colours.size} distinct colours (need > 3)", colours.size > 3)
    }

    @Test
    fun noTwoPagesOfAMultiPageCardShowTheSameBackdropRegion() {
        val pages = renderPages(tower)
        assertTrue("several pages (heights ${pages.map { it.height }})", pages.size >= 3)
        val geos = pages.map { Geo(it) }
        val frameLeft = geos.minOf { it.frameOuter!!.left }.toInt() - 2
        val frameTop = geos.minOf { it.frameOuter!!.top }.toInt() - 2
        assertTrue("margins", frameLeft in 4..STRIP_W && frameTop in 4..STRIP_W)
        // Each page backdrop region: the content-free pixels outside the frame (the left strip, the top band).
        fun differs(p: Page, q: Page): Boolean {
            val rows = minOf(p.leftRows, q.leftRows)
            for (y in 0 until rows) for (x in 0 until frameLeft) if (p.left[y * STRIP_W + x] != q.left[y * STRIP_W + x]) return true
            for (y in 0 until minOf(frameTop, p.topRows, q.topRows)) for (x in 0 until p.width) if (p.top[y * p.width + x] != q.top[y * q.width + x]) return true
            return false
        }
        for (i in pages.indices) for (j in i + 1 until pages.size) {
            assertTrue("pages ${i + 1} and ${j + 1} show identical backdrop pixels (the train repeats instead of running on)", differs(pages[i], pages[j]))
        }
    }

    @Test
    fun theDrawOrderIsGroundThenTrainThenContentThenChromeOnEveryPage() {
        val pages = renderPages(tower)
        for (p in pages) {
            val g = Geo(p)
            val tag = "page ${p.index + 1}"
            assertTrue("$tag: the content clip was found", g.clipIndex >= 0)
            assertEquals("$tag: the full-page ground is the page first call", 0, g.groundIndex)
            assertTrue("$tag: the train draws at least one gear window or shape between the ground and the content (calls ${g.trainCalls.size})", g.trainCalls.isNotEmpty())
            assertTrue("$tag: every train call follows the ground and precedes the content clip", g.trainCalls.all { it.first > g.groundIndex && it.first < g.clipIndex })
            val numeralIdx = p.calls.indices.first { it > g.contentEnd && p.calls[it].let { c -> c is CanvasCall.Text && c.text.contains('/') } }
            assertTrue("$tag: the footer numeral comes after the content phase (call $numeralIdx, content ends ${g.contentEnd})", numeralIdx > g.contentEnd)
            assertTrue("$tag: the frame path comes after the content phase", p.calls.indices.any { it > g.contentEnd && p.calls[it].let { c -> c is CanvasCall.Shape && c.kind == "path" } })
        }
    }

    // ── (3) panels ──

    private class Probe(val breaks: Map<Int, Int>, val pairs: Map<Int, Pair<IntArray, IntArray>>, val controlRows: Pair<IntArray, IntArray>?, val total: Int, val marginInk: Int)

    private fun isFill(c: Int): Boolean {
        val a = c ushr 24
        return a in 120..235 && ((c shr 16) and 0xFF) <= 64 && ((c shr 8) and 0xFF) <= 64 && (c and 0xFF) <= 64
    }

    private fun insidePanel(above: IntArray, below: IntArray): Boolean {
        for (x in above.indices) if (isFill(above[x]) && isFill(below[x])) return true
        return false
    }

    /** Composes [snapshot] on a transparent bitmap and lifts the two rows straddling every reported candidate (banded draws). */
    private fun probe(snapshot: SanctumShareSnapshot): Probe {
        ensureContent()
        val activity = rule.activity
        val breaks = HashMap<Int, Int>()
        val reporter: BreakPointReporter = { i, y -> breaks[i] = y }
        return onWorker {
            SanctumShareRenderer.composeOffscreen(
                context = activity,
                widthPx = CARD_WIDTH_PX,
                density = Density(density = CARD_DENSITY, fontScale = CARD_FONT_SCALE),
                content = { SanctumShareCard(snapshot = snapshot, breakPointReporter = reporter) },
            ) { view, width, height ->
                val ys = breaks.values.filter { it in 1 until height }.distinct().sorted()
                val pairs = HashMap<Int, Pair<IntArray, IntArray>>()
                var control: Pair<IntArray, IntArray>? = null
                var ink = 0
                val rowBuf = IntArray(width)
                val band = Bitmap.createBitmap(width, BAND, Bitmap.Config.ARGB_8888)
                try {
                    var top = 0
                    while (top < height) {
                        band.eraseColor(0)
                        val canvas = Canvas(band)
                        canvas.translate(0f, -top.toFloat())
                        view.draw(canvas)
                        val lastRow = minOf(BAND, height - top)
                        for (y in ys) if (y - 1 >= top && y < top + lastRow) {
                            val a = IntArray(width).also { band.getPixels(it, 0, width, 0, y - 1 - top, width, 1) }
                            val b = IntArray(width).also { band.getPixels(it, 0, width, 0, y - top, width, 1) }
                            pairs[y] = a to b
                        }
                        if (control == null) {
                            // A known mid-panel row pair: the first two adjacent rows of this band with fill on both.
                            var prev = IntArray(width).also { band.getPixels(it, 0, width, 0, 0, width, 1) }
                            for (r in 1 until lastRow) {
                                val cur = IntArray(width).also { band.getPixels(it, 0, width, 0, r, width, 1) }
                                if (insidePanel(prev, cur)) { control = prev to cur; break }
                                prev = cur
                            }
                        }
                        for (r in 0 until lastRow) {
                            band.getPixels(rowBuf, 0, width, 0, r, width, 1)
                            for (x in 0 until SIDE_INK_FREE_PX) { if ((rowBuf[x] ushr 24) != 0 || (rowBuf[width - 1 - x] ushr 24) != 0) ink++ }
                        }
                        top += BAND - 1
                    }
                } finally { band.recycle() }
                Probe(HashMap(breaks), pairs, control, height, ink)
            }
        }
    }

    private fun fullCardSnapshot() = snap(
        SanctumShareSnapshot.Stats(
            audibleHours = 4200.0, daysKindled = 1847, tracksHeardWhole = 58420, calendarStreakBest = 365, bpStreakCurrent = 42, bpStreakBest = 180,
            formatRows = listOf("FLAC", "DSD", "WAV").map { SanctumShareSnapshot.HistogramRow(it, 100.0, 30.0) },
            fidelityRows = listOf("Bit Perfect", "Source Matching").map { SanctumShareSnapshot.HistogramRow(it, 100.0, 40.0) },
            hardware = List(3) { d ->
                SanctumShareSnapshot.DacEntry(
                    name = "DAC $d", hours = 100.0 - d,
                    laurels = listOf("Hallowed Vessel", "Tiered Service Title", "Native Wire"),
                    laurelPriorRanks = listOf(emptyList(), priorList(3), emptyList()),
                )
            },
            topAlbums = listOf("A1", "A2"), topArtists = listOf("B1", "B2"), topTracks = listOf("T1", "T2"),
            laurels = List(5) { "Magister of the Long Vigil $it" },
            laurelPriorRanks = List(5) { priorList(3) },
        ),
    )

    @Test
    fun noBreakCandidateFallsInsideAPanel() {
        val p = probe(fullCardSnapshot())
        val control = checkNotNull(p.controlRows) { "no panel fill was found anywhere on the transparent card: the root is not transparent or the panels are absent" }
        assertTrue("the detector sees a known mid-panel row pair as inside a panel (control)", insidePanel(control.first, control.second))
        assertTrue("candidates were reported and read (${p.breaks.size} reported, ${p.pairs.size} read)", p.pairs.size >= 10)
        val inside = p.pairs.filter { (_, rows) -> insidePanel(rows.first, rows.second) }.keys.sorted()
        assertTrue("break candidates inside a panel, at Y=$inside (every candidate must sit between panels)", inside.isEmpty())
        assertEquals("G-I1: no content ink in the ${SIDE_INK_FREE_PX} px columns each side where the frame's side bars run", 0, p.marginInk)
    }

    @Test
    fun aLaurelWithPriorsIsOneUnitAndReportsNoCandidateInsideIt() {
        val laurels = List(4) { "Magister of the Long Vigil $it" }
        val p = probe(snap(stats(laurels = laurels, priors = List(4) { priorList(3) })))
        val ys = List(3) { checkNotNull(p.breaks[ShareBreakHints.laurel(it + 1)]) { "no break hint reported before laurel ${it + 1} (reported ${p.breaks.keys.sorted()})" } }
        assertTrue("the laurels stand in order down the card ($ys)", ys.zipWithNext().all { (a, b) -> a < b })
        val all = p.breaks.values.sorted()
        for (i in 0 until 2) {
            val between = all.filter { it > ys[i] && it < ys[i + 1] }
            assertTrue("laurel ${i + 1} (Y ${ys[i]}..${ys[i + 1]}, with 3 priors) holds candidates at $between", between.isEmpty())
        }
        val laurelKeys = p.breaks.keys.filter { it in ShareBreakHints.LAUREL_BASE until ShareBreakHints.DAC_BASE }
        assertEquals("one hint per laurel and none for its priors", (1 until 4).map { ShareBreakHints.laurel(it) }, laurelKeys.sorted())
        // A prior rank adds height inside the unit: the block is taller than a bare laurel's.
        val bare = probe(snap(stats(laurels = laurels, priors = emptyList())))
        val bareY = List(3) { checkNotNull(bare.breaks[ShareBreakHints.laurel(it + 1)]) }
        assertTrue("the laurel's priors stand inside its block (with priors ${ys[1] - ys[0]} px, bare ${bareY[1] - bareY[0]} px)", ys[1] - ys[0] > bareY[1] - bareY[0])
        val inside = p.pairs.filter { (_, rows) -> insidePanel(rows.first, rows.second) }.keys.sorted()
        assertTrue("no candidate of the laurel card sits inside a panel (Y=$inside)", inside.isEmpty())
    }

    // ── G2.3 failure through the renderer metal seam ──

    private val matteBlack = 0xFF050505.toInt()

    /** Every outside-the-frame pixel of every page (left strip, top band) equals [colour] exactly. */
    private fun assertOutsideFrameIs(pages: List<Page>, colour: Int, what: String) {
        val geos = pages.map { Geo(it) }
        val frameLeft = geos.minOf { it.frameOuter!!.left }.toInt() - 2
        val frameTop = geos.minOf { it.frameOuter!!.top }.toInt() - 2
        assertTrue("the frame leaves a margin (left $frameLeft, top $frameTop)", frameLeft in 4..STRIP_W && frameTop in 4..STRIP_W)
        for (p in pages) {
            var bad = 0
            var first = 0
            // The filigree marks sit on the frame corners and may reach outside it: they are frame, not backdrop.
            val marks = Geo(p).marks.map { RectF(it.left - 8, it.top - 8, it.right + 8, it.bottom + 8) }
            fun onMark(x: Int, y: Int) = marks.any { it.contains(x.toFloat(), y.toFloat()) }
            for (y in 0 until p.leftRows) for (x in 0 until frameLeft) { val c = p.left[y * STRIP_W + x]; if (c != colour && !onMark(x, y)) { bad++; first = c } }
            for (y in 0 until minOf(frameTop, p.topRows)) for (x in 0 until p.width) { val c = p.top[y * p.width + x]; if (c != colour && !onMark(x, y)) { bad++; first = c } }
            assertEquals("$what: page ${p.index + 1} outside-frame pixels not #%08X (one is #%08X)".format(colour, first), 0, bad)
        }
    }

    private fun assertPlain(pages: List<Page>, what: String) {
        assertTrue("$what: pages were struck (${pages.size})", pages.isNotEmpty())
        pages.forEach { p ->
            val g = Geo(p)
            assertTrue("$what: page ${p.index + 1} draws no train between the ground and the content (${g.trainCalls.map { it.second }.take(3)})", g.trainCalls.isEmpty())
            assertDisjoint(p, "$what plain")
        }
        assertOutsideFrameIs(pages, matteBlack, what)
    }

    @Test
    fun aFailedMetalPaintStillStrikesEveryPagePlainOnMatteBlack() {
        val normal = renderPages(minimal).size
        for (failure in listOf<Throwable>(IllegalStateException("the cog metal could not be painted"), OutOfMemoryError("the cog metal is too large"))) {
            val pages = renderPages(minimal) { throw failure }
            assertEquals("the same pages are struck as with the train after a ${failure::class.simpleName}", normal, pages.size)
            assertPlain(pages, "${failure::class.simpleName} metal")
        }
    }

    @Test
    fun aCancellationFromTheMetalPropagatesAndYieldsNoPdf() {
        val ce = CancellationException("the view model was cleared")
        try {
            renderPages(minimal) { throw ce }
            fail("renderToPdf returned a PDF after the metal was cancelled")
        } catch (e: CancellationException) {
            assertTrue("the metal's own CancellationException propagates (got $e)", e === ce || e.cause === ce || e.message == ce.message)
        }
        assertTrue("no page was struck after the cancellation", PixelRecordingPdfDocument.pageHeights.isEmpty())
    }

    @Test
    fun theCogMetalIsReleasedWhenRenderToPdfReturns() {
        var seen: CogMetal? = null
        val pages = renderPages(minimal) { long -> CogMetalRenderer.render(long / 8f).also { seen = it } }
        assertTrue("pages were struck with the supplied metal", pages.isNotEmpty() && Geo(pages.first()).trainCalls.isNotEmpty())
        assertTrue("the metal the seam returned is released once renderToPdf returns", checkNotNull(seen).released)
    }


    private companion object {
        const val PAGE_CEILING = 1920 * 3
        const val STRIP_W = 160
        const val STRIP_ROWS = 1500
        const val BAND = 1600

        /** The hairline's inner edge (132 px outer + 6 px stroke): no card content may reach the columns the side bars occupy. */
        const val SIDE_INK_FREE_PX = 138
    }
}
