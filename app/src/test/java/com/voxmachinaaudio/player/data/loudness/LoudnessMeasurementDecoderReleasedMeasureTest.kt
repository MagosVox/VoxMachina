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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.engine.queue.PrewarmController
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.sin

/**
 * Rite of the Released Measure, G1 (`memory/proposed/campaign_rite_of_the_released_measure.md` §4): the loudness
 * decoder's stall fuse and its end reason.
 *
 * Drives the REAL [LoudnessMeasurementDecoder.runAccumulationLoop] (the `internal` loop seam, as
 * [LoudnessMeasurementDecoderFingerprintTapThreadingTest] does) with a synthetic [PcmFloatSource] and an injected
 * clock the source itself advances, so every test runs in milliseconds and never reads the real clock. The
 * `measure()` early-return paths are driven through the real entrypoint against unopenable fixtures (the pattern of
 * [LoudnessMeasurementDecoderDsdRefusalTest]): they reach no native code.
 *
 * Every spinning test carries a safety valve (the source cancels the decoder after [SAFETY_VALVE_READS] reads), so a
 * regression that removes the fuse fails an assertion within seconds instead of hanging the suite.
 *
 * Proof lines: I1 (stall ends the loop), I2 (any read above zero resets the stall clock), I3 (cancel wins), I7
 * (30 s network / 5 s otherwise), "each early-return null path is FAILED", "no stale reason on a reused instance".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderReleasedMeasureTest {

    private companion object {
        const val SAFETY_VALVE_READS = 3_000
        const val STEP_MS = 1_000L
        const val LOCAL_CEILING_MS = 5_000L
        const val NETWORK_CEILING_MS = 30_000L
    }

    /** A clock the test owns. Starts at 0 on purpose: a monotonic clock may legitimately read 0, and an "unset"
     *  sentinel of 0 would restart the stall timer on every zero read and never fire. */
    private class FakeClock {
        var ns = 0L
        fun advanceMs(ms: Long) { ns += ms * 1_000_000L }
        val elapsedMs: Long get() = ns / 1_000_000L
        val reader: () -> Long = { ns }
    }

    /**
     * [script] gives the frames to return for read call `i` (0 = starved). After the script runs out the source is
     * exhausted when [exhaustAtEnd], otherwise it starves forever (the D1 shape: zero frames, not exhausted).
     * [beforeRead] runs at the top of every read (advance the clock, cancel, throw...).
     */
    private class ScriptedSource(
        private val script: List<Int>,
        private val exhaustAtEnd: Boolean,
        private val beforeRead: (callIndex: Int) -> Unit,
        override val sampleRateHz: Int = 8_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 16,
    ) : PcmFloatSource {
        var readCalls = 0
            private set
        private var produced = 0L

        override val isExhausted: Boolean get() = exhaustAtEnd && readCalls >= script.size

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val index = readCalls
            beforeRead(index)
            readCalls++
            val frames = minOf(script.getOrElse(index) { 0 }, requestedFrames)
            for (f in 0 until frames) {
                for (c in 0 until channelCount) {
                    target[f * channelCount + c] = 0.2f * sin((produced + f).toFloat() * 0.1f)
                }
            }
            produced += frames
            return frames
        }

        override fun close() {}
    }

    private class CountingTap : FingerprintDecodeTap {
        var starts = 0
        var ends = 0
        override fun onStart(sampleRateHz: Int, channelCount: Int) { starts++ }
        override fun onSlice(interleaved: FloatArray, frameCount: Int) {}
        override fun onEnd() { ends++ }
    }

    private fun decoder(clock: FakeClock) =
        LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader)

    /** A source that starves forever, one fake second per read, with the safety valve armed. */
    private fun starvingSource(decoder: LoudnessMeasurementDecoder, clock: FakeClock, extra: (Int) -> Unit = {}) =
        ScriptedSource(script = emptyList(), exhaustAtEnd = false, beforeRead = { i ->
            clock.advanceMs(STEP_MS)
            extra(i)
            if (i >= SAFETY_VALVE_READS) decoder.cancel()
        })

    private fun runLoop(
        decoder: LoudnessMeasurementDecoder,
        source: PcmFloatSource,
        networkSourced: Boolean = false,
        tap: FingerprintDecodeTap? = null,
        onQuiesce: () -> Unit = {},
    ) = decoder.runAccumulationLoop(
        source = source,
        displayName = "released-measure",
        durationMs = 0L,
        onProgress = {},
        fingerprintTap = tap,
        networkSourced = networkSourced,
        onCancelledQuiesce = onQuiesce,
    )

    // =========================================================================
    // I1 — a zero-frame, never-exhausting source ends the loop at the ceiling
    // =========================================================================

    // TA1: runs the real accumulation loop over a source returning 0 frames forever with isExhausted false, the
    //      injected clock advancing one second per read; asserts the loop returns null with endReason STALLED, that
    //      the fake clock had passed the 5 s local ceiling but not by more than a few steps, that the quiesce callback
    //      ran, and that the fingerprint tap saw exactly one onStart and one onEnd.
    // TA2: a track whose decode yields nothing no longer holds the loudness scanner for the life of the process; the
    //      counter moves past the stuck track and BassPrint's backfill is reached.
    // TA3: campaign L1 / I1 (the stall ceiling) with L5 (ceiling = PacedStreamingSession.starvationTimeoutNsFor(false)).
    @Test
    fun `a zero-frame source that never exhausts ends at the local ceiling and reports STALLED`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val tap = CountingTap()
        var quiesced = 0
        val source = starvingSource(dec, clock)

        val result = runLoop(dec, source, tap = tap, onQuiesce = { quiesced++ })

        assertNull("a stalled decode is a null result (whole-file-only)", result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertTrue("the fuse must not fire before the ceiling (elapsed ${clock.elapsedMs} ms)", clock.elapsedMs >= LOCAL_CEILING_MS)
        assertTrue("the fuse must fire at the ceiling, not long after (elapsed ${clock.elapsedMs} ms)", clock.elapsedMs <= LOCAL_CEILING_MS + 3 * STEP_MS)
        assertTrue("the quiesce callback must run when the loop ends", quiesced >= 1)
        assertEquals(1, tap.starts)
        assertEquals("the tap's terminal call must still fire once on a stall", 1, tap.ends)
    }

    // TA1: the same starving source with networkSourced = true; asserts the loop does NOT end at 5 s and ends between
    //      30 s and a few steps past it, STALLED.
    // TA2: a slow network source is given the longer budget playback gives it; a healthy-but-slow stream is not
    //      parked as dead at 5 s.
    // TA3: I7 — the ceiling is 30 s for an http URI (PacedStreamingSession.NETWORK_STARVATION_TIMEOUT_NS).
    @Test
    fun `a network-sourced starving source is given the 30 second ceiling`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val source = starvingSource(dec, clock)

        val result = runLoop(dec, source, networkSourced = true)

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        assertTrue("must outlast the 5 s local ceiling (elapsed ${clock.elapsedMs} ms)", clock.elapsedMs >= NETWORK_CEILING_MS)
        assertTrue("must end at the 30 s ceiling (elapsed ${clock.elapsedMs} ms)", clock.elapsedMs <= NETWORK_CEILING_MS + 3 * STEP_MS)
    }

    // TA1: asserts PacedStreamingSession.starvationTimeoutNsFor over PrewarmController.isHttpUri for http://, HTTPS://
    //      (case-insensitive), content://, file:// and a null uri: 30 s for the first two, 5 s for the rest; and that
    //      the two ceilings are the 30 s / 5 s the campaign names.
    // TA2: a local file is never granted a network's patience, and a network stream is never cut at a local file's.
    // TA3: I7 and L5 — the predicate composition both loops are built on (PacedStreamingSession.kt:849-850).
    @Test
    fun `the ceiling is 30 s for an http uri and 5 s for content, file and null`() {
        fun ceilingFor(uri: String?) = PacedStreamingSession.starvationTimeoutNsFor(PrewarmController.isHttpUri(uri))
        assertEquals(30_000_000_000L, ceilingFor("http://host/a.flac"))
        assertEquals(30_000_000_000L, ceilingFor("HTTPS://host/a.flac"))
        assertEquals(5_000_000_000L, ceilingFor("content://media/external/audio/media/1"))
        assertEquals(5_000_000_000L, ceilingFor("file:///storage/emulated/0/a.flac"))
        assertEquals(5_000_000_000L, ceilingFor(null))
    }

    // =========================================================================
    // I2 — any read above zero resets the stall clock
    // =========================================================================

    // TA1: a source whose zero-frame gaps (five starved reads, four fake seconds start to finish) each stay under the
    //      5 s ceiling but whose cumulative starvation is ~20 s, separated by single frame-bearing reads, then a clean
    //      end of stream; asserts the loop finishes with a non-null Result and endReason MEASURED.
    // TA2: a slow-but-alive source (a cloud provider, a spun-down disk) is measured, never mistaken for a dead one.
    // TA3: I2 — the stall clock is set on the first zero read and reset on any read above zero (the B7 fuse shape).
    @Test
    fun `gaps each shorter than the ceiling but cumulatively longer never stall`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val script = buildList {
            repeat(6) {
                addAll(listOf(0, 0, 0, 0, 0)) // a four-second gap: under the ceiling
                add(640) // one 80 ms slice at 8 kHz
            }
        }
        val source = ScriptedSource(script, exhaustAtEnd = true, beforeRead = { i ->
            clock.advanceMs(STEP_MS)
            if (i >= SAFETY_VALVE_READS) dec.cancel()
        })

        val result = runLoop(dec, source)

        assertNotNull("cumulative starvation of ${clock.elapsedMs} ms must not stall a source that keeps resuming", result)
        assertEquals(MeasureEndReason.MEASURED, dec.endReason)
        assertTrue("the test must really accumulate more than the ceiling (${clock.elapsedMs} ms)", clock.elapsedMs > 3 * LOCAL_CEILING_MS)
    }

    // TA1: one gap that DOES exceed the ceiling, after earlier short gaps that a broken (never-resetting or
    //      resetting-too-late) clock would have already punished; asserts STALLED at that gap and not before.
    // TA2: a track that truly dies mid-file is still released after the same ceiling, however well it began.
    // TA3: I1 and I2 together — the reset is a reset, not a disarm.
    @Test
    fun `a gap that exceeds the ceiling after earlier short gaps still stalls`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val script = buildList {
            add(640)
            addAll(listOf(0, 0, 0)); add(640)
            addAll(listOf(0, 0, 0)); add(640)
            // then dead: zero forever (script exhausted, source never exhausts)
        }
        val source = ScriptedSource(script, exhaustAtEnd = false, beforeRead = { i ->
            clock.advanceMs(STEP_MS)
            if (i >= SAFETY_VALVE_READS) dec.cancel()
        })

        val result = runLoop(dec, source)

        assertNull(result)
        assertEquals(MeasureEndReason.STALLED, dec.endReason)
        val deadFromMs = (script.size) * STEP_MS
        assertTrue(
            "the stall must be measured from the last frame-bearing read, not from the start (ended at ${clock.elapsedMs} ms, dead from $deadFromMs ms)",
            clock.elapsedMs >= deadFromMs + LOCAL_CEILING_MS - STEP_MS,
        )
    }

    // =========================================================================
    // I3 — cancel wins, whatever else happened
    // =========================================================================

    // TA1: the starving source calls decoder.cancel() on its third read, well under the ceiling; asserts null and
    //      endReason CANCELLED (the cancel check at the top of the loop wins over the starvation retry).
    // TA2: a track the listener skipped, or the queue left, while its decode was starved is dropped quietly and is not
    //      charged as a failure.
    // TA3: I3 and L2 — a cancelled decode is never charged.
    @Test
    fun `cancel during a stall reports CANCELLED, not STALLED`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val source = starvingSource(dec, clock, extra = { i -> if (i == 2) dec.cancel() })

        val result = runLoop(dec, source)

        assertNull(result)
        assertEquals(MeasureEndReason.CANCELLED, dec.endReason)
        assertTrue("cancel must land before the ceiling (${clock.elapsedMs} ms)", clock.elapsedMs < LOCAL_CEILING_MS)
    }

    // TA1: the cancel is requested inside the very read whose clock reading crosses the ceiling, so the stall check
    //      and a set cancelledFlag meet in the same iteration; asserts endReason CANCELLED.
    // TA2: a listener's skip that lands in the same instant the fuse fires costs the track nothing: no failure row.
    // TA3: I3 — "cancelledFlag set => endReason == CANCELLED, whatever else happened" (campaign section 4.2:
    //      cancelledFlag is read first when classifying).
    @Test
    fun `a cancel that lands in the iteration the ceiling is crossed is still CANCELLED`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        // Clock advances one step per read: first zero read is call 0 (t = 1 s), the ceiling is crossed on call 5
        // (t = 6 s, 5 s after the first zero read). Cancel from that read onward, so the flag is set in the very
        // iteration whose stall check fires (and, were the fuse a read late, at the next loop top).
        val source = starvingSource(dec, clock, extra = { i -> if (i >= 5) dec.cancel() })

        val result = runLoop(dec, source)

        assertNull(result)
        assertEquals("cancelledFlag is read first when classifying", MeasureEndReason.CANCELLED, dec.endReason)
    }

    // TA1: the source cancels the decoder and then throws from readInterleaved (a teardown exception racing the
    //      cancel); asserts null and CANCELLED. The control throws with no cancel and asserts FAILED.
    // TA2: a decode torn down because the listener moved on is not charged; a decode that genuinely threw is.
    // TA3: I3 (cancel first) and L2 (FAILED is charged).
    @Test
    fun `a cancel racing a thrown exception is CANCELLED and a plain throw is FAILED`() {
        val clock = FakeClock()
        val racing = decoder(clock)
        val racingSource = ScriptedSource(listOf(640, 640, 640), exhaustAtEnd = true, beforeRead = { i ->
            if (i == 1) {
                racing.cancel()
                throw RuntimeException("teardown exception racing the cancel")
            }
        })
        assertNull(runLoop(racing, racingSource))
        assertEquals(MeasureEndReason.CANCELLED, racing.endReason)

        val plain = decoder(clock)
        val plainSource = ScriptedSource(listOf(640, 640, 640), exhaustAtEnd = true, beforeRead = { i ->
            if (i == 1) throw RuntimeException("a genuine decode failure")
        })
        assertNull(runLoop(plain, plainSource))
        assertEquals(MeasureEndReason.FAILED, plain.endReason)
    }

    // =========================================================================
    // End reasons on the remaining loop exits; no stale reason on a reused instance
    // =========================================================================

    // TA1: a source with real signal and a clean end of stream; asserts a non-null Result and MEASURED.
    // TA2: a healthy track is measured and its failure streak cleared.
    // TA3: I4 (MEASURED => cleared) — the reason the queue arm reads.
    @Test
    fun `a clean decode reports MEASURED`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val source = ScriptedSource(List(6) { 640 }, exhaustAtEnd = true, beforeRead = {})

        assertNotNull(runLoop(dec, source))
        assertEquals(MeasureEndReason.MEASURED, dec.endReason)
    }

    // TA1: a source that is exhausted before yielding a single frame, so the accumulator has nothing to finish;
    //      asserts a null Result and endReason FAILED (the no-measurable-value return, :781-788).
    // TA2: a file with no audio in it is charged as unreadable, then parked, rather than retried forever.
    // TA3: campaign section 4.2 — every `return null` sets the reason; no-measurable-value is FAILED.
    @Test
    fun `a stream with no measurable value reports FAILED`() {
        val clock = FakeClock()
        val dec = decoder(clock)
        val source = ScriptedSource(emptyList(), exhaustAtEnd = true, beforeRead = {})

        assertNull(runLoop(dec, source))
        assertEquals(MeasureEndReason.FAILED, dec.endReason)
    }

    // TA1: one decoder instance is handed three tracks in turn. A first starved decode ends STALLED; a second clean
    //      decode on the SAME instance must read MEASURED; then measure() on a source that cannot be opened must read
    //      FAILED, never the STALLED left by an earlier track.
    // TA2: a factory or test that reuses a decoder never charges one track for the previous track's stall.
    // TA3: campaign section 4.2 — the reason is reset at measure entry, not at construction.
    @Test
    fun `a reused instance carries no stale reason from the previous track`() {
        val clock = FakeClock()
        val dec = decoder(clock)

        assertNull(runLoop(dec, starvingSource(dec, clock)))
        assertEquals(MeasureEndReason.STALLED, dec.endReason)

        assertNotNull(runLoop(dec, ScriptedSource(List(6) { 640 }, exhaustAtEnd = true, beforeRead = {})))
        assertEquals("a clean decode on a reused instance overwrites the stale STALLED", MeasureEndReason.MEASURED, dec.endReason)

        // Stale STALLED again, then the real entrypoint on an unopenable source.
        val clock2 = FakeClock()
        val dec2 = decoder(clock2)
        assertNull(runLoop(dec2, starvingSource(dec2, clock2)))
        assertEquals(MeasureEndReason.STALLED, dec2.endReason)
        // (cancelledFlag of dec2 is still false: the loop's fuse never sets it.)
        val result = dec2.measure(
            uriString = "content://com.example.nonexistent/unresolvable",
            displayName = "Reused",
            requestMimeType = null,
            producerPriority = 5,
        )
        assertNull(result)
        assertEquals("measure() resets the reason at entry; the unopenable source is FAILED", MeasureEndReason.FAILED, dec2.endReason)
    }

    // =========================================================================
    // Each early-return null path of measure() is FAILED (CANCELLED if the flag is set)
    // =========================================================================

    private fun measureOf(dec: LoudnessMeasurementDecoder, uri: String, mime: String?, compression: String? = null) =
        dec.measure(
            uriString = uri,
            displayName = "early-return",
            requestMimeType = mime,
            producerPriority = 5,
            requestCompressionType = compression,
        )

    // TA1: calls measure() with no MIME hint on a content URI nothing backs, so probeMimeType resolves null
    //      (:312); asserts null and FAILED.
    // TA2: a file the engine cannot even identify is charged and parked, not retried on every re-anchor.
    // TA3: campaign section 4.2 — the unprobeable-MIME return is FAILED.
    @Test
    fun `an unprobeable MIME is FAILED`() {
        val dec = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
        assertNull(measureOf(dec, "content://com.example.nonexistent/unresolvable", mime = null))
        assertEquals(MeasureEndReason.FAILED, dec.endReason)
    }

    // TA1: measure() on a flac MIME whose content URI cannot be opened, so the pipeline open fails (:358); asserts
    //      null and FAILED.
    // TA2: a file that will not open is charged and parked.
    // TA3: campaign section 4.2 — the pipeline-open return is FAILED.
    @Test
    fun `a pipeline-open failure is FAILED`() {
        val dec = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
        assertNull(measureOf(dec, "content://com.example.nonexistent/unreachable.flac", mime = "audio/flac"))
        assertEquals(MeasureEndReason.FAILED, dec.endReason)
    }

    // TA1: measure() on a DSD MIME and on a WVDSD compressionType whose header cannot be parsed (the DSD arm's
    //      header-parse / byte-source returns, :506-536); asserts null and FAILED for each.
    // TA2: an unreadable DSD file is charged and parked, as an unreadable PCM file is, never retried forever.
    // TA3: campaign section 4.2 — the DSD-arm returns are FAILED.
    @Test
    fun `DSD-arm early returns are FAILED`() {
        val byMime = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
        assertNull(measureOf(byMime, "content://com.example.nonexistent/unreachable.dsf", mime = "audio/dsf"))
        assertEquals(MeasureEndReason.FAILED, byMime.endReason)

        val byCompression = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
        assertNull(measureOf(byCompression, "content://com.example.nonexistent/unreachable.wv", mime = "audio/x-wavpack", compression = "WVDSD"))
        assertEquals(MeasureEndReason.FAILED, byCompression.endReason)
    }

    // TA1: cancel() is called BEFORE measure() on each of the unprobeable, pipeline-open and DSD arms (the
    //      cancelledFlag early returns at :395 and :471 and the null returns that follow a set flag); asserts every
    //      one reports CANCELLED rather than FAILED.
    // TA2: a track abandoned before its decode began is never charged.
    // TA3: I3 — cancelledFlag is read first.
    @Test
    fun `a cancel set before measure is CANCELLED on every early-return path`() {
        val cases = listOf(
            Triple("content://com.example.nonexistent/unresolvable", null as String?, null as String?),
            Triple("content://com.example.nonexistent/unreachable.flac", "audio/flac", null),
            Triple("content://com.example.nonexistent/unreachable.dsf", "audio/dsf", null),
            Triple("content://com.example.nonexistent/unreachable.wv", "audio/x-wavpack", "WVDSD"),
        )
        for ((uri, mime, compression) in cases) {
            val dec = LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication())
            dec.cancel()
            assertNull("uri=$uri", measureOf(dec, uri, mime, compression))
            assertEquals("uri=$uri: cancel wins over FAILED", MeasureEndReason.CANCELLED, dec.endReason)
        }
    }

    // TA1: STRUCTURAL (no JVM path reaches the loop through measure(): the PCM arm needs the native FLAC/FFmpeg
    //      library and the DSD arm a native decimator; the resolver is constructed inside measure() with no seam).
    //      Reads LoudnessMeasurementDecoder.kt with comment lines blanked and asserts: exactly two loop call sites
    //      (the PCM arm and the DSD arm), each passing `networkSourced = PrewarmController.isHttpUri(uriString)`
    //      inside its own runAccumulationLoop( ... ) argument list; and, in AssayDecodeDriver.kt, that the ceiling is
    //      starvationTimeoutNsFor(PrewarmController.isHttpUri(song.uri)). Positive control: the regexes match a
    //      planted good call and reject a planted call with networkSourced = false.
    //      The BEHAVIOUR of both ceilings is proven above (loop: 5 s / 30 s) and in AssayDecodeDriverStallTest
    //      (assay, through the real run()); this pins the one link between uri and ceiling the loop tests cannot see.
    // TA2: an http track measured by the scanner is given the network's 30 s, and a local file is cut at 5 s; a
    //      revert of either call site to the local ceiling would park slow network tracks as dead.
    // TA3: I7 and L5; the idiom of DsdDecimatorConstructionCensusSourceGrepTest (structural witness where a JVM
    //      cannot reach). The narrowest real witness left is a device run on an http track.
    @Test
    fun `both measure arms pass the uri's network flag to the loop, and the assay derives its ceiling from song uri`() {
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        fun code(rel: String) = java.io.File(root, "com/voxmachinaaudio/player/$rel").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")

        val call = Regex("""(?<!fun )runAccumulationLoop\((?:(?!\)\s*\{)[\s\S])*?\)\s*\{""")
        val good = Regex("""networkSourced\s*=\s*PrewarmController\.isHttpUri\(uriString\)""")
        val planted = "x = runAccumulationLoop(a, b, networkSourced = PrewarmController.isHttpUri(uriString),\n) {\n}\n" +
            "y = runAccumulationLoop(a, b, networkSourced = false,\n) {\n}"
        val plantedCalls = call.findAll(planted).map { it.value }.toList()
        assertEquals(2, plantedCalls.size)
        assertEquals("positive control: only the good call matches", 1, plantedCalls.count { good.containsMatchIn(it) })

        val decoder = code("data/loudness/LoudnessMeasurementDecoder.kt")
        val calls = call.findAll(decoder).map { it.value }.toList()
        assertEquals("the PCM arm and the DSD arm: exactly two loop call sites", 2, calls.size)
        // G3a: the DSD arm names the flag once (`val networkSourced = PrewarmController.isHttpUri(uriString)`) because it also
        // feeds the bounded read ceiling, and passes the local; the link from uri to flag is the same, so a call site is
        // good if it passes the expression directly or passes the local that is defined as that expression.
        val localFlag = Regex("""val\s+networkSourced\s*=\s*PrewarmController\.isHttpUri\(uriString\)""")
        val viaLocal = Regex("""networkSourced\s*=\s*networkSourced\b""")
        for (c in calls) {
            assertTrue(
                "each call site passes the uri's network flag: $c",
                good.containsMatchIn(c) || (viaLocal.containsMatchIn(c) && localFlag.containsMatchIn(decoder)),
            )
        }
        assertTrue(
            "the bounded DSD read ceiling comes from the same flag",
            Regex("""ceilingNs\s*=\s*PacedStreamingSession\.starvationTimeoutNsFor\(networkSourced\)""").containsMatchIn(decoder),
        )

        val assay = code("audio/assay/AssayDecodeDriver.kt")
        assertTrue(
            "the assay ceiling comes from song.uri",
            Regex("""starvationTimeoutNsFor\(\s*PrewarmController\.isHttpUri\(song\.uri\)\s*\)""").containsMatchIn(assay),
        )
    }
}
