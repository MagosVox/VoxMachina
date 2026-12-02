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
 * PROBE, not a guard — settles one premise before any campaign is drafted.
 *
 * The Regent's ruling (2026-07-29) is that all three decode paths should RECOVER from
 * corruption: glitch through, keep playing, and reserve a surfaced error for real I/O
 * loss. FLAC and WavPack-DSD already behave that way; the FFmpeg wrapper does not — it
 * treats a decode error as terminal and ends the track.
 *
 * That ruling rests on an unverified assumption: **that a decoder actually resumes after
 * a corrupt frame rather than failing identically forever.** If it does not, "skip and
 * continue" is not recovery — it is a hot loop that never advances, which is worse than
 * the early stop it replaces.
 *
 * libFLAC is the model the FFmpeg path is to be aligned with, so its recovery behaviour
 * is the thing to prove first. Reading the code says it recovers: the error callback
 * ([flac_decoder_wrapper.cpp] `ErrorCallback`) records the status and
 * `FLAC__stream_decoder_process_single` returns **true**, so `ReadFrames` never enters a
 * failure branch. That is inference from source. This measures it.
 *
 * ## The fixture
 *
 * Hand-built rather than encoded (no `flac` CLI on the forge), which buys exactness:
 * 8 frames x 4096 samples, VERBATIM subframes, mono/16-bit/44.1k. The corrupt variant is
 * byte-identical except for 8 bytes flipped deep inside **frame 3's payload** — the sync
 * code, frame header and file length are untouched, so the decoder finds the frame,
 * decodes it, and only the trailing CRC-16 disagrees. That yields
 * `FLAC__STREAM_DECODER_ERROR_STATUS_FRAME_CRC_MISMATCH` specifically, rather than
 * whatever a random smear of corruption happens to trip.
 *
 * Generator: `scratchpad/make_flac.py`.
 *
 * ## What each outcome means
 *
 * - Corrupt file decodes to completion, no null read → **libFLAC recovers.** The ruling's
 *   premise holds for the model path, and "make FFmpeg behave like FLAC" is coherent.
 * - Corrupt file stops at frame 3 → the premise is false even for FLAC, and the whole
 *   recover-everywhere direction needs rethinking before a line is written.
 */
@RunWith(AndroidJUnit4::class)
class FlacCorruptFrameRecoveryProbeTest {

    private companion object {
        const val BLOCK = 4096
        const val FRAMES = 8
        const val TOTAL_SAMPLES = BLOCK * FRAMES
    }

    private data class DecodeOutcome(
        /** Total frames the decoder actually produced. */
        val framesDecoded: Int,
        /** True if `readFrames` ever returned null — i.e. a hard, terminal failure. */
        val hitNullRead: Boolean,
        /** Native error string at the end of the run. */
        val lastError: String,
        /** Per-call checksum of decoded audio — localises which chunk differs. */
        val chunkSums: List<Long>,
    )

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

    private fun decodeFully(name: String): DecodeOutcome {
        val file = copyAsset(name)
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        assertTrue("openFromFd failed for $name: ${FlacNativeBridge.lastError()}", handle != 0L)

        var frames = 0
        var hitNull = false
        val trace = StringBuilder()
        val sums = mutableListOf<Long>()
        try {
            // Bounded: never more reads than frames could possibly require, so a
            // non-advancing decoder terminates the test instead of hanging it.
            for (call in 0 until FRAMES * 4) {
                val result = FlacNativeBridge.readFrames(handle, BLOCK)
                if (result == null) {
                    hitNull = true
                    trace.append("[$call:NULL err='${FlacNativeBridge.lastError()}'] ")
                    break
                }
                frames += result.frameCount
                var sum = 0L
                for (i in 0 until result.frameCount) {
                    sum = sum * 31 + result.pcmFloatInterleaved[i].toRawBits()
                }
                sums.add(sum)
                trace.append("[$call:${result.frameCount}${if (result.endOfStream) ",EOS" else ""}] ")
                if (result.endOfStream) break
            }
        } finally {
            FlacNativeBridge.close(handle)
        }
        println("TRACE $name -> $trace")
        return DecodeOutcome(frames, hitNull, FlacNativeBridge.lastError(), sums)
    }

    @Test
    fun corruptFrame_doesNotTerminateTheStream_libFlacRecovers() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val clean = decodeFully("flac_clean.flac")
        val corrupt = decodeFully("flac_corrupt.flac")

        val differing = clean.chunkSums.indices
            .filter { it >= corrupt.chunkSums.size || clean.chunkSums[it] != corrupt.chunkSums[it] }

