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
import android.graphics.BitmapFactory
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.voxmachinaaudio.player.R
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Rite of the Kindred Seal, Amendment A (the signature retired): the proof of A.4 and invariants N1, N3, N4, N5.
 *
 * TA1 (what tested): (a) the Play QR cropped from a page the production `renderToPdf` finishes (the last page standing alone,
 *   and a last page shared with content) decodes, by `ShareWitnessQrScanTest`'s
 *   gold-on-black recipe, to the Play listing URL; the crop is 720 px square and its horizontal centre is the card's centre
 *   (N3). (b) `renderToPdf` on a snapshot with no key anywhere returns bytes (N1), and the renderer's source reads no key
 *   and no `BuildConfig`. (c) The composed card's every text carries no verifier URL, no `sig:`, no `EDITION`, no
 *   `WITNESSED` header (N5), and does carry the "GOOGLE PLAY" caption and the STRUCK stamp. (d) A break candidate numbered
 *   5 is reported on a minimal card and on a card with every section (N4).
 * TA2 (user-observable): the listener's card ends on a Play QR a phone can scan, centred, with no verifier line or
 *   signature fragment on it, and striking a card needs no key.
 * TA3 (semantics): lock A.3 (N1, N3, N4, N5), A.4. BITE: a QR drawn off-centre, at another size, or decoding to anything but
 *   the listing fails (a); a renderer that reads a key or `BuildConfig` fails (b); a revived `sig:` / verifier / EDITION /
 *   WITNESSED line fails (c); a gated or dropped `BetweenSections(breakIndex = 5)` fails (d). The harness is proven by the
 *   positive control (the 720 px asset decodes with the same recipe) and by the page crop being found.
 * Under Robolectric the PDF writer is replaced by [PixelRecordingPdfDocument]; its "PDF" is a 64-byte SHA-256 hex digest of
 * every page's pixels, so (b) asserts those bytes (a real device writes `%PDF`); the key-free path is pinned by the source read.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w1080dp-h8000dp-xxhdpi", shadows = [PixelRecordingPdfDocument::class])
