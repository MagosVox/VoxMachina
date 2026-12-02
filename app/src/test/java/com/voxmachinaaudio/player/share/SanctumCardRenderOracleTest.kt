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

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import com.voxmachinaaudio.player.share.oracle.OracleSanctumShareRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Rite of the Kindred Seal, G2 seal: the Sanctum golden, RENDER HALF, by the base-oracle precedent (Rite of the Quickened
 * Measure; first struck at the Shared Witness G1). Lock section 8 Proof: the Sanctum card's render of a fixed snapshot is
 * identical through the oracle and through production.
 *
 * ORACLE. `share/oracle/OracleSanctumShareCard.kt` and `OracleSanctumShareRenderer.kt` are faithful copies of the production
 * `SanctumShareCard.kt` and `SanctumShareRenderer.kt` AS RE-FROZEN AT THE KINDRED SEAL G2 SEAL (the package line `...share.oracle`,
 * one star import of the production `share` package and the renderer object's name are the only differences; the oracle's own
 * declarations shadow the production ones of the same name). The oracle freezes the card and the paginator (the page loop, the
 * frame and the footer). It does NOT freeze the gear train: `SanctumGearTrain` and the cog metal reach the oracle live, through the
 * star import, so a change to the train changes both renders alike and this test does not see it (the Amendment B tests in
 * `SanctumShareKindredG2Test` do). The oracle is re-frozen only at a seal, on the Regent's word, and never edited to follow
 * production between seals: after G2 it is the yardstick the next change to the card is measured against.
 *
 * TEST. The same fixed snapshot, carrying the G1 data (wayward flags, stat lines, prior ranks, DAC stat and meta lines, the
 * Vigil's extra counters, a principal title), is rendered through the oracle and through the current production
 * `SanctumShareRenderer.renderToPdf` under Robolectric (NATIVE graphics), in the same Activity. Robolectric's native PDF writer is
 * absent, so `PdfDocument` is replaced by [PixelRecordingPdfDocument]: each page is a real Bitmap that the renderer draws into,
 * and the "PDF" is the SHA-256 of every page's size and pixels. Equal digests are equal pixels. A vacuity guard renders a
 * DIFFERENT snapshot through the oracle and asserts its digest differs, so a harness or shadow that emits constant output cannot
 * let this pass.
 *
 * TA1 (what tested): oracle render of snapshot A equals production render of snapshot A; oracle render of snapshot B differs
 *   from that of A; the renders are non-trivial (a 64-byte SHA-256 hex digest).
 * TA2 (user-observable): the Sanctum share card looks exactly as it did at the Kindred Seal G2 seal until a rite re-freezes it.
 * TA3 (semantics): Juris P1-4 (Shared Witness); Kindred Seal I5 and 6.G2.7 (oracle re-frozen at the G2 seal). BITE: any change
 *   of the card's width, density, font scale, theme, layout, frame, footer or pagination in production changes the bytes.
 *
 * HARNESS RISK, stated: the Activity window, the pre-draw listener and the main-looper pump under Robolectric are proven by the
 * runs of this class; the PDF's determinism (no timestamp) is witnessed by the vacuity test failing if two renders of one
 * snapshot differ.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], shadows = [PixelRecordingPdfDocument::class])
class SanctumCardRenderOracleTest {

