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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Charta Unbound — Gate 1 Veritas fixup (P0-3, path-level coverage).
 *
 * Exercises the real [AssayDecodeDriver.run] entrypoint end-to-end against a
 * real [android.content.Context] (Robolectric) reaching a sealed [AssayResult],
 * plus the cancelled -> null path.
 *
 * **Honest scope note.** [AssayDecodeDriver.run]'s PCM branch
 * (`openPipeline()` -> [com.voxmachinaaudio.player.audio.decode.FlacPcmSource] /
 * [com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource]) is JNI-backed —
 * it requires the real native `.so` loaded and a real decodable FLAC/FFmpeg
 * file, which is not reachable from this JVM unit-test sandbox (no existing
 * test in this repo drives real native decode from `src/test`; see the
 * campaign doc's own EI1 on-device-only carve-out). Rather than stub the
 * decoder in a way that would defeat the point of a "real entrypoint" test,
 * this suite exercises the **DSD branch** of [AssayDecodeDriver.run] instead
 * — it is the one Tier-1 path that reaches a real sealed [AssayResult]
 * through [AssayDecodeDriver.run]'s actual code (not a reimplementation)
 * without touching the native PCM decode path: [AssayDsdFormatLabel.derive]
 * is a pure header-only probe over [android.content.ContentResolver], which
 * Robolectric's real (non-native) file-URI I/O stack serves correctly. The
 * PCM decode branch (native, on-device only) is out of scope here exactly as
 * the campaign doc's EI1 matrix already carves it out — this suite closes
 * the "does the driver actually run and seal" gap for the codepath that CAN
 * be proven off-device; native PCM decode correctness is proven elsewhere
 * (device-level FLAC/FFmpeg decode tests + the Gate-1 on-device EI1 matrix).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AssayDecodeDriverTest {

    private fun baseSong(uri: String, isDsd: Boolean, mimeType: String? = null) = Song(
        id = 1L,
        title = "Fixture Track",
        artist = "Fixture Artist",
        album = "Fixture Album",
        albumId = 1L,
        durationMs = 10_000L,
        uri = uri,
        albumArtUri = null,
        folderPath = "/fixtures",
        dateAdded = 0L,
        isDsd = isDsd,
        mimeType = mimeType,
    )

    /** Minimal valid synthetic DSF fixture — DSD64 stereo, tiny payload. */
    private fun buildSyntheticDsf(): ByteArray {
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataPayloadSize = 64L
        val dataChunkSize = dataPayloadSize + 12L
        val totalFileSize = dsdChunkSize + fmtChunkSize + dataChunkSize

        val buf = ByteBuffer.allocate(92 + dataPayloadSize.toInt())
            .order(ByteOrder.LITTLE_ENDIAN)

        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(dsdChunkSize)
        buf.putLong(totalFileSize)
        buf.putLong(0L)

        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(fmtChunkSize)
        buf.putInt(1) // format version
        buf.putInt(0) // format ID (DSD raw)
        buf.putInt(2) // channel type (stereo)
        buf.putInt(2) // channel count
        buf.putInt(2_822_400) // sample rate = DSD64
        buf.putInt(1) // bits per sample
        buf.putLong(2_822_400L) // sampleCountPerChannel (1s)
        buf.putInt(4096) // block size per channel
        buf.putInt(0) // reserved

        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(dataChunkSize)
        repeat(dataPayloadSize.toInt()) { buf.put(0x69.toByte()) }

        return buf.array()
    }

    private fun writeFixtureDsf(fileName: String): File {
        val ctx = RuntimeEnvironment.getApplication()
        val f = File(ctx.cacheDir, fileName)
        f.writeBytes(buildSyntheticDsf())
        return f
    }

    // ---- Real entrypoint: DSD branch reaches a sealed AssayResult ----

    @Test
    fun `run reaches a sealed AssayResult via the real entrypoint for a DSD source`() {
        val ctx = RuntimeEnvironment.getApplication()
        val fixture = writeFixtureDsf("assay_driver_fixture.dsf")
        val song = baseSong(uri = "file://${fixture.absolutePath}", isDsd = true)

        val driver = AssayDecodeDriver(ctx, song, AssayDecodeGate())
        val result = driver.run()

        assertTrue("driver.run() must reach a non-null sealed result for a valid DSD fixture", result != null)
        assertEquals(true, result!!.sealed)
        assertEquals(true, result.isDsd)
        assertTrue(
            "dsdFormatLabel should carry the DSD64 rate name, got ${result.dsdFormatLabel}",
            result.dsdFormatLabel?.contains("DSD64") == true,
        )
        // DSD entry requirement — PCM-idiom fields withheld (EI2/DSD form).
        assertNull(result.effectiveBitDepthStrict)
        assertNull(result.effectiveBitDepthFloor)
        // Gate 2 — Tier-2 spectral/loudness fields are equally withheld for
        // DSD: PCM-idiom bandwidth/spectral-edge is meaningless for a
        // 1-bit noise-shaped DSD spectrum (campaign doc DSD form note), and
        // Gate 2 does not add a DSD decode path — the DSD branch of
        // AssayDecodeDriver.run() returns before AssayMetricsAccumulator
        // (and its SpectralAccumulator/LoudnessAccumulator) is ever
        // constructed, so these fields stay at their AssayResult defaults.
        assertNull(result.spectralEdgeHz)
        assertNull(result.spectralEdgeFloorDbfs)
        assertNull(result.noiseFloorDbfs)
        assertNull(result.integratedLoudnessLufs)
        assertNull(result.loudnessRangeLu)
        assertNull(result.truePeakDbtp)
    }

    @Test
    fun `run on a DSD source with an unparseable header returns a sealed result with a null label, not a crash`() {
        val ctx = RuntimeEnvironment.getApplication()
        val f = File(ctx.cacheDir, "assay_driver_corrupt.dsf")
        f.writeBytes(ByteArray(8) { 0x00 })  // too short / not a real DSD header
        val song = baseSong(uri = "file://${f.absolutePath}", isDsd = true)

        val driver = AssayDecodeDriver(ctx, song, AssayDecodeGate())
        val result = driver.run()

        // Header-only probe failure degrades to null label, not a driver crash —
        // the assay is best-effort diagnostic content (see AssayDsdFormatLabel.derive KDoc).
        assertTrue(result != null)
        assertEquals(true, result!!.sealed)
        assertEquals(true, result.isDsd)
        assertNull(result.dsdFormatLabel)
    }

    // ---- Cancelled -> null path (real entrypoint, DSD branch) ----

    @Test
    fun `run returns null when cancelled before the DSD branch observes it`() {
        val ctx = RuntimeEnvironment.getApplication()
        val fixture = writeFixtureDsf("assay_driver_cancel_fixture.dsf")
        val song = baseSong(uri = "file://${fixture.absolutePath}", isDsd = true)

        val driver = AssayDecodeDriver(ctx, song, AssayDecodeGate())
        driver.cancel()
        val result = driver.run()

        assertNull("a pre-cancelled decode must never seal a result (EI2)", result)
    }

    // ---- Unresolvable MIME -> null path (real entrypoint, PCM branch's early exit) ----

    @Test
    fun `run returns null for a non-DSD source whose MIME cannot be resolved`() {
        val ctx = RuntimeEnvironment.getApplication()
        // No file exists at this URI and no mimeType/extension hint is given —
        // probeMimeType's full resolution ladder (request MIME, ContentResolver,
        // .flac extension fallback, MediaExtractor) fails closed to null, which
        // AssayDecodeDriver.openPipeline() treats as "assay unavailable," not a crash.
        val song = baseSong(
            uri = "content://com.example.nonexistent/unresolvable",
            isDsd = false,
            mimeType = null,
        )

        val driver = AssayDecodeDriver(ctx, song, AssayDecodeGate())
        val result = driver.run()

        assertNull("an unresolvable-MIME source must degrade to null, never crash", result)
    }
}
