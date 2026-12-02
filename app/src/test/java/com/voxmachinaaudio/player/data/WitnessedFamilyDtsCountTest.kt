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

package com.voxmachinaaudio.player.data

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Witnessed Family, closing cure: a raw DTS-HD MA or HRA stream states no length (FFmpeg's DTS decoder
 * zeroes the bit rate when the extension substream is present, so FFmpeg estimates none), so G3's count now reaches
 * DTS too: the gate ([MediaAnnalist.countsStreamLength]) counts a stream the codec table names `dts` or `dts_hd_ma`
 * only when it states no length and a rate; a core-only DTS always states one and is never counted. The `.dtsma` and
 * `.dtshr` extensions (eac3to's MA and HRA names) reach the FFmpeg read as `.dtshd` does.
 *
 * DECLARED SEAMS: the Robolectric sdk-33 runner; a real [MediaAnnalist]; the FFmpeg probe and the native count are
 * doubles (the count's figures, and its rate, are proven natively by `DtsHdCount*` in ffmpeg_decoder_witness_tests.cpp
 * on emulator-5554).
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WitnessedFamilyDtsCountTest {

    private val tempFiles = mutableListOf<File>()

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
    }

    /** Probe double: [result] for every open; [count] for every count, which it tallies. */
    private class CountingProbe(
        private val result: FidelityProbeResult?,
        private val count: Long?,
    ) : SourceFidelityProbe(null) {
        private val counts = AtomicInteger(0)
        val countCalls: Int get() = counts.get()
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = result
        override suspend fun countRawStreamSamples(uri: Uri): Long? {
            counts.incrementAndGet()
            return count
        }
    }

    private fun temp(suffix: String): File =
        File.createTempFile("witnessed_family_dts_", suffix).also {
            it.writeBytes(ByteArray(64))
            tempFiles += it
        }

    private fun result(codec: String?, durationMs: Long, rate: Int = 48_000) = FidelityProbeResult(
        sampleRateHz = rate, bitDepth = 24, durationMs = durationMs, codecName = codec,
    )

    /**
     * TA1 (what tested): [MediaAnnalist.countsStreamLength] over codec × stated length × rate: `dts` and `dts_hd_ma`
     *   (the codec table's names for FFmpeg's `dca`, by profile) are counted only with no stated length (0 or below)
     *   and a rate; with a stated length or no rate they are not; `truehd`/`mlp` keep G3's gate; FFmpeg's raw decoder
     *   name `dca` (never a stored name), AC-3, E-AC-3 and an unnamed codec are never counted.
     * TA2 (user-observable): a raw DTS-HD MA or HRA file shows its length in the library; a core-only DTS keeps the
     *   length it already showed.
     * TA3 (semantics): closing brief, Fabricator item 2 ("the same no length + a rate condition"; "a core-only DTS ...
     *   is never counted").
     *   Mutations caught: a DTS name missing from the gate's set; `dca` added in place of the table names; the length
     *   or rate condition dropped or inverted for DTS.
     */
    @Test
    fun `a DTS stream is counted only with no length and a rate`() {
        for (codec in listOf("dts", "dts_hd_ma", "truehd", "mlp")) {
            assertTrue(codec, MediaAnnalist.countsStreamLength(result(codec, 0L)))
            assertTrue("$codec at 96 kHz", MediaAnnalist.countsStreamLength(result(codec, 0L, rate = 96_000)))
            assertTrue("$codec negative length", MediaAnnalist.countsStreamLength(result(codec, -1L)))
            assertFalse("$codec with a stated length", MediaAnnalist.countsStreamLength(result(codec, 9_000L)))
            assertFalse("$codec with 1 ms", MediaAnnalist.countsStreamLength(result(codec, 1L)))
            assertFalse("$codec with no rate", MediaAnnalist.countsStreamLength(result(codec, 0L, rate = 0)))
        }
        for (other in listOf("dca", "ac3", "eac3", "aac", "mp3float", "flac", "pcm_s24le")) {
            assertFalse(other, MediaAnnalist.countsStreamLength(result(other, 0L)))
        }
        assertFalse("no codec", MediaAnnalist.countsStreamLength(result(null, 0L)))
    }

    /**
     * TA1 (what tested): the real scan read ([MediaAnnalist.extractMetadata]) of `.dts`, `.dtsma`, `.dtshr` and
     *   `.dtshd` files with a probe double: a DTS-HD MA (`dts_hd_ma`) or HRA (`dts`) stream with no length stores the
     *   count over the rate (480,000 at 48 kHz, 960,000 at 96 kHz = 10,000 ms) after exactly one count; a failed count
     *   stores no length (0); a core-only `dts` and a `.dtshd` stating its length store that length with no count.
     * TA2 (user-observable): a raw DTS-HD file, under any of its four extensions, shows its true length in the
     *   library, at 96 kHz too; a core-only DTS is unchanged.
     * TA3 (semantics): closing brief, items 2 and 3 (`.dtsma`/`.dtshr` read as `.dtshd`). Mutations caught: the count
     *   not reached from the scan read for DTS; the count divided by a rate other than the stated one; a count run for
     *   a stream that states its length; a new extension routed away from the FFmpeg read.
     */
    @Test
    fun `the scan read stores the count for a raw DTS-HD stream and nothing else changes`() = runBlocking {
        data class Case(val file: String, val r: FidelityProbeResult, val count: Long?, val wantMs: Long, val wantCalls: Int)
        val cases = listOf(
            Case(".dts", result("dts_hd_ma", 0L), 480_000L, 10_000L, 1),
            Case(".dtsma", result("dts_hd_ma", 0L), 480_000L, 10_000L, 1),
            Case(".dtshr", result("dts", 0L), 480_000L, 10_000L, 1),
            Case(".dtshd", result("dts_hd_ma", 0L), 480_000L, 10_000L, 1),
            Case(".DTSMA", result("dts_hd_ma", 0L, rate = 96_000), 960_000L, 10_000L, 1),
            Case(".dts", result("dts_hd_ma", 0L), null, 0L, 1),
            Case(".dtsma", result("dts_hd_ma", 0L), null, 0L, 1),
            Case(".dts", result("dts", 9_000L), 480_000L, 9_000L, 0),
            Case(".dtshd", result("dts_hd_ma", 9_000L), 480_000L, 9_000L, 0),
        )
        for (c in cases) {
            val probe = CountingProbe(c.r, c.count)
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe)
            val file = temp(c.file)
            val meta = annalist.extractMetadata(Uri.fromFile(file), file.name, "audio/vnd.dts")
            val label = "${c.r.codecName} ${c.file} stated=${c.r.durationMs} count=${c.count}"
            assertEquals(label, c.wantMs, meta.durationMs)
            assertEquals("$label count calls", c.wantCalls, probe.countCalls)
            assertEquals(label, c.r.codecName, meta.codec)
        }
    }

    /**
     * TA1 (what tested): [MediaAnnalist.needsFfmpegCodecWitness] is true for `.dtsma` and `.dtshr` (either case) as
     *   for `.dtshd`, so the Patient Witness's serial library load takes their codec from FFmpeg.
     * TA2 (user-observable): a `.dtsma`/`.dtshr` row Android's own scan stored unprobed gains its codec, and so its
     *   "DTS-HD MA" Format row and its class.
     * TA3 (semantics): closing brief, item 3 ("every map carrying `dtshd`"). Mutation caught: the two extensions added
     *   to the MIME table but not to [FilesystemScanPolicy.RAW_STREAM_EXTENSIONS].
     */
    @Test
    fun `the Patient Witness asks FFmpeg for dtsma and dtshr as for dtshd`() {
        for (ext in listOf("dtshd", "dtsma", "dtshr")) {
            assertTrue(ext, MediaAnnalist.needsFfmpegCodecWitness("Track.$ext"))
            assertTrue(ext.uppercase(), MediaAnnalist.needsFfmpegCodecWitness("Track.${ext.uppercase()}"))
        }
    }
}
