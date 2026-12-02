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

import android.content.ContextWrapper
import com.voxmachinaaudio.player.common.CodecClass
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Forward Count: the scan bar only ever counts forward.
 *
 * Inventory: three primitive tests on `publishForward` (keeps the larger; no re-emit of an equal
 * count; republishes after a clear) and one path test through `scan()`.
 *
 * Two tiers, declared honestly:
 * - the **primitive** tests drive [BitPerfectScanner.publishForward] directly, single-threaded and
 *   deterministic. They prove the helper's fold, NOT that the probe exits use it.
 * - the **path** test drives the real `scan()` with probes released together and proves the five
 *   probe exits publish forward. It is statistical: it bites a reverted call site at a recorded
 *   rate, and cannot false-red on a correct build (a correct build never publishes a decrease).
 *
 * The terminal-value claim is NOT made from a conflating collector on a multi-probe scan
 * (a StateFlow collector can miss the last value before the clearing null); it is made on
 * a fixture where the terminal publish has no concurrent writer (the single-probe I3 test in BitPerfectScannerTest).
 */
class BitPerfectScannerForwardCountTest {

    private fun song(id: Long, mime: String = "audio/flac", fileSize: Long? = null) = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 300_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/sdcard/Music",
        dateAdded = 0L,
        mimeType = mime,
        isDsd = false,
        dateModified = 1_000L,
        fileSize = fileSize,
    )

    private fun spec() = BitPerfectScanner.SourceSpec(
        sampleRateHz = 44_100,
        channelCount = 2,
        bitDepth = 16,
        codecClass = CodecClass.LOSSLESS,
    )

    private fun idleScanner() = BitPerfectScannerHarness(
        probeMap = emptyMap(),
        bitPerfect = { true },
        dacConnected = true,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Primitive tier: publishForward, deterministic, no threads
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls `publishForward(7, 10)` then `publishForward(6, 10)` on an idle
     * scanner and reads `scanProgress`.
     * TA2 (user-observable): the scan bar never steps back (7 of 10 is never followed by 6 of 10).
     * This is a PRIMITIVE test of the helper's fold; it is not the proof that the probe exits use it
     * (that is [scan progress never decreases when probes finish together]).
     * TA3 (semantics): Rite of the Forward Count I1 (published current never decreases within a scan);
     * the TR7 max-fold (`PacedStreamingSession.monotonicAdvanceTrackGeneration`) carried on `update`.
     */
    @Test
    fun `publishForward keeps the larger count when a smaller one arrives late`() {
        val scanner = idleScanner()
        scanner.publishForward(7, 10)
        scanner.publishForward(6, 10)
        assertEquals(BitPerfectScanner.ScanProgress(7, 10), scanner.scanProgress.value)
    }

    /**
     * TA1: publishes the same count twice, with a collector counting emissions.
     * TA2: a repeated count does not flicker the bar (no second emission).
     * TA3: Forward Count I1; the `cur.current < n` strictness (equal is a no-op).
     * Primitive test, not the path proof.
     */
    @Test
    fun `publishForward does not re-emit an equal count`() = runBlocking {
        val scanner = idleScanner()
        val seen = java.util.Collections.synchronizedList(mutableListOf<BitPerfectScanner.ScanProgress?>())
        val job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            scanner.scanProgress.collect { seen.add(it) }
        }
        scanner.publishForward(5, 10)
        scanner.publishForward(5, 10)
        job.cancel()
        // null (initial) then exactly one (5, 10).
        assertEquals(listOf<BitPerfectScanner.ScanProgress?>(null, BitPerfectScanner.ScanProgress(5, 10)), seen.toList())
    }

    /**
     * TA1: publishes 7, clears the scanner (the DAC-disconnect path), then publishes 2.
     * TA2: after a mid-scan disconnect clear, the bar reappears with the next probe's count, exactly
     * as before the cure (self-healing during scan is left as is).
     * TA3: Forward Count "cur == null publishes" declaration; Regent ruling "self-healing during
     * scan is left as is".
     * Primitive test, not the path proof.
     */
    @Test
    fun `publishForward after a clear publishes again from the lower count`() {
        val scanner = idleScanner()
        scanner.publishForward(7, 10)
        scanner.clear()
        assertNull(scanner.scanProgress.value)
        scanner.publishForward(2, 10)
        assertEquals(BitPerfectScanner.ScanProgress(2, 10), scanner.scanProgress.value)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Path tier: through scan()
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): runs [SCANS] real `scan()` calls on a library of [PROBES] probe candidates
     * (semaphore of 8 on the standard path) plus [REJECTED] Sieve rejects. Each probe blocks on a
     * barrier of 8 so that eight probes pass their exits together. A collector on
     * Dispatchers.Unconfined, started UNDISPATCHED, records every observed non-null value into a
     * thread-safe queue. Asserts: no decrease between consecutive observed values within a scan,
     * and no value exceeds total (and total never changes).
     * Does not assert the terminal value (a conflating collector can miss it).
     * TA2 (user-observable): while the bit-perfect scan runs, the "Scanning: N / M" bar only counts
     * forward and never shows more than M.
     * TA3 (semantics): Rite of the Forward Count I1 (published current never decreases within a
     * scan) and the five-exit call-site coverage of `publishForward`.
     */
    @Test
    fun `scan progress never decreases when probes finish together`() = runBlocking {
        var decreases = 0
        var overTotal = 0
        var observedValues = 0
        var firstFailure: String? = null

        repeat(SCANS) { scanIndex ->
            val scanner = BarrierScanner(PROBES_PER_WAVE)
            val songs = (1L..PROBES.toLong()).map { song(it) } +
                (1L..REJECTED.toLong()).map { song(10_000L + it, mime = "audio/mpeg") }
            val total = songs.size

            val seen = ConcurrentLinkedQueue<BitPerfectScanner.ScanProgress>()
            val job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                scanner.scanProgress.collect { if (it != null) seen.add(it) }
            }
            scanner.scan(songs)
            job.cancel()

            assertEquals("every probe candidate must reach the probe seam", PROBES, scanner.probeCalls.get())

            var previous: BitPerfectScanner.ScanProgress? = null
            for (value in seen) {
                observedValues++
                if (value.total != total || value.current > value.total) {
                    overTotal++
                    if (firstFailure == null) firstFailure = "scan $scanIndex: $value exceeds total $total"
                }
                if (previous != null && value.current < previous.current) {
                    decreases++
                    if (firstFailure == null) firstFailure = "scan $scanIndex: $previous then $value"
                }
                previous = value
            }
            assertFalse("scan $scanIndex observed no progress at all", seen.isEmpty())
        }

        assertTrue("sanity: values were observed ($observedValues)", observedValues >= SCANS)
        assertEquals("progress stepped back $decreases times over $SCANS scans; first: $firstFailure", 0, decreases)
        assertEquals("progress exceeded or changed total $overTotal times; first: $firstFailure", 0, overTotal)
    }

    /** Barrier-gated scanner: eight probes are released together so their exits publish together. */
    private class BarrierScanner(parties: Int) : BitPerfectScanner(
        context = object : ContextWrapper(null) {},
        engine = null,
        isLowRamDeviceOverride = false,
    ) {
        private val barrier = CyclicBarrier(parties)
        val probeCalls = AtomicInteger(0)

        override fun probeSourceSpec(song: Song, ensureActive: () -> Unit): SourceSpec? {
            probeCalls.incrementAndGet()
            // A broken or timed-out barrier throws here and fails the scan loudly, never silently.
            barrier.await(10, TimeUnit.SECONDS)
            return SourceSpec(
                sampleRateHz = 44_100,
                channelCount = 2,
                bitDepth = 16,
                codecClass = CodecClass.LOSSLESS,
            )
        }

        override fun isDacConnected(): Boolean = true

        override fun checkBitPerfectCapable(
            sampleRateHz: Int,
            channelCount: Int,
            bitDepth: Int,
            codecClass: CodecClass,
            encoding: com.voxmachinaaudio.player.audio.source.SourceEncoding,
            dsdRateMultiplier: Int?,
        ): Boolean = true
    }

    private companion object {
        /** Probe candidates per scan: a multiple of the semaphore (8) so every barrier wave fills. */
        const val PROBES = 64
        const val PROBES_PER_WAVE = 8
        const val REJECTED = 4
        /** Scans per run; sized so the test stays well under 30 s (measured: about 3.4 s for 300 scans). */
        const val SCANS = 300
    }
}
