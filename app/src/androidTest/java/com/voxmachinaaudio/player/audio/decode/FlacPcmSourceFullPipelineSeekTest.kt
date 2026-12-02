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
 * Full-pipeline seek test — Rite of the Faithful Frame, Gate B.
 *
 * [FlacSeekLandingFrameAssertingTest] drives [FlacNativeBridge] directly,
 * bypassing [FlacPcmSource]'s `pendingBuffer` retain-and-carry logic entirely.
 * The campaign doc calls this file out by name: **"the only test that would
 * have caught the original P0"** (pre-seek backlog served stale, mislabeled
 * as post-seek content) — because that hazard (Premise P9) lives entirely in
 * the Kotlin-side carry buffer, not in the native bridge.
 *
 * Method: drive the REAL, shipping [FlacPcmSource] with a read-chunk size
 * (256 frames) far smaller than the fixture's FLAC blocksize (4608 samples —
 * `matrix_b4608_c2.flac`). Because one native `readFrames` call always
 * returns a whole undecoded block, the very first `readInterleaved(256)`
 * call guarantees `pendingFrames` > 0 afterward (4608 - 256 = 4352 frames
 * carried in `pendingBuffer`) — a pre-seek backlog is unavoidable with this
 * shape, not a contrived edge case.
 *
 * A seek is then issued while that backlog is live. Old (pre-fix) behaviour:
 * `seekTo` clears `pendingBuffer` but the underlying native decoder's own
 * `pending_interleaved` was cleared AFTER the seek, discarding the landing
 * frame; separately, if the clear-before-seek ordering were wrong the seek
 * could serve content still queued from before the seek. This test asserts
 * the content delivered immediately after seek matches ground truth at the
 * seek target exactly, and is NOT what would have been delivered next from
 * the pre-seek backlog.
 */
@RunWith(AndroidJUnit4::class)
class FlacPcmSourceFullPipelineSeekTest {

    private companion object {
        const val FIXTURE = "matrix_b4608_c2.flac"
        const val BLOCK_SIZE = 4608
        const val READ_CHUNK_FRAMES = 256 // << BLOCK_SIZE — guarantees a pre-seek backlog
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

    /** Ground truth via the bare bridge, unseeked, full decode. Channel-0 samples by absolute frame. */
    private fun decodeGroundTruth(file: File, channels: Int): FloatArray {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val handle = FlacNativeBridge.openFromFd(pfd.detachFd())
        check(handle != 0L) { "openFromFd failed: ${FlacNativeBridge.lastError()}" }
        val out = ArrayList<Float>(1 shl 20)
        for (call in 0 until 4096) {
            val r = FlacNativeBridge.readFrames(handle, 8192) ?: break
            var i = 0
            while (i < r.frameCount) {
                out.add(r.pcmFloatInterleaved[i * channels])
                i++
            }
            if (r.endOfStream) break
        }
        FlacNativeBridge.close(handle)
        return out.toFloatArray()
    }

    private fun findMatchNear(haystack: FloatArray, needle: FloatArray, expectedNear: Int, window: Int): Int {
        val lo = (expectedNear - window).coerceAtLeast(0)
        val hi = (expectedNear + window).coerceAtMost(haystack.size - needle.size)
        for (pos in lo..hi) {
            var match = true
            for (k in needle.indices) {
                if (kotlin.math.abs(haystack[pos + k] - needle[k]) > 1e-5f) {
                    match = false
                    break
                }
            }
            if (match) return pos
        }
        return -1
    }

    @Test
    fun seek_midBacklog_throughFlacPcmSource_deliversTargetContent_notStaleBacklog() {
        assumeTrue("native FLAC decoder unavailable on this ABI", FlacNativeBridge.isAvailable())

        val file = copyAsset(FIXTURE)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext

        // Ground truth once, unseeked, via the bare bridge (Gate A means this is a
        // complete, un-offset decode — ground[0] really is absolute sample 0).
        val probeSource = FlacPcmSource(ctx, Uri.fromFile(file))
        probeSource.open()
        val channels = probeSource.channelCount
        val declaredTotal = probeSource.totalSamples
        probeSource.close()
        val ground = decodeGroundTruth(file, channels)
        assertEquals(
            "ground truth decode must be complete (Gate A) before this test can trust it",
            declaredTotal, ground.size.toLong(),
        )

        // Drive the REAL production source with a read chunk far smaller than the
        // fixture's blocksize — guarantees pendingBuffer carries a backlog.
        val source = FlacPcmSource(ctx, Uri.fromFile(file))
        source.open()
        val scratch = FloatArray(READ_CHUNK_FRAMES * channels)

        // Prime a backlog: first read forces one native block decode (4608 frames)
        // and only consumes 256 of it — the remainder (4352 frames) sits in
        // FlacPcmSource.pendingBuffer, un-drained, when the seek below fires.
        val firstRead = source.readInterleaved(scratch, READ_CHUNK_FRAMES)
        assertTrue("priming read must deliver frames", firstRead > 0)
        assertTrue(
            "priming read must be short of a full native block — otherwise no backlog " +
                "was created and this test doesn't exercise P9",
            firstRead < BLOCK_SIZE,
        )

        // Seek into a LATER region of the file, far from the backlog's own position,
        // while that backlog is still live and un-drained.
        val target = (declaredTotal - BLOCK_SIZE / 2).coerceAtLeast(0L)
        assumeTrue("fixture too short for a distinct late-seek target", target > firstRead)
        source.seekTo(target)

        // Read again — this must be the seek target's content, not the next slice
        // of the pre-seek backlog (which would appear near sample `firstRead`, not
        // anywhere near `target`).
        val sampleRate = source.sampleRateHz
        val postSeekRead = source.readInterleaved(scratch, READ_CHUNK_FRAMES)
        assertTrue("post-seek read must deliver frames", postSeekRead > 0)
        source.close()

        val needleLen = minOf(8, postSeekRead)
        val needle = FloatArray(needleLen) { scratch[it * channels] }

        // seekTo is microsecond-granular under the hood (frame -> us -> frame round-trips
        // through integer truncation in FlacNativeBridge/SeekToUs), so the decoder correctly
        // lands on whatever sample that round-trip actually resolves to, which can be one
        // sample below the raw requested frame. Assert against that resolved value — still
        // an EXACT match, not a fudge — rather than the raw target.
        val resolvedTarget = (target * 1_000_000L / sampleRate) * sampleRate / 1_000_000L

        val matchAtTarget = findMatchNear(ground, needle, target.toInt(), window = 4)
        assertEquals(
            "content immediately after seek must match ground truth AT THE SEEK TARGET " +
                "exactly (resolvedTarget=$resolvedTarget after µs-granularity round-trip) " +
                "— this is the full-pipeline case (P9: pre-seek Kotlin-side backlog) that " +
                "a JNI-direct test cannot exercise",
            resolvedTarget.toInt(), matchAtTarget,
        )

        // Negative check: the delivered content must NOT be a continuation of the
        // pre-seek backlog (which would read as ground truth starting near
        // `firstRead`, the position the backlog was carrying before the seek).
        val matchAtStaleBacklog = findMatchNear(ground, needle, firstRead, window = 4)
        assertTrue(
            "post-seek content must NOT match the stale pre-seek backlog position " +
                "(firstRead=$firstRead) — serving that would mean the seek delivered " +
                "old audio mislabeled at the new position",
            matchAtStaleBacklog < 0 || matchAtStaleBacklog == resolvedTarget.toInt(),
        )
    }
}