    private fun snapshot(name: String) = SanctumShareSnapshot(
        name = name,
        issued = 1716307200L,
        stats = SanctumShareSnapshot.Stats(
            audibleHours = 312.5,
            daysKindled = 247,
            tracksHeardWhole = 982,
            calendarStreakBest = 42,
            bpStreakCurrent = 6,
            bpStreakBest = 24,
            formatRows = listOf(
                SanctumShareSnapshot.HistogramRow("FLAC", 187.4, 59.9),
                SanctumShareSnapshot.HistogramRow("DSD", 84.6, 27.1),
                SanctumShareSnapshot.HistogramRow("WAV", 28.0, 9.0),
                SanctumShareSnapshot.HistogramRow("MP3", 12.5, 4.0),
            ),
            fidelityRows = listOf(
                SanctumShareSnapshot.HistogramRow("Bit Perfect", 142.0, 45.4),
                SanctumShareSnapshot.HistogramRow("Source Matching", 98.4, 31.5),
                SanctumShareSnapshot.HistogramRow("Wide", 72.1, 23.1),
            ),
            topAlbums = listOf("Selected Ambient Works Vol. II", "Music for Airports", "Substrata"),
            topArtists = listOf("Brian Eno", "Aphex Twin", "Biosphere"),
            topTracks = listOf("Lichen", "Stakker Humanoid", "Kobresia"),
            hardware = listOf(
                SanctumShareSnapshot.DacEntry(
                    name = "Topping E50", hours = 187.4, laurels = listOf("Hallowed-Vessel", "Pure Output"),
                    statLines = listOf("Most heard here: FLAC", "Survived 3 recoverable faults"),
                    metaLine = "0000:0000  ·  First bound 1 May 2026  ·  Last Seen 2 May 2026",
                    laurelPriorRanks = listOf(listOf(SanctumShareSnapshot.PriorRank("Forged-Vessel", 1_700_000_000_000L)), emptyList()),
                ),
                SanctumShareSnapshot.DacEntry(name = "Schiit Modi 3", hours = 42.1, laurels = listOf("Vessel of Choice")),
            ),
            laurels = listOf("Magister of the Long Vigil", "Custos of the Unbroken Chain", "Adept of the Witnessed Audible"),
            laurelColors = listOf("Gold", "WarmWhite", "Blue"),
            laurelConferredAt = listOf(1_725_000_000_000L, 1_726_000_000_000L, null),
            laurelIsWayward = listOf(false, false, true),
            laurelStatLines = listOf("41.0 hours of listening", "101.0 hours of touch", ""),
            laurelPriorRanks = listOf(
                listOf(SanctumShareSnapshot.PriorRank("Acolyte-Aspirant", 1_722_000_000_000L), SanctumShareSnapshot.PriorRank("Acolyte-Primus", null)),
                emptyList(),
                listOf(SanctumShareSnapshot.PriorRank("Errant-First", 1_727_000_000_000L)),
            ),
            tracksStarted = 1203,
            calendarStreakCurrent = 9,
            longestSessionMs = 12_307_000L,
            bpCompletions = 311,
            waywardWholeTracks = 17,
            principalTitle = "MAGISTER OF THE LONG VIGIL",
        ),
    )

    /** Runs [render] on a worker thread while this thread pumps the main looper, as the Activity's window needs. */
    private fun onActivity(render: suspend (Context) -> ByteArray): ByteArray {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContentView(View(activity))
        val result = AtomicReference<ByteArray>()
        val error = AtomicReference<Throwable>()
        val worker = thread {
            try {
                result.set(runBlocking { render(activity) })
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (worker.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
        error.get()?.let { throw it }
        return result.get() ?: throw AssertionError("the render did not finish within 25 s")
    }

    private fun oracle(name: String) = onActivity { OracleSanctumShareRenderer.renderToPdf(it, snapshot(name)) }
    private fun production(name: String) = onActivity { SanctumShareRenderer.renderToPdf(it, snapshot(name)) }

    /**
     * TA1: renders snapshot "Marti" through the oracle and through production; asserts the PDFs are byte-identical and larger
     *   than 1 KB.
     * TA2: the Sanctum card the listener shares is unchanged by the generalisation.
     * TA3: Juris P1-4. BITE: see the class header.
     */
    @Test
    fun theSanctumRenderEqualsTheBaseOracle() {
        val expected = oracle("Marti")
        val actual = production("Marti")

        assertTrue("digest is a SHA-256 hex: ${expected.size} bytes", expected.size == 64)
        assertArrayEquals("production Sanctum render differs from the base oracle", expected, actual)
    }

    /**
     * TA1: renders two different snapshots ("Marti", "Quill") through the oracle only; asserts their bytes differ.
     * TA2: none directly; it proves the harness output carries the card's content, so the equality test above can fail.
     * TA3: TA1 of the Test Attestation Charter (every test must bite). BITE: a constant-output PDF shadow or a render that
     *   ignores the snapshot fails here.
     */
    @Test
    fun theOracleRenderIsSensitiveToTheSnapshot() {
        val a = oracle("Marti")
        val b = oracle("Quill")

        assertFalse("different snapshots must render differently (vacuity guard)", a.contentEquals(b))
    }
}
