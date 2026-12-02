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

package com.voxmachinaaudio.player.audio.decode

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The FLAC seek-into-destroyed-region contract — INTERIOR hollowing.
 *
 * [FlacSeekFailureNeverStallsTest] exercises the never-stall / lawful-terminal
 * contract against an END-TRUNCATED fixture (bytes missing off the tail). This
 * suite exercises the distinct INTERIOR-hollowed shape: frames in the MIDDLE of
 * an otherwise-intact file destroyed in place, file length and STREAMINFO
 * untouched. A seek whose target frame no longer exists anywhere in the file is
 * the sharpest available "seek target's data is gone" case.
 *
 * ## The lawful contract under test (charter.D3 / A2, per the Magos Juris ruling)
 *
 * A seek into a destroyed region resolves to one of two LAWFUL terminal
 * outcomes — it is **NOT** guaranteed to keep playing:
 *   (a) the decoder re-syncs forward past the hole and delivers genuine audio
 *       from a later intact frame, OR
 *   (b) it finds nothing further and degrades to a clean, latched `isExhausted`
 *       — lawful, explicit EOS.
 * In BOTH cases it must never stall (0 frames with `isExhausted` unset) and
 * never serve garbage (any bytes delivered must be genuine, frame-aligned,
 * bit-exact re-synced content).
 *
 * On the forge's real hardware (LG G8) this fixture takes branch (b): a seek
 * into the hollowed span degrades to clean EOS. The assertions below therefore
 * do **not** require audio to come back — they require a lawful terminal, the
 * absence of garbage, and (for the intact control) normal delivery. An earlier
 * draft of this suite asserted "delivers real audio" unconditionally; that was
 * the fiction the Rite of the Faithful Frame retracted — a failed seek fails
 * cleanly to EOS, it does not keep playing.
 *
 * ## The fixture
 *
 * `flac_seek_resync_corrupt.flac` / `flac_seek_resync_clean.flac` — hand-built
 * (same VERBATIM-subframe idiom as `flac_clean.flac`; no `flac` CLI on the
 * forge), 6 frames x 4096 samples, mono/16-bit/44.1k. The corrupt file
 * **hollows frames 2 and 3 (0-based) to zero bytes** — destroying every sync
 * code and header for those two frames entirely. Frames 0, 1, 4 and 5 are
 * byte-identical to the clean file; file length AND STREAMINFO are preserved,
 * which is what makes this a genuine "seek target's frame no longer exists"
 * case rather than a second copy of the end-of-file truncation the sibling
 * suite already covers. Generator:
 * `app/src/test/resources/flac/make_seek_resync_flac.py`.
 */
@RunWith(AndroidJUnit4::class)
class FlacSeekIntoHollowedRegionTest {

    private companion object {
        const val FIXTURE_CORRUPT = "flac_seek_resync_corrupt.flac"
        const val FIXTURE_CLEAN = "flac_seek_resync_clean.flac"
        const val BLOCK = 4096
        const val FRAMES = 6
        const val TOTAL_SAMPLES = BLOCK * FRAMES
        // Frames 2, 3 (0-based) are hollowed to zero bytes -- see generator.
        const val SEEK_TARGET_SAMPLE = 10_000L // inside hollowed frame 2's span
        const val BOUND = 16 // generous but finite
    }

    private fun copyAsset(name: String): File {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val out = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            name,
        )
        ctx.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun openHandle(file: File): Long {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        check(handle != 0L) { "openFromFd failed: ${FlacNativeBridge.lastError()}" }
        return handle
    }

    /** Decodes an ENTIRE fixture through production [FlacPcmSource] into one flat
     * ground-truth sample array, so any recovered audio from the corrupt fixture can
     * be matched against a known-good reference rather than merely counted. */
    private fun decodeAllProduction(assetName: String): FloatArray {
        val file = copyAsset(assetName)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()
        val readSize = 512
        val scratch = FloatArray(readSize * source.channelCount)
        val out = mutableListOf<Float>()
        while (true) {
            val n = source.readInterleaved(scratch, readSize)
            if (n <= 0) break
            for (i in 0 until n * source.channelCount) out.add(scratch[i])
        }
        source.close()
        return out.toFloatArray()
    }

