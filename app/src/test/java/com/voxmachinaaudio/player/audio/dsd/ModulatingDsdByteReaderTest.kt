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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.FinishResult
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.ProcessResult
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Rite of the Shaped Bit, Gate 2-A - [ModulatingDsdByteReader] driven on the host JVM over a
 * SCRIPTED fake of the modulating unit ([DsdModulatorApi]) and a scripted seekable decoder.
 *
 * The fake models the unit's contract (planar output, `(consumed > 0, 0 bytes)` legal during the
 * leading-delay trim, finish-until-done, cumulative counters, close-then-throw), so every test
 * below exercises the reader's real loop, not a mock of it. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ModulatingDsdByteReaderTest {

    // ---- fakes: see ModulationFakes.kt (shared with the factory and door tests) ----

    private fun reader(
        source: ScriptedPcmSource,
        unit: ScriptedModulatorUnit,
        target: DsdRate = DsdRate.DSD64,
        clock: () -> Long = System::nanoTime,
    ) = ModulatingDsdByteReader(
        decoder = source,
        target = target,
        feed = source,
        modulatorFactory = DsdModulatorFactory { _, _, _ -> unit },
        nanoClock = clock,
    )

    /** One planar chunk, checked for stride = bytes returned. */
    private fun readChecked(r: ModulatingDsdByteReader, channels: Int, budget: Int, expect: (Int, Int) -> Byte): Int {
        val out = ByteArray(budget * channels)
        val n = r.readBytes(out, budget)
        return n.also {
            for (c in 0 until channels) for (i in 0 until it) {
                assertEquals("plane $c byte $i (stride must equal the bytes returned, $it)", expect(c, i), out[c * it + i])
            }
        }
    }

    // ---- tests -------------------------------------------------------------------------------

    /**
     * TA1 (what tested): Drives a 1000-frame stereo source through the reader at a 1000-byte budget
     *   against a unit that emits 8 bytes per frame and a 10-byte tail; each call's planes are checked
     *   byte-for-byte against the unit's deterministic sequence at stride = the bytes returned, and
     *   `isExhausted` is read after every call.
     * TA2 (user-observable): A modulated track reaches the DAC complete and in order - both channels
     *   carry their own bytes, none are swapped or shifted - and the track ends only after its last
     *   bytes were delivered.
     * TA3 (semantics): The [DsdByteReader] planar contract (stride = bytes returned) and reader rule 2
     *   (finish to done; every tail byte before `isExhausted`) of [ModulatingDsdByteReader]; `charter.I`
     *   fidelity truth (no byte dropped, none invented).
     */
    @Test
    fun `a track drains complete and planar and is exhausted only after its tail`() {
        val source = ScriptedPcmSource(totalFrames = 1000)
        val unit = ScriptedModulatorUnit(channels = 2, tailBytes = 10)
        val r = reader(source, unit)
        val total = 8010
        var consumed = 0
        var calls = 0
        while (!r.isExhausted && calls < 100) {
            val start = consumed
            val n = readChecked(r, 2, 1000) { c, i -> modulationTag(c, start + i) }
            consumed += n
            calls++
            if (consumed < total) assertFalse("exhausted before the last byte was delivered", r.isExhausted)
        }
        assertEquals(total, consumed)
        assertTrue(r.isExhausted)
        assertEquals("finish was called until done", 0, unit.tailLeft)
        assertEquals(0, r.readBytes(ByteArray(2000), 1000))
    }

    /**
     * TA1 (what tested): A unit whose leading group delay (500 frames) exceeds one 10 ms feed cap
     *   (441 frames at 44.1 kHz) returns `(441 consumed, 0 bytes)` on its first call; asserts the
     *   reader keeps feeding inside the same `readBytes` and returns the full 64-byte budget, with no
     *   starvation counted. Repeats after `seekTo` (the reset re-arms the trim).
     * TA2 (user-observable): The start of a track and the first moment after a seek are not lost to
     *   the modulator's settling: playback begins at the requested position rather than stalling.
     * TA3 (semantics): Reader rule 3 - `(frames > 0, 0 bytes)` is legal, never starvation; the unit
     *   contract in [DsdModulatorApi].
     */
    @Test
    fun `a zero-byte result during the leading trim is fed through, not read as starvation`() {
        val source = ScriptedPcmSource(totalFrames = 50_000)
        val unit = ScriptedModulatorUnit(channels = 2, leadingDelayFrames = 500)
        val r = reader(source, unit)
        assertEquals(64, readChecked(r, 2, 64) { c, i -> modulationTag(c, i) })
        assertEquals(441, unit.processResults[0].framesConsumed)
        assertEquals("the first call produced nothing (the trim)", 0, unit.processResults[0].bytesPerChannel)
        assertEquals("no starvation was counted", 0L, r.diagnostics().decoderZeroReads)

        val processedBefore = unit.processResults.size
        r.seekTo(0)
        assertEquals(1, unit.resets)
        val base = unit.emitted
        assertEquals(64, readChecked(r, 2, 64) { c, i -> modulationTag(c, base + i) })
        assertEquals(0, unit.processResults[processedBefore].bytesPerChannel)
    }

    /**
     * TA1 (what tested): A unit returning `(0 frames consumed, 0 bytes)` for a positive frame count
     *   and a positive budget makes `readBytes` throw [IllegalStateException] naming "no progress".
     * TA2 (user-observable): A defective modulator surfaces as a typed track failure instead of a
     *   silent hang of the transport.
     * TA3 (semantics): Reader rule 3 (a typed error, never a spin) and the unit contract; `charter.I`
     *   (never hide truth).
     */
    @Test
    fun `no progress from the unit is a typed error`() {
        val source = ScriptedPcmSource(totalFrames = 1000)
        val unit = ScriptedModulatorUnit(channels = 2)
        unit.processHook = { ProcessResult(0, 0, 0, 0, 0) }
        val r = reader(source, unit)
        val e = assertThrows(IllegalStateException::class.java) { r.readBytes(ByteArray(128), 64) }
        assertTrue(e.message!!.contains("no progress"))
    }

    /**
     * TA1 (what tested): With a 25-byte tail and a 10-byte caller budget the tail leaves in three
     *   calls (10, 10, 5); `isExhausted` is false after the first two and true after the third. A unit
     *   whose finish returns `(0 bytes, not done)` forever makes the reader throw after 64 idle calls.
     * TA2 (user-observable): The last milliseconds of a modulated track are delivered across however
     *   many reads the pipeline makes, and a unit that cannot finish fails the track instead of
     *   hanging the end of it.
     * TA3 (semantics): Reader rule 2 (finish before exhausted) and the bounded-wait rule for a broken
     *   unit; the unit's finish-until-done contract.
     */
    @Test
    fun `the tail is delivered across calls before exhausted, and an idle finish is bounded`() {
        val source = ScriptedPcmSource(totalFrames = 0)
        val unit = ScriptedModulatorUnit(channels = 2, tailBytes = 25)
        val r = reader(source, unit)
        var base = 0
        for ((index, expected) in listOf(10, 10, 5).withIndex()) {
            val start = base
            assertEquals(expected, readChecked(r, 2, 10) { c, i -> modulationTag(c, start + i) })
            base += expected
            assertEquals("exhausted only on the call that delivered the last byte", index == 2, r.isExhausted)
        }

        val stuck = ScriptedModulatorUnit(channels = 2)
        stuck.finishHook = { FinishResult(0, false, 0, 0, 0) }
        val r2 = reader(ScriptedPcmSource(totalFrames = 0), stuck)
        assertThrows(IllegalStateException::class.java) { r2.readBytes(ByteArray(20), 10) }
        assertEquals("65 idle finishes: the 65th trips the bound", 65, stuck.finishBudgets.size)
    }

    /**
     * TA1 (what tested): Against a 20 000-byte caller budget on a 44.1 kHz stereo source into DSD64,
     *   records every call into the unit: no call is given more than 441 frames (10 ms) or 3528 output
     *   bytes per channel (10 ms of DSD64), yet the reader still returns the whole 20 000 bytes. The
     *   same cap scales for a 48 kHz source into DSD128 (480 frames, 7056 bytes).
     * TA2 (user-observable): A seek or a stop never waits behind a long native call; a track change or
     *   scrub during a modulated track responds in milliseconds.
     * TA3 (semantics): Reader rule 6 (per-call cap, about 10 ms in and out) and rule 5 (a short
     *   per-handle mutex wait for the closing thread).
     */
    @Test
    fun `no native call exceeds ten milliseconds of frames or bytes, and a large budget is still filled`() {
        val source = ScriptedPcmSource(totalFrames = 4000)
        val unit = ScriptedModulatorUnit(channels = 2)
        val r = reader(source, unit)
        assertEquals(20_000, readChecked(r, 2, 20_000) { c, i -> modulationTag(c, i) })
        assertTrue(unit.processCalls.size > 1)
        assertTrue("frames per call <= 441", unit.processCalls.all { it.first <= 441 })
        assertTrue("budget per call <= 3528", unit.processCalls.all { it.second <= 3528 })

        val source48 = ScriptedPcmSource(sampleRateHz = 48_000, totalFrames = 4000)
        val unit48 = ScriptedModulatorUnit(channels = 2)
        val r48 = reader(source48, unit48, target = DsdRate.DSD128)
        assertEquals(30_000, readChecked(r48, 2, 30_000) { c, i -> modulationTag(c, i) })
        assertTrue(unit48.processCalls.all { it.first <= 480 })
        assertTrue(unit48.processCalls.all { it.second <= 7056 })
    }

    /**
     * TA1 (what tested): Seeks a 44.1 kHz DSD64 reader to byte 1 000 000 (source frame 125 000) and a
     *   48 kHz DSD64 reader to byte 1 000 001; checks the decoder was positioned at the multiply-first
     *   frame (independently computed with BigInteger), the returned landed offset is the start of
     *   that frame and never past the request, the unit was reset exactly once, and pending frames
     *   were dropped (the first post-seek call is fed a fresh 441-frame chunk from the new position).
     * TA2 (user-observable): Scrubbing in a modulated track lands where the listener pointed, to the
     *   frame, with the timeline neither drifting nor repeating old audio.
     * TA3 (semantics): Reader rule 1 (the reset happens only in `seekTo`) and the timeline law of
     *   [ModulatedTimeline] (Long multiply-first, landed offset returned).
     */
    @Test
    fun `seek maps the byte offset to a source frame multiply-first and returns the landed offset`() {
        val source = ScriptedPcmSource(totalFrames = 200_000)
        val unit = ScriptedModulatorUnit(channels = 2)
        val r = reader(source, unit)
        readChecked(r, 2, 8) { c, i -> modulationTag(c, i) } // leaves pending frames in the reader
        val landed = r.seekTo(1_000_000L)
        assertEquals(listOf(125_000L), source.seeks)
        assertEquals(1_000_000L, landed)
        assertEquals(1, unit.resets)
        val callsBefore = unit.processCalls.size
        r.readBytes(ByteArray(16), 8)
        assertEquals("pending frames were dropped: the first call is a fresh chunk", 441, unit.processCalls[callsBefore].first)
        assertEquals(125_441L, source.position)

        val source48 = ScriptedPcmSource(sampleRateHz = 48_000, totalFrames = 400_000)
        val r48 = reader(source48, ScriptedModulatorUnit(channels = 2))
        val request = 1_000_001L
        val expectedFrame = BigInteger.valueOf(request).multiply(BigInteger.valueOf(48_000)).divide(BigInteger.valueOf(352_800)).toLong()
        val expectedLanded = BigInteger.valueOf(expectedFrame).multiply(BigInteger.valueOf(352_800)).add(BigInteger.valueOf(47_999)).divide(BigInteger.valueOf(48_000)).toLong()
        val landed48 = r48.seekTo(request)
        assertEquals(listOf(expectedFrame), source48.seeks)
        assertEquals(expectedLanded, landed48)
        assertTrue("landed never passes the request", landed48 <= request)
    }

    /**
     * TA1 (what tested): The unit reports cumulative counters (3 overloads, 2 clips, 1 non-finite) in
     *   every result; asserts [ModulatingDsdByteReader.diagnostics] publishes them (including those
     *   from a zero-byte trim call), that they survive `seekTo`'s reset, that frames fed, bytes
     *   produced and read calls count what happened, and that reading diagnostics makes no call into
     *   the unit.
     * TA2 (user-observable): The Engine's diagnostics report how often the modulator clipped or
     *   overloaded for the track playing, without the report itself disturbing playback.
     * TA3 (semantics): Reader rule 4 (counters are loop events, volatile, survive reset, never read
     *   from the native unit by the reader's diagnostics); `charter.I` (the readout is truth).
     */
    @Test
    fun `counters are published from results, survive a seek, and diagnostics never touch the unit`() {
        val source = ScriptedPcmSource(totalFrames = 100_000)
        val unit = ScriptedModulatorUnit(channels = 2, leadingDelayFrames = 500)
        unit.overloads = 3; unit.clips = 2; unit.nonFinite = 1
        val r = reader(source, unit)
        r.readBytes(ByteArray(128), 64)
        val d = r.diagnostics()
        assertEquals(3L, d.overloads); assertEquals(2L, d.clips); assertEquals(1L, d.nonFinite)
        assertEquals(64L, d.bytesProduced)
        assertEquals(1L, d.readCalls)
        assertTrue(d.framesFed >= 441)
        val callsBefore = unit.processCalls.size
        r.diagnostics(); r.diagnostics()
        assertEquals(callsBefore, unit.processCalls.size)
        r.seekTo(0)
        val after = r.diagnostics()
        assertEquals(3L, after.overloads); assertEquals(2L, after.clips); assertEquals(1L, after.nonFinite)
    }

    /**
     * TA1 (what tested): A decoder that returns 0 frames three times while not exhausted makes three
     *   `readBytes` calls return 0 with `isExhausted` false and `decoderZeroReads` == 3; the fourth
     *   call produces bytes.
     * TA2 (user-observable): A slow source (a network stream that has not delivered yet) pauses the
     *   modulated stream without ending the track.
     * TA3 (semantics): The [DsdByteReader] contract ("may return 0 with isExhausted false; the
     *   pipeline retries") and reader rule 3 (starvation is the decoder's, counted, not the unit's).
     */
    @Test
    fun `a starved decoder returns zero without exhausting and is counted`() {
        val source = ScriptedPcmSource(totalFrames = 5000)
        source.zeroReadsToServe = 3
        val r = reader(source, ScriptedModulatorUnit(channels = 2))
        repeat(3) {
            assertEquals(0, r.readBytes(ByteArray(128), 64))
            assertFalse(r.isExhausted)
        }
        assertEquals(3L, r.diagnostics().decoderZeroReads)
        assertEquals(64, readChecked(r, 2, 64) { c, i -> modulationTag(c, i) })
    }

    /**
     * TA1 (what tested): The unit throws [IllegalStateException] from `process` after the reader was
     *   closed DURING the call (the close arrives from another thread): the reader returns 0, the
     *   decoder and the unit are NOT closed while the call is in flight, and each is closed exactly
     *   once when the call exits. The same exception with the reader still open propagates.
     * TA2 (user-observable): Skipping or stopping while a modulated track is being produced never
     *   crashes the app and never tears a decoder down under its own read.
     * TA3 (semantics): Reader rule 5 (close never releases under a call in flight; an ISE is swallowed
     *   only when closed).
     */
    @Test
    fun `a close during a call defers the release and swallows only that exception`() {
        val source = ScriptedPcmSource(totalFrames = 5000)
        val unit = ScriptedModulatorUnit(channels = 2)
        lateinit var r: ModulatingDsdByteReader
        var decoderClosesInsideCall = -1
        var unitClosesInsideCall = -1
        unit.processHook = {
            r.close()
            decoderClosesInsideCall = source.closes
            unitClosesInsideCall = unit.closes
            throw IllegalStateException("native handle closed")
        }
        r = reader(source, unit)
        assertEquals(0, r.readBytes(ByteArray(128), 64))
        assertEquals("decoder not closed under the call in flight", 0, decoderClosesInsideCall)
        assertEquals("unit not closed under the call in flight", 0, unitClosesInsideCall)
        assertEquals(1, source.closes)
        assertEquals(1, unit.closes)

        val unit2 = ScriptedModulatorUnit(channels = 2)
        unit2.processHook = { throw IllegalStateException("not closed: a real fault") }
        val r2 = reader(ScriptedPcmSource(totalFrames = 5000), unit2)
        assertThrows(IllegalStateException::class.java) { r2.readBytes(ByteArray(128), 64) }
    }

    /**
     * TA1 (what tested): A close that lands DURING the first unit call of a large request (a budget of
     *   20 000 bytes per channel against a per-call cap of 3 528 bytes = 10 ms of DSD64 at 352 800 bytes
     *   per second, hand-figured: 2 822 400 / 8 x 0.010) stops the fill at that call: the unit is called
     *   exactly once (not ~6 times), the bytes of that one call are returned (more than 0 and at most the
     *   cap), and the decoder and the unit are released once the call returns.
     * TA2 (user-observable): Stopping or skipping a modulated track waits for at most one short native
     *   call, never for the remainder of a large read.
     * TA3 (semantics): Reader rule 6 (`closed` is tested between calls, before every step).
     */
    @Test
    fun `a close during a large request ends the fill after the call in flight`() {
        val source = ScriptedPcmSource(totalFrames = 10_000_000)
        val unit = ScriptedModulatorUnit(channels = 2)
        lateinit var r: ModulatingDsdByteReader
        unit.processHook = { r.close(); null }
        r = reader(source, unit)
        val out = ByteArray(2 * 20_000)
        val n = r.readBytes(out, 20_000)
        assertEquals("one unit call only", 1, unit.processCalls.size)
        assertTrue("that call's bytes are returned (cap 3 528)", n in 1..3_528)
        assertEquals(1, unit.closes)
        assertEquals(1, source.closes)
    }

    /**
     * TA1 (what tested): Closing an idle reader closes decoder and unit once; a second close is a
     *   no-op; `readBytes` after close returns 0 and `seekTo` after close returns the landed offset
     *   without touching the decoder or the unit.
     * TA2 (user-observable): Stopping a track releases its decoder promptly, and a late seek from a
     *   scrub gesture on a finished track is harmless.
     * TA3 (semantics): Reader rule 5 (idempotent teardown); [DsdByteReader.close] idempotence relied on
     *   by `BufferedDsdByteSourcePipeline.stopAndJoin`.
     */
    @Test
    fun `close is idempotent and a closed reader is inert`() {
        val source = ScriptedPcmSource(totalFrames = 5000)
        val unit = ScriptedModulatorUnit(channels = 2)
        val r = reader(source, unit)
        r.close(); r.close()
        assertEquals(1, source.closes)
        assertEquals(1, unit.closes)
        assertEquals(0, r.readBytes(ByteArray(128), 64))
        assertEquals("byte 8 is the start of source frame 1 at 44.1 kHz into DSD64", 8L, r.seekTo(8L))
        assertTrue("no seek reached the decoder after close", source.seeks.isEmpty())
        assertEquals(0, unit.resets)
    }

    /**
     * TA1 (what tested): A mono feed (1 channel) produces a single plane with the unit's bytes in
     *   order; a 3-channel feed is refused at construction with [IllegalArgumentException].
     * TA2 (user-observable): A mono recording is modulated as mono (then fanned to the stereo wire by
     *   the session), and a multichannel source never reaches the unit un-downmixed.
     * TA3 (semantics): [DsdModulatorSupport.MAX_CHANNELS] (the unit models 1 or 2 channels); reader
     *   precondition on the feed.
     */
    @Test
    fun `a mono feed is one plane and more than two channels is refused`() {
        val mono = ScriptedPcmSource(channelCount = 1, totalFrames = 2000)
        val r = reader(mono, ScriptedModulatorUnit(channels = 1))
        assertEquals(100, readChecked(r, 1, 100) { c, i -> modulationTag(c, i) })
        assertEquals(1, r.channelCount)

        val surround = ScriptedPcmSource(channelCount = 3, totalFrames = 100)
        assertThrows(IllegalArgumentException::class.java) { reader(surround, ScriptedModulatorUnit(channels = 3)) }
    }

    /**
     * TA1 (what tested): The reader's identity properties: `dsdRateHz` is the target's bit rate,
     *   `dsdRate` is the target, `isSeekable` is true, and an output array smaller than
     *   `bytesPerChannel * channels` is refused with [IllegalArgumentException].
     * TA2 (user-observable): The pipeline sizes its ring and its transport for the DSD rate the
     *   listener chose, and a sizing mistake fails loudly instead of corrupting audio.
     * TA3 (semantics): The [DsdByteReader] interface contract.
     */
    @Test
    fun `identity properties follow the target and an undersized output is refused`() {
        val r = reader(ScriptedPcmSource(totalFrames = 100), ScriptedModulatorUnit(channels = 2), target = DsdRate.DSD256)
        assertEquals(DsdRate.DSD256.bitRateHz, r.dsdRateHz)
        assertEquals(DsdRate.DSD256, r.dsdRate)
        assertTrue(r.isSeekable)
        assertThrows(IllegalArgumentException::class.java) { r.readBytes(ByteArray(10), 64) }
    }
}
