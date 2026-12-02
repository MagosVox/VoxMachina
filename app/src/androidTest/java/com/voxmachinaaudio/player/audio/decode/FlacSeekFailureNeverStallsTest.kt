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
 * The FLAC seek-FAILURE contract — the never-stall / lawful-terminal half.
 *
 * [FlacSeekLandingFrameAssertingTest] proves the HAPPY seek path (a seek that
 * lands cleanly resumes at the exact target sample). This proves the FAILURE
 * path, which had ZERO coverage before this file: what happens when a seek
 * targets a position for which no audio bytes actually exist.
 *
 * The contract, per [FlacPcmSource.seekTo]'s own doctrine comment: after a
 * failed seek the native side has flushed the decoder to SEARCH_FOR_FRAME_SYNC,
 * so the next read resolves to one of two LAWFUL terminal outcomes — (a) the
 * decoder re-syncs forward and delivers real audio, or (b) it finds nothing
 * further and degrades to a clean, latched `isExhausted` (lawful EOS,
 * charter.D3). It never keeps playing as an unconditional guarantee, and it
 * never spins at 0-frames-with-`isExhausted`-unset:
 *
 *   After ANY seek — successful or failed — bounded reads must terminate by
 *   EITHER (a) re-syncing and delivering real audio frames, or (b) reaching
 *   `isExhausted` cleanly. They must NEVER spin forever returning 0 frames
 *   while `isExhausted` stays false.
 *
 * ## The fixture
 *
 * `matrix_b4608_c2_truncated.flac` — a real, valid `matrix_b4608_c2.flac`
 * (3 frames x 4608 samples/frame stereo/16-bit) with STREAMINFO's
 * `total_samples = 13824` left byte-identical, but the file physically cut
 * off mid-way through frame 1's bytes: frame 0 is fully present and
 * decodable, the back half of frame 1 is missing, and frame 2 (samples
 * 9216..13823) does not exist in the file AT ALL. STREAMINFO still claims
 * the full duration. Generator: `app/src/test/resources/flac/make_truncated_flac.py`
 * (derives the fixture from the real, already-committed `matrix_b4608_c2.flac`
 * asset — nothing hand-encoded, no CRC or frame-header trickery, just a
 * physical truncation after a real sync-scan of the genuine file).
 *
 * A seek targeting deep into frame 2's region (sample ~12000) therefore
 * targets bytes that were never written — the sharpest available version of
 * "seek whose native seekToUs FAILS (or a seek into a truncated/damaged
 * region)" the campaign brief calls for.
 *
 * ## What was actually provoked (documented per the campaign's own fallback
 * instruction)
 *
 * `nativeSeekToUs` estimates a byte offset from STREAMINFO's (here: lying)
 * `total_samples` and the file's actual byte length, then scans forward for
 * the next frame sync. Whether that call returns `true` or `false` for this
 * fixture depends on libFLAC's internal seek-table/binary-search behaviour,
 * which is not pinned down without running on-device. **This suite does not
 * assume a specific return value from `seekToUs`** — both outcomes are
 * accepted and logged. The invariant under test does not depend on it: no
 * matter whether the native seek reports success or failure, the bounded
 * read loop that follows must terminate by delivering frames or reaching
 * `isExhausted`, never by exhausting its bound while still returning
 * 0-frames-and-not-exhausted (the stall the doctrine comment guards against).
 */
@RunWith(AndroidJUnit4::class)
class FlacSeekFailureNeverStallsTest {

    private companion object {
        const val FIXTURE_TRUNCATED = "matrix_b4608_c2_truncated.flac"
        const val FIXTURE_VALID = "matrix_b4608_c2.flac"
        const val DECLARED_TOTAL_SAMPLES = 13824L // STREAMINFO value, untouched by truncation
        const val BLOCK_SIZE = 4608
        const val READ_SIZE = 2048
        const val BOUND = 64 // generous but finite -- a real stall would exhaust this and still fail the assertion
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

    /** Bounded drain: reads up to [BOUND] times, tracking whether audio was ever
     * delivered and whether a clean end-of-stream was ever reached. Never loops
     * past [BOUND] regardless of outcome -- the boundedness itself is what lets a
     * real stall surface as a FAILING assertion rather than a hung test. */
    private data class DrainOutcome(
        val callsUsed: Int,
        val framesDelivered: Long,
        val reachedEos: Boolean,
    )

    private fun boundedDrainProduction(source: FlacPcmSource, readSize: Int): DrainOutcome {
        val scratch = FloatArray(readSize * source.channelCount)
        var framesDelivered = 0L
        var reachedEos = false
        var calls = 0
        while (calls < BOUND) {
            calls++
            val n = source.readInterleaved(scratch, readSize)
            if (n > 0) {
                framesDelivered += n
                continue
            }
            // n <= 0: either a clean, latched EOS, or a decoder that returned
            // nothing this call but has not (yet) latched exhausted -- give it
            // further bounded chances to re-sync before concluding it stalled.
            if (source.isExhausted) {
                reachedEos = true
                break
            }
        }
        return DrainOutcome(calls, framesDelivered, reachedEos)
    }

    @Test
    fun fixture_streamInfoStillClaimsFullDuration_despitePhysicalTruncation() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE_TRUNCATED)
        val handle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(handle)
        FlacNativeBridge.close(handle)
        checkNotNull(info)