class SanctumShareKindredAmendmentATest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val listing = "https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player"

    private fun stats(laurels: List<String> = emptyList(), rich: Boolean = false) = SanctumShareSnapshot.Stats(
        audibleHours = 12.5,
        daysKindled = 9,
        tracksHeardWhole = 31,
        calendarStreakBest = 4,
        bpStreakCurrent = 2,
        bpStreakBest = 3,
        formatRows = if (rich) listOf(SanctumShareSnapshot.HistogramRow("FLAC", 10.0, 80.0)) else emptyList(),
        fidelityRows = if (rich) listOf(SanctumShareSnapshot.HistogramRow("Bit Perfect", 10.0, 80.0)) else emptyList(),
        hardware = if (rich) listOf(SanctumShareSnapshot.DacEntry(name = "Topping E50", hours = 10.0, laurels = emptyList())) else emptyList(),
        topAlbums = if (rich) listOf("Music for Airports") else emptyList(),
        topArtists = if (rich) listOf("Brian Eno") else emptyList(),
        topTracks = if (rich) listOf("Lichen") else emptyList(),
        laurels = laurels,
    )

    private fun snapshot(rich: Boolean = false) = SanctumShareSnapshot(
        name = "Marti",
        issued = 1716307200L,
        stats = stats(laurels = if (rich) listOf("Magister of the Long Vigil") else emptyList(), rich = rich),
    )

    /** Runs [block] on a worker thread while this thread pumps the main looper (the Sanctum oracle test's harness). */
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

    // ── the QR recipe, as ShareWitnessQrScanTest's ──

    private fun isGold(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r > 90 && g > 80 && b < 120
    }

    private fun decode(qr: Bitmap): String? {
        val q = 40
        val w = qr.width + 2 * q
        val h = qr.height + 2 * q
        val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (isGold(qr.getPixel(x, y))) px[(q + y) * w + q + x] = 0xFF000000.toInt()
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, px)))
        return try {
            QRCodeReader().decode(bitmap, mapOf(DecodeHintType.TRY_HARDER to true)).text
        } catch (e: Exception) {
            null
        }
    }

    // ── N3: the Play QR on a page ──

    /** N3 on [page]: the Play QR's black field is 720 px square, centred on the page, and decodes to the listing. */
    private fun assertPlayQr(page: Bitmap, where: String) {
        // The asset's own field is pure black (0xFF000000); the card's ground is MatteBlack 0xFF050505.
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
        val row = IntArray(page.width)
        for (y in 0 until page.height) {
            page.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) if (row[x] == 0xFF000000.toInt()) {
                if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y
            }
        }
        assertTrue("$where: the Play QR's black field found", maxX >= 0)
        val crop = Bitmap.createBitmap(page, minX, minY, maxX - minX + 1, maxY - minY + 1)
        File(System.getProperty("java.io.tmpdir"), "sanctum_qr_crop.png").also { it.parentFile?.mkdirs() }
            .outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }

        // POSITIVE CONTROL: the 720 px asset itself decodes with this recipe, so a null below is the card's render.
        val asset = BitmapFactory.decodeResource(rule.activity.resources, R.drawable.share_qr_play)
        assertEquals("the recipe decodes the asset (positive control)", listing, decode(asset))

        assertEquals("$where: the Play QR is 720 px wide (240 dp at density 3, 1:1)", 720, crop.width)
        assertEquals("$where: the Play QR is square", crop.width, crop.height)
        val centre = (minX + maxX + 1) / 2.0
        assertTrue("$where: the Play QR is centred (centre $centre of ${page.width})", abs(centre - page.width / 2.0) <= 1.0)
        assertEquals("$where: the Play QR decodes to the Play listing", listing, decode(crop))
    }

    // ── (a) N3 on the renderer's own final page ──

    /** The break candidates (sorted Y) and the natural height of the composed card for [snap], from one offscreen compose. */
    private fun measure(snap: SanctumShareSnapshot): Pair<List<Int>, Int> {
        val activity = rule.activity
        val breaks = HashMap<Int, Int>()
        val reporter: BreakPointReporter = { idx, y -> breaks[idx] = y }
        return onWorker {
            SanctumShareRenderer.composeOffscreen(
                context = activity,
                widthPx = CARD_WIDTH_PX,
                density = Density(density = CARD_DENSITY, fontScale = CARD_FONT_SCALE),
                content = { SanctumShareCard(snapshot = snap, breakPointReporter = reporter) },
            ) { _, _, height -> breaks.values.sorted() to height }
        }
    }

    /** The renderer's greedy pagination (G2: a page holds 5760 - 2 * 228 = 5304 px of content, the content clip sitting 228 px from the top and the bottom): the Y each page starts at. */
    private fun pageStarts(breaks: List<Int>, total: Int): List<Int> {
        val capacity = 5760 - 2 * 228
        val starts = mutableListOf<Int>()
        var top = 0
        while (top < total) {
            starts.add(top)
            val maxEnd = (top + capacity).coerceAtMost(total)
            top = if (maxEnd >= total) total else breaks.lastOrNull { it in (top + 1)..maxEnd } ?: maxEnd
        }
        return starts
    }

    private fun withLaurels(k: Int) = SanctumShareSnapshot(
        name = "Marti",
        issued = 1716307200L,
        stats = stats(laurels = List(k) { "Magister of the Long Vigil" }),
    )

    /** The page-level run: the production `renderToPdf`, with the last finished page kept; returns it and every page's height. */
    private fun lastPageOf(snap: SanctumShareSnapshot): Pair<Bitmap, List<Int>> {
        PixelRecordingPdfDocument.reset(keep = true)
        val activity = rule.activity
        onWorker { SanctumShareRenderer.renderToPdf(activity, snap) }
        val page = checkNotNull(PixelRecordingPdfDocument.lastPage) { "the renderer finished no page" }
        return page to PixelRecordingPdfDocument.pageHeights.toList()
    }

    @Test
    fun thePlayQrOnTheShortLastPageStandingAloneIsCentred720pxAndDecodes() {
        rule.setContent { Box {} }
        // Laurel lines are equal in height, so growing the laurel list slides break 5 down the card; scan until the greedy
        // pagination starts its last page AT break 5 (the tail stands alone). The simulation is the renderer's own rule.
        var k = -1
        for (n in 0..40) {
            val (breaks, total) = measure(withLaurels(n))
            val y5 = breaks.last()
            if (pageStarts(breaks, total).let { it.size >= 2 && it.last() == y5 }) { k = n; break }
        }
        assertTrue("a laurel count parks the tail alone on the last page", k >= 0)
        val (page, heights) = lastPageOf(withLaurels(k))
        // The test's mirror of the paginator must agree with the renderer's own page count, so a drifted stride fails loudly here.
        measure(withLaurels(k)).let { (b, t) -> assertEquals("the simulated pagination matches the renderer (heights $heights)", pageStarts(b, t).size, heights.size) }
        assertTrue("more than one page (heights $heights)", heights.size >= 2)
        assertTrue("the last page is the short tail page (heights $heights)", heights.last() < 2_000)
        assertPlayQr(page, "short last page")
    }

    @Test
    fun thePlayQrOnAPageSharedWithContentIsCentred720pxAndDecodes() {
        rule.setContent { Box {} }
        val (page, heights) = lastPageOf(snapshot(rich = true))
        assertTrue("the last page carries content above the tail (heights $heights)", heights.last() > 2_000)
        assertPlayQr(page, "shared page")
    }

    // ── attesting variant 5 ──

    @Test
    fun attestingVariantFiveReadsThisSealAndNotTheSealBelow() {
        // The attesting paragraph picks variant Random(issued).nextInt(6); find an issued time that picks the fifth (index 4).
        val issued = (1L..1000L).first { kotlin.random.Random(it).nextInt(6) == 4 }
        composeCard(SanctumShareSnapshot(name = "Marti", issued = issued, stats = stats()))
        val text = allText()
        assertTrue("variant 5 reads 'This seal is not struck for ceremony alone.'", text.any { it.contains("This seal is not struck for ceremony alone.") })
        assertFalse("'The seal below' is gone", text.any { it.contains("The seal below") })
        val src = mainSource("SanctumShareCard.kt")
        assertTrue(src.contains("This seal is not struck for ceremony alone."))
        assertFalse(src.contains("The seal below"))
    }

    // ── (b) N1 ──

    @Test
    fun renderToPdfNeedsNoKeyAndReturnsBytes() {
        rule.setContent { Box {} }
        val activity = rule.activity
        val bytes = onWorker { SanctumShareRenderer.renderToPdf(activity, snapshot(rich = true)) }
        assertEquals("the recording PDF is a 64-byte SHA-256 hex digest of the pages", 64, bytes.size)
        assertTrue("the digest is hex", String(bytes).all { it in '0'..'9' || it in 'a'..'f' })

        val src = mainSource("SanctumShareRenderer.kt")
        assertFalse("the renderer reads no BuildConfig", src.contains("BuildConfig"))
        assertFalse("the renderer takes no key", src.contains("keyHex") || src.contains("SANCTUM_SHARE_KEY"))
        assertFalse("the signer is gone", src.contains("SanctumShareSigner"))
    }

    private fun mainSource(file: String): String {
        val root = listOf(File("app/src/main/java"), File("src/main/java")).first { it.isDirectory }
        return File(root, "com/voxmachinaaudio/player/share/$file").readText()
    }

    // ── (c) N5 and (d) N4 ──

    private fun composeCard(snapshot: SanctumShareSnapshot, reporter: BreakPointReporter? = null) {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(CARD_DENSITY, CARD_FONT_SCALE)) {
                Box(Modifier.requiredWidth(CARD_WIDTH_DP).wrapContentHeight(Alignment.Top, unbounded = true)) {
                    SanctumShareCard(snapshot = snapshot, breakPointReporter = reporter)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun allText(): List<String> =
        rule.onAllNodes(androidx.compose.ui.test.isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap { root ->
            fun walk(n: androidx.compose.ui.semantics.SemanticsNode): List<String> =
                (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + n.children.flatMap { walk(it) }
            walk(root)
        }

    @Test
    fun theComposedCardCarriesNoVerifierNoSigNoEditionNoWitnessedHeader() {
        composeCard(snapshot(rich = true))
        val text = allText()
        assertTrue("the card's text was read (${text.size} runs)", text.size > 20)
        assertTrue("the Play QR caption stands", text.contains("GOOGLE PLAY"))
        assertTrue("the STRUCK stamp closes the card", text.any { it.startsWith("STRUCK") })
        text.forEach { t ->
            assertFalse("no verifier URL in '$t'", t.contains("magosvox", ignoreCase = true) || t.contains("/verify", ignoreCase = true) || t.contains("https://"))
            assertFalse("no sig: line in '$t'", t.contains("sig:", ignoreCase = true))
            assertFalse("no EDITION in '$t'", t.contains("EDITION", ignoreCase = true))
        }
        // "THE WITNESSED AUDIBLE" is a real chapter; the cut header read exactly "WITNESSED".
        assertFalse("no WITNESSED header", text.any { it.trim() == "WITNESSED" })
    }

    private fun breaksSeen(rich: Boolean): Set<Int> {
        val seen = mutableSetOf<Int>()
        composeCard(snapshot(rich), reporter = { index, _ -> seen.add(index) })
        return seen
    }

    @Test
    fun aBreakCandidateFollowsTheLastSectionOfAMinimalCard() {
        val seen = breaksSeen(rich = false)
        assertTrue("break 5 reported (saw $seen)", 5 in seen)
    }

    @Test
    fun aBreakCandidateFollowsTheLastSectionOfACardWithEverySection() {
        val seen = breaksSeen(rich = true)
        assertTrue("break 5 reported (saw $seen)", 5 in seen)
    }
}