        println(
            "FLAC RECOVERY PROBE: clean=${clean.framesDecoded} nullRead=${clean.hitNullRead} | " +
                "corrupt=${corrupt.framesDecoded} nullRead=${corrupt.hitNullRead} " +
                "lastError='${corrupt.lastError}' | differing chunks=$differing",
        )

        // Baseline: the fixture must be a valid FLAC that decodes without failure.
        assertTrue("clean fixture must not hit a null read", !clean.hitNullRead)
        assertTrue(
            "clean fixture decoded almost nothing (${clean.framesDecoded}) — the FIXTURE " +
                "is broken, not libFLAC (lastError=${clean.lastError})",
            clean.framesDecoded >= BLOCK * (FRAMES - 1),
        )

        // The measurement.
        assertTrue(
            "libFLAC returned a HARD failure on a CRC-mismatched frame — it does NOT " +
                "recover. The recover-everywhere ruling's premise is false for the " +
                "model path. framesDecoded=${corrupt.framesDecoded}/$TOTAL_SAMPLES " +
                "lastError=${corrupt.lastError}",
            !corrupt.hitNullRead,
        )

        // Recovery means the corrupt file decoded exactly as far as the clean one.
        assertEquals(
            "corrupt file decoded a different amount than clean — libFLAC did not fully " +
                "recover. clean=${clean.framesDecoded} corrupt=${corrupt.framesDecoded} " +
                "lastError=${corrupt.lastError}",
            clean.framesDecoded, corrupt.framesDecoded,
        )