        // The load-bearing property of this fixture: STREAMINFO was NOT touched
        // by the truncation. If this fixture ever gets regenerated and drifts,
        // every other test in this file is measuring the wrong thing -- so this
        // is asserted, not just asserted-by-comment.
        assertEquals(
            "fixture must still declare the ORIGINAL total_samples despite physical " +
                "truncation -- that lie is precisely what makes a late seek target " +
                "missing bytes rather than an out-of-range target",
            DECLARED_TOTAL_SAMPLES, info.totalSamples,
        )
        assertTrue(
            "fixture file must actually be shorter than a full 3-frame file " +
                "would require -- otherwise nothing was truncated",
            file.length() < 55368L, // real matrix_b4608_c2.flac's full size
        )
    }

    @Test
    fun seek_intoNeverWrittenRegion_throughProductionSource_neverStallsSilently() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE_TRUNCATED)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()

        // Sample ~12000 sits inside frame 2 (samples 9216..13823 per STREAMINFO's
        // block size of 4608) -- bytes that were never written to this fixture at
        // all, not merely damaged. The sharpest available "seek whose landing data
        // does not exist" case.
        val target = 12_000L
        source.seekTo(target)

        val outcome = boundedDrainProduction(source, READ_SIZE)
        source.close()

        println(
            "SEEK-FAILURE NEVER-STALL PROBE: target=$target callsUsed=${outcome.callsUsed}/" +
                "$BOUND framesDelivered=${outcome.framesDelivered} reachedEos=${outcome.reachedEos}",
        )

        // The contract: within BOUND reads, the source must EITHER have delivered
        // real audio (re-synced and kept playing) OR reached a clean isExhausted
        // latch. If neither happened, BOUND reads were spent returning 0 frames
        // while isExhausted stayed false -- exactly the silent stall the fix in
        // FlacPcmSource.seekTo's doctrine comment exists to prevent.
        assertTrue(
            "seek into a never-written region must not stall: within $BOUND reads the " +
                "source must either deliver frames (re-sync) or reach isExhausted " +
                "(clean EOS) -- it did neither (framesDelivered=${outcome.framesDelivered}, " +
                "reachedEos=${outcome.reachedEos})",
            outcome.framesDelivered > 0 || outcome.reachedEos,
        )
    }

    @Test
    fun seek_intoValidRange_stillWorks_control() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE_TRUNCATED)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()

        // Sample 100 is well inside frame 0, which the truncation left fully
        // intact -- a control proving the fixture and pathway behave normally
        // for a seek that DOES land on real data, so the failure-path result
        // above is meaningful and not an artifact of a broken fixture.
        val target = 100L
        source.seekTo(target)
        val outcome = boundedDrainProduction(source, READ_SIZE)
        source.close()

        println(
            "SEEK-VALID CONTROL: target=$target callsUsed=${outcome.callsUsed}/$BOUND " +
                "framesDelivered=${outcome.framesDelivered} reachedEos=${outcome.reachedEos}",
        )

        assertTrue(
            "control seek into an intact region must deliver real audio, not just " +
                "reach EOS -- otherwise the fixture itself is broken and the failure-path " +
                "test above proves nothing",
            outcome.framesDelivered > 0,
        )
    }

    @Test
    fun seek_intoNeverWrittenRegion_viaNativeBridgeDirectly_boundedReadLoopTerminates() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        // Bridge-level twin of the production-level test above -- drives
        // FlacNativeBridge directly (no FlacPcmSource pendingBuffer/isExhausted
        // wrapper) to document the RAW native behaviour a fresh reader would
        // need to handle themselves, and to discriminate whether any stall risk
        // originates at the native layer or is purely a Kotlin-side bookkeeping
        // hazard.
        val file = copyAsset(FIXTURE_TRUNCATED)
        val handle = openHandle(file)
        val info = FlacNativeBridge.getSourceInfo(handle)
        checkNotNull(info)
        val sampleRate = info.sampleRate

        val target = 12_000L
        val positionUs = target * 1_000_000L / sampleRate
        val seekOk = FlacNativeBridge.seekToUs(handle, positionUs)

        var framesDecoded = 0L
        var sawEndOfStream = false
        var sawNullRead = false
        var calls = 0
        while (calls < BOUND) {
            calls++
            val r = FlacNativeBridge.readFrames(handle, BLOCK_SIZE)
            if (r == null) {
                // A hard native failure with no result at all is, from the
                // caller's point of view, indistinguishable from "no more audio
                // is coming" -- it is a terminal signal, not a stall, because it
                // stops the loop immediately rather than spinning.
                sawNullRead = true
                break
            }
            framesDecoded += r.frameCount
            if (r.endOfStream) {
                sawEndOfStream = true
                break
            }
        }
        FlacNativeBridge.close(handle)

        println(
            "NATIVE-BRIDGE SEEK-FAILURE PROBE: seekOk=$seekOk target=$target " +
                "callsUsed=$calls/$BOUND framesDecoded=$framesDecoded " +
                "sawEndOfStream=$sawEndOfStream sawNullRead=$sawNullRead " +
                "lastError='${FlacNativeBridge.lastError()}'",
        )

        // Document, don't assume, seekOk -- see class KDoc. Either value is
        // accepted; what matters is that the read loop terminated boundedly by
        // one of the three legitimate exits (audio, clean EOS, or a hard native
        // failure) rather than exhausting the bound while producing nothing.
        assertTrue(
            "raw native bridge read loop must terminate within $BOUND reads via frames, " +
                "end-of-stream, or a hard failure signal -- not by silently returning " +
                "zero-frame, non-EOS results $BOUND times in a row (seekOk=$seekOk, " +
                "framesDecoded=$framesDecoded, sawEndOfStream=$sawEndOfStream, " +
                "sawNullRead=$sawNullRead)",
            framesDecoded > 0 || sawEndOfStream || sawNullRead,
        )
    }
}