    @Test
    fun fixture_hollowedFramesRemoveTheirOwnSyncCodes_othersUntouched() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val corruptFile = copyAsset(FIXTURE_CORRUPT)
        val cleanFile = copyAsset(FIXTURE_CLEAN)

        // Both files are the SAME total length -- the hollowing overwrites frame bytes
        // with zeroes of identical length, it does not truncate. That is what makes this
        // fixture a genuine "seek target's frame no longer exists" case rather than a
        // second copy of the end-of-file truncation the sibling suite already covers.
        assertEquals(
            "hollowing must preserve file length -- only content differs, not size",
            cleanFile.length(), corruptFile.length(),
        )

        val handle = openHandle(corruptFile)
        val info = FlacNativeBridge.getSourceInfo(handle)
        FlacNativeBridge.close(handle)
        checkNotNull(info)
        assertEquals(
            "STREAMINFO total_samples must be untouched by the hollowing",
            TOTAL_SAMPLES.toLong(), info.totalSamples,
        )
    }

    @Test
    fun seek_intoHollowedRegion_bridgeLevel_terminatesLawfully() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE_CORRUPT)
        val handle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(handle)
        checkNotNull(info)
        val sampleRate = info.sampleRate

        val positionUs = SEEK_TARGET_SAMPLE * 1_000_000L / sampleRate
        val seekOk = FlacNativeBridge.seekToUs(handle, positionUs)

        var framesDecoded = 0
        var sawEndOfStream = false
        var sawNullRead = false
        var calls = 0
        val trace = StringBuilder()
        while (calls < BOUND) {
            calls++
            val r = FlacNativeBridge.readFrames(handle, BLOCK)
            if (r == null) {
                sawNullRead = true
                trace.append("[$calls:NULL] ")
                break
            }
            framesDecoded += r.frameCount
            trace.append("[$calls:${r.frameCount}${if (r.endOfStream) ",EOS" else ""}] ")
            if (r.endOfStream) {
                sawEndOfStream = true
                break
            }
        }
        FlacNativeBridge.close(handle)

        println(
            "SEEK-HOLLOW BRIDGE PROBE: target=$SEEK_TARGET_SAMPLE seekOk=$seekOk " +
                "framesDecoded=$framesDecoded sawEndOfStream=$sawEndOfStream " +
                "sawNullRead=$sawNullRead lastError='${FlacNativeBridge.lastError()}' trace=$trace",
        )

        // Document, do NOT assume, seekOk. Whether libFLAC's bisection reports the seek
        // as a hard failure or lands short of the hole and hits EOF is an internal detail
        // that varies with the on-device build; the lawful contract does not depend on it.
        // What is asserted: the bounded read loop terminated via one of the three lawful
        // exits (real frames, a clean end-of-stream, or a hard null failure signal) rather
        // than exhausting its bound while producing nothing -- i.e. it never stalled.
        assertTrue(
            "raw native bridge read loop after a seek into the hollowed span must terminate " +
                "within $BOUND reads via frames, end-of-stream, or a hard failure signal -- " +
                "not by silently returning zero-frame, non-EOS results $BOUND times in a row " +
                "(seekOk=$seekOk, framesDecoded=$framesDecoded, sawEndOfStream=$sawEndOfStream, " +
                "sawNullRead=$sawNullRead)",
            framesDecoded > 0 || sawEndOfStream || sawNullRead,
        )
    }

    @Test
    fun seek_intoHollowedRegion_throughProductionSource_degradesLawfully_neverGarbage() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val groundTruth = decodeAllProduction(FIXTURE_CLEAN)
        assertEquals(
            "clean ground-truth fixture must decode to the full declared sample count",
            TOTAL_SAMPLES.toLong(), groundTruth.size.toLong(),
        )

        val file = copyAsset(FIXTURE_CORRUPT)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()

        source.seekTo(SEEK_TARGET_SAMPLE)

        val readSize = BLOCK
        val scratch = FloatArray(readSize * source.channelCount)
        var framesDelivered = 0L
        val delivered = mutableListOf<Float>()
        var reachedEos = false
        var calls = 0
        while (calls < BOUND) {
            calls++
            val n = source.readInterleaved(scratch, readSize)
            if (n > 0) {
                framesDelivered += n
                for (i in 0 until n * source.channelCount) delivered.add(scratch[i])
                continue
            }
            if (source.isExhausted) {
                reachedEos = true
                break
            }
        }
        source.close()

        val deliveredArray = delivered.toFloatArray()

        // Find a FRAME-ALIGNED offset in ground truth where the delivered audio matches
        // exactly. A resync can only ever land on a genuine frame boundary (sync codes
        // exist only at frame starts), so any exact match at a non-frame-aligned offset
        // would be coincidence, and no match at all would mean the delivered bytes are not
        // real recovered audio.
        var matchedOffset = -1
        if (deliveredArray.isNotEmpty()) {
            var frameStart = 0
            while (frameStart + deliveredArray.size <= groundTruth.size) {
                var same = true
                for (i in deliveredArray.indices) {
                    if (groundTruth[frameStart + i] != deliveredArray[i]) {
                        same = false
                        break
                    }
                }
                if (same) {
                    matchedOffset = frameStart
                    break
                }
                frameStart += BLOCK
            }
        }

        println(
            "SEEK-HOLLOW PRODUCTION PROBE: target=$SEEK_TARGET_SAMPLE " +
                "framesDelivered=$framesDelivered reachedEos=$reachedEos " +
                "deliveredSamples=${deliveredArray.size} matchedGroundTruthOffset=$matchedOffset",
        )

        // (1) Lawful terminal: a seek into the destroyed span must end by EITHER delivering
        // real audio (branch a) OR reaching a clean, latched EOS (branch b) -- never by
        // stalling. On the forge's hardware this fixture takes branch (b), clean EOS; the
        // assertion accepts both lawful outcomes and only rejects the stall.
        assertTrue(
            "seek into the hollowed region must reach a lawful terminal -- deliver real " +
                "audio OR reach clean EOS -- never stall (framesDelivered=$framesDelivered, " +
                "reachedEos=$reachedEos)",
            framesDelivered > 0 || reachedEos,
        )

        // (2) No garbage, no fabrication (the fidelity-truth half): IF the decoder did
        // deliver any audio, it must be GENUINE -- an exact, frame-aligned, bit-exact span
        // of the clean reference (VERBATIM subframes make every sample bit-exact and each
        // frame distinct by construction) -- landing at or AFTER the hollowed frames 2/3
        // span (sample >= 4 * BLOCK), i.e. a forward re-sync, never fabricated content and
        // never a restart from the beginning. When branch (b) fires (no audio delivered)
        // this is vacuously satisfied -- clean EOS delivers nothing to fabricate.
        if (deliveredArray.isNotEmpty()) {
            assertTrue(
                "any audio delivered after the seek must exactly match a frame-aligned span " +
                    "of the clean reference -- otherwise it is decoder garbage, not genuine " +
                    "re-synced audio (deliveredSamples=${deliveredArray.size})",
                matchedOffset >= 0,
            )
            assertTrue(
                "delivered audio must land at or after frame 4 (sample ${4 * BLOCK}) -- a " +
                    "forward re-sync past the hollowed span, never a restart from the " +
                    "beginning (matchedOffset=$matchedOffset)",
                matchedOffset >= 4 * BLOCK,
            )
        }
    }

    @Test
    fun seek_intoIntactEarlyRegion_stillWorks_control() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val groundTruth = decodeAllProduction(FIXTURE_CLEAN)

        val file = copyAsset(FIXTURE_CORRUPT)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()

        // Sample 100 sits inside frame 0, fully intact in the corrupt fixture -- a
        // control proving the fixture and pathway behave normally for a seek that lands
        // on real, untouched data, so the hollowed-region result above is meaningful and
        // not an artifact of a broken fixture or harness.
        source.seekTo(100L)
        val scratch = FloatArray(BLOCK * source.channelCount)
        var framesDelivered = 0L
        var calls = 0
        while (calls < BOUND) {
            calls++
            val n = source.readInterleaved(scratch, BLOCK)
            if (n > 0) {
                framesDelivered += n
                continue
            }
            if (source.isExhausted) break
        }
        source.close()

        println(
            "SEEK-HOLLOW CONTROL: target=100 framesDelivered=$framesDelivered " +
                "groundTruthSamples=${groundTruth.size}",
        )

        assertTrue(
            "control seek into an intact early region must deliver real audio -- otherwise " +
                "the fixture itself is broken and the hollowed-region result above proves nothing",
            framesDelivered > 0,
        )
    }
}