        // And the damage must be LOCALISED: the corrupt chunk differs, every chunk after
        // it is bit-identical to clean. That is the difference between "recovered" and
        // "kept going but desynced for the rest of the stream".
        assertEquals(
            "damage was not localised to the corrupt frame — differing chunks=$differing. " +
                "More than one differing chunk means the decoder lost sync and never " +
                "regained it, which is NOT recovery.",
            1, differing.size,
        )
    }

    /**
     * Gate A regression guard — Rite of the Faithful Frame.
     *
     * Round-1 Forge World rejected an earlier Gate A that gated the open path on STREAMINFO
     * *presence* (`streaminfo_seen`): a file whose STREAMINFO block is present but carries
     * invalid (<=0) fields would skip the value-based recovery fallback and **fail to open** —
     * a regression from "plays (with head-clip)" to "won't open". The shipped Gate A instead
     * deletes only the getter-clobber and leaves the VALUE-based guard intact, so such a file
     * must still open by recovering rate/channels/bits from the first frame header.
     *
     * Fixture `flac_streaminfo_zero_rate.flac`: STREAMINFO `sample_rate` field = 0 (illegal),
     * 8 frames of valid 44.1k/16/mono audio. Generator: `make_flac.py`.
     *
     * NOTE: this file takes the fallback branch (guard fires → `process_single` during open),
     * so frame 0 is still lost here — that is pre-existing, accepted behaviour for the
     * absent/corrupt-STREAMINFO path, which Gate A explicitly does NOT change. The guard this
     * test enforces is that the file OPENS and decodes, not that it recovers frame 0.
     */
    @Test
    fun streamInfoZeroRate_stillOpens_recoveredFromFrameHeader() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        // decodeFully asserts handle != 0 — the round-1 regression (fail-to-open) would
        // trip that assertion. Reaching the decode loop at all proves open succeeded.
        val outcome = decodeFully("flac_streaminfo_zero_rate.flac")

        println(
            "FLAC ZERO-RATE STREAMINFO GUARD: decoded=${outcome.framesDecoded}/$TOTAL_SAMPLES " +
                "nullRead=${outcome.hitNullRead} lastError='${outcome.lastError}'",
        )

        assertTrue("invalid-STREAMINFO fixture must not hit a null read", !outcome.hitNullRead)
        assertTrue(
            "file with STREAMINFO sample_rate=0 opened but decoded almost nothing " +
                "(${outcome.framesDecoded}) — the value-guard fallback failed to recover " +
                "params from the frame header (lastError=${outcome.lastError})",
            outcome.framesDecoded >= BLOCK * (FRAMES - 1),
        )
    }

    /**
     * Follow-up to an anomaly the recovery probe surfaced, aimed OUTSIDE its own subject.
     *
     * The hand-built 8-frame fixture decoded only 7 frames, and corruption injected into
     * frame 3 emerged at chunk index 2 — both consistent with the first frame being lost.
     * If that happens on the real decode path it is a shipping defect of some size: the
     * opening block of every FLAC track silently missing.
     *
     * `real_reference.flac` is an unmodified libFLAC upstream test file. Its STREAMINFO
     * declares `total_samples = 5880` at `blocksize = 4608` — two frames. If the decoder
     * returns 5880, the anomaly belongs to my hand-built fixture and nothing is wrong with
     * the Engine. If it returns 1272 (5880 - 4608), the first frame is being dropped for
     * real, and that is a defect worth its own rite.
     */
    @Test
    fun realFlac_decodesEverySampleStreamInfoDeclares() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val declaredTotalSamples = 5880
        val outcome = decodeFully("real_reference.flac")

        println(
            "FLAC FIRST-FRAME PROBE: decoded=${outcome.framesDecoded} " +
                "declared=$declaredTotalSamples nullRead=${outcome.hitNullRead}",
        )

        assertTrue("real FLAC must not hit a null read", !outcome.hitNullRead)
        assertEquals(
            "decoded sample count does not match STREAMINFO — if short by exactly one " +
                "block (4608), the decode path is dropping the FIRST FRAME of every FLAC",
            declaredTotalSamples, outcome.framesDecoded,
        )
    }

    /**
     * Discriminator for WHERE the first frame is lost.
     *
     * Bridge-level. Opens the reference file, immediately seeks to sample 0, then drains.
     * `SeekTo` clears the pending buffers and re-primes the decoder from a known position,
     * so it bypasses whatever the open sequence does.
     *
     * - Seek yields 5880 → the audio is present and intact; **only the open path loses it**,
     *   which points squarely at the post-open clear and suggests a one-line fix.
     * - Seek also yields 1272 → the loss is in the read/copy machinery, not open, and the
     *   suspect at `flac_decoder_wrapper.cpp:880` is wrong.
     */
    @Test
    fun realFlac_afterSeekToZero_revealsWhereTheFirstFrameIsLost() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset("real_reference.flac")
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        assertTrue("openFromFd failed: ${FlacNativeBridge.lastError()}", handle != 0L)

        val seekOk = FlacNativeBridge.seekToUs(handle, 0L)
        var total = 0
        val trace = StringBuilder()
        for (call in 0 until 32) {
            val r = FlacNativeBridge.readFrames(handle, BLOCK) ?: break
            total += r.frameCount
            trace.append("[$call:${r.frameCount}${if (r.endOfStream) ",EOS" else ""}] ")
            if (r.endOfStream) break
        }
        FlacNativeBridge.close(handle)

        println("FLAC SEEK-ZERO PROBE: seekOk=$seekOk decoded=$total declared=5880 -> $trace")
    }

    /**
     * The same question asked at the PRODUCTION layer, which is the one that decides
     * whether the shortfall above is a real defect or an artifact of my harness.
     *
     * [realFlac_decodesEverySampleStreamInfoDeclares] drives [FlacNativeBridge] directly.
     * Production does not: it goes through [FlacPcmSource], which carries `pendingBuffer`
     * logic precisely because one native read can return MORE frames than were asked for.
     * Driving the raw bridge with a request smaller than the file's blocksize discards
     * that remainder — so a shortfall there may be my misuse, not the Engine's fault.
     *
     * This decodes the identical file through the shipping class. If it yields all 5880
     * samples, the bridge-level shortfall is a harness artifact and nothing is wrong. If
     * it is short too, listeners are losing the head of every FLAC and that is a defect.
     */
    @Test
    fun realFlac_throughProductionSource_decodesEverySample() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset("real_reference.flac")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = FlacPcmSource(ctx, android.net.Uri.fromFile(file))
        source.open()

        val declared = source.totalSamples
        val readSize = 256  // deliberately far smaller than the file's 4608 blocksize
        val scratch = FloatArray(readSize * source.channelCount)
        var total = 0L
        val firstReads = mutableListOf<Int>()
        while (true) {
            val n = source.readInterleaved(scratch, readSize)
            if (n <= 0) break
            if (firstReads.size < 6) firstReads.add(n)
            total += n
        }
        source.close()

        println(
            "FLAC PRODUCTION-LAYER PROBE: readSize=$readSize decoded=$total " +
                "declared=$declared channels=${source.channelCount} firstReads=$firstReads",
        )

        assertEquals(
            "FlacPcmSource decoded fewer samples than STREAMINFO declares — the shipping " +
                "path is losing audio (decoded=$total declared=$declared)",
            declared, total,
        )
    }
}
