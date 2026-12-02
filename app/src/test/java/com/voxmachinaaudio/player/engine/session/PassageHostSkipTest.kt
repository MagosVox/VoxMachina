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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.session.PassageSeam.St
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Woven Passage, G2 (the skip fade): the [PassageHost]'s SECOND FILLER - a skip-loaded MIX that reads A
 * from the segment the T14 rite withdrew from the transport ring (CII-10 JVM; CII-2a/2b/2c; CII-4 host half). Pure
 * JVM, one thread, the REAL host driven through [PassageSeam.HostRig] (the way the assembler drives it).
 *
 * Hand-figured at 8 kHz stereo S16_LE (4 bytes per frame), chunk 256, floor = max(20 ms = 160, one chunk) = 256:
 *   A frame k carries the packed integer code 1000 + 5k on the left and its negative on the right (distinct per
 *   frame, so a repeated, lost or reordered A frame is visible); its float is code / 32767 (the packer's scale);
 *   B frame j carries 0.25 + j * 1e-5 on the left and its negative on the right.
 *   The segment (fold 2: one per session, sized for MAX_SKIP_SECONDS = 3) is (3000 + 1000 ms) * 8 * 4 B = 128000 B. A withdrawal of W = 3000 frames with
 *   Sf = 1200: span = min(1200, 3000) = 1200; the raw-prefix budget = (3000 - 1200) / 256 * 256 = 1792 frames
 *   (7 chunks); A's frames [1792, 2992) are the mixed ones when the prefix is taken in full, [0, 1200) when not.
 * The A side of every expected sample is decoded from the bytes by the test's own code (code / 32767), the mix by
 * the production-independent [PassageSeam.oracle]; nothing is read back from the unpacker or the mix under test.
 * Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class PassageHostSkipTest {

    private val ch = 2
    private val rate = 8_000
    private val chunk = PassageSeam.RIG_CHUNK
    private val spec = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 2, bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE, endpointAddress = 0x07, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun code(k: Int) = 1000 + 5 * k
    private fun aVal(k: Int) = code(k) / 32_767.0f
    private fun bVal(j: Int) = 0.25f + j * 1e-5f

    private fun bRun(from: Int, n: Int) = FloatArray(n * ch) { idx ->
        val f = from + idx / ch
        if (idx % ch == 0) bVal(f) else -bVal(f)
    }

    /** A rig whose host has its skip segment, filled with [frames] frames of A. */
    private fun rigWithSegment(frames: Int): PassageSeam.HostRig {
        val rig = PassageSeam.HostRig(ch, rate)
        rig.host.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        val seg = rig.host.skipSegmentBuffer!!
        for (k in 0 until frames) {
            seg.putShort(k * 4, code(k).toShort())
            seg.putShort(k * 4 + 2, (-code(k)).toShort())
        }
        return rig
    }

    /** The packed bytes of A frames [from, from + n), as the test encodes them (little-endian S16). */
    private fun aBytes(from: Int, n: Int): ByteArray {
        val out = ByteArray(n * 4)
        for (i in 0 until n) {
            val l = code(from + i); val r = -code(from + i)
            out[i * 4] = (l and 0xFF).toByte(); out[i * 4 + 1] = ((l shr 8) and 0xFF).toByte()
            out[i * 4 + 2] = (r and 0xFF).toByte(); out[i * 4 + 3] = ((r shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Feeds [n] frames of B from frame [from] and asserts every returned frame against the mix of A frame (aBase + j) and B frame j. */
    private fun feedAndCheck(rig: PassageSeam.HostRig, from: Int, n: Int, aBase: Int, span: Int) {
        var j = from
        val end = from + n
        while (j < end) {
            val m = minOf(chunk, end - j)
            val o = rig.feed(bRun(j, m))
            assertEquals("1:1 at $j", m, o.size / ch)
            for (f in 0 until m) {
                val idx = j + f
                val expect = if (idx < span) PassageSeam.oracle(aVal(aBase + idx), bVal(idx), idx, span, 1f).toFloat() else bVal(idx)
                assertEquals("frame $idx L", expect, o[f * ch], 5e-6f)
                assertEquals("frame $idx R", -expect, o[f * ch + 1], 5e-6f)
            }
            j += m
        }
    }

    /**
     * TA1 (what tested): With W = 3000 A frames withdrawn and Sf = 1200 (`loadSkip(12000 B, 1200)` returns 1200;
     *   the host is MIX, `skipActive`, `mixSpanFrames` 1200, `heldFrames` 1200), 2000 frames of B fed through
     *   `process`: every returned frame j < 1200 equals the oracle of (A frame j decoded from the segment's bytes,
     *   B frame j, j, 1200, cA 1) on both channels to 5e-6 - so each of A's first 1200 frames is used exactly once
     *   and in order (their codes are distinct) - and every frame j >= 1200 is B frame j EXACTLY (B continues
     *   from frame Sf with no frame lost or repeated, CII-2c re-cast: its values are consecutive); one frame out
     *   per frame in; then the host is IDLE, `skipActive` false, nothing held.
     *
     * TA2 (user-observable): After a skip the listener hears the outgoing track dissolve into the new one over the
     *   slider's length, the new track's music running on unbroken afterwards from the point the fade ended: no
     *   skipped bars, no stutter, no click where the fade ends.
     *
     * TA3 (semantics; JVM, the host only: the packer, chain and transport are not in this rig): G2-b "B begins at
     *   its first sample, and no B frame is dropped or repeated"; CII-2a/2b (the mix is the one PassageMix) and
     *   the build lock's "A source is the withdrawn byte segment, unpacked per chunk" (item 2). Fails if the host
     *   reads A from the wrong segment offset, unpacks with a wrong scale, mixes the wrong span, or drops or
     *   repeats a B frame at the span's end.
     */
    @Test
    fun `a skip-loaded host mixes A from the segment with B over the span, then B runs on`() {
        val rig = rigWithSegment(3_000)
        assertTrue(rig.host.skipReady)
        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        assertEquals(St.MIX, rig.state)
        assertTrue(rig.host.skipActive)
        assertEquals(1_200, rig.host.mixSpanFrames)
        assertEquals(1_200, rig.held)
        feedAndCheck(rig, 0, 2_000, aBase = 0, span = 1_200)
        assertEquals(St.IDLE, rig.state)
        assertFalse(rig.host.skipActive)
        assertEquals(0, rig.held)
        assertTrue("an IDLE host passes everything through", rig.host.skipReady)
    }

    /**
     * TA1 (what tested): The span is min(Sf, the withdrawn frames) and the floor holds: a withdrawal of 800 frames
     *   with Sf 1200 loads a span of 800 (then 800 mixed frames, B running on at 800); a withdrawal of 200 frames
     *   (under the 256 floor) loads nothing (returns 0, the host stays IDLE, not skip-active); Sf 255 loads
     *   nothing; Sf exactly 256 with 3000 frames withdrawn loads 256; a host that is not IDLE (HOLD, after
     *   `engage`) refuses `loadSkip` (0); a host with no segment (never ensured) refuses (0).
     *
     * TA2 (user-observable): A skip with very little of the old track left to fade, or a slider too short to be
     *   heard, simply cuts to the new track as it does today; nothing half-faded is played.
     *
     * TA3 (semantics; JVM): "mixes over min(Sf, the A frames left)" (lock item 4) and the 20 ms floor of "Shorten
     *   the fade"; G2-d (a host already mixing or holding is never loaded again). Fails if the span is not
     *   clamped to the withdrawn frames, the floor is dropped, or a busy host can be loaded.
     */
    @Test
    fun `the span is the lesser of Sf and the withdrawn frames, below the floor nothing loads, a busy host refuses`() {
        val short = rigWithSegment(3_000)
        assertEquals(800, short.host.loadSkip(800 * 4, 1_200L))
        feedAndCheck(short, 0, 1_500, aBase = 0, span = 800)
        assertEquals(St.IDLE, short.state)

        val tiny = rigWithSegment(3_000)
        assertEquals(0, tiny.host.loadSkip(200 * 4, 1_200L))
        assertEquals(St.IDLE, tiny.state)
        assertFalse(tiny.host.skipActive)
        assertEquals(0, tiny.host.loadSkip(3_000 * 4, 255L))
        assertEquals(256, tiny.host.loadSkip(3_000 * 4, 256L))

        val busy = rigWithSegment(3_000)
        assertTrue(busy.engage(2_000))
        assertEquals(St.HOLD, busy.state)
        assertEquals(0, busy.host.loadSkip(3_000 * 4, 1_200L))
        assertFalse(busy.host.skipActive)

        val none = PassageSeam.HostRig(ch, rate)
        assertEquals(0, none.host.loadSkip(3_000 * 4, 1_200L))
        assertFalse(none.host.skipReady)
    }

    /**
     * TA1 (what tested): With W = 3000, Sf = 1200 (budget 1792 = 7 chunks) and B starving: `takePrefix()` returns, seven
     *   times, exactly 1024 bytes (256 frames x 4) equal to the packed bytes of A frames [256 i, 256 (i + 1)) as the
     *   test encodes them (raw: the segment's own bytes, no unpack), then null; `skipPrefixPending` is true
     *   until the seventh and false after; the host stays MIX with 1200 held throughout (the prefix consumes
     *   nothing of the mix span); the prefix count x 256 = 1792 = E0. When B then arrives, the mix uses A frames
     *   [1792, 2992): each returned frame j < 1200 equals the oracle of (A frame 1792 + j, B frame j) - so A is
     *   continuous across the prefix-to-mix joint (the last prefix frame is A 1791, the first mixed A is 1792,
     *   none repeated, none skipped) - and B's frame 0 is emitted at output index E0, B continuing from frame
     *   1200 unbroken. After the mix has begun `takePrefix` is null. A's frames 2992..2999 are discarded with the segment.
     *   A withdrawal exactly the span (W = Sf = 1200: budget 0) offers no prefix.
     *
     * TA2 (user-observable): If the new track is slow to arrive (it is still being prepared), the old track keeps
     *   playing, seamlessly, from where the cut fell, and the fade then happens when the new track is ready: the
     *   listener never hears silence or a repeated phrase at the skip.
     *
     * TA3 (semantics; JVM, the host half; the session's append, gate and credit are source-pinned in
     *   PassageSkipWiringPinTest and run only on a device): the ruled "B not ready -> A alone, then fade" (build
     *   lock rulings), CII-2b (no A frame dropped or repeated across the joint), CII-8's E0 bookkeeping (B's frame 0
     *   at E0 = the A-alone count). Fails if the prefix is unpacked/altered, overlaps the mix's frames, or is
     *   offered after the mix began.
     */
    @Test
    fun `the A-alone prefix is raw and in order, and the fade then continues from the next A frame with no gap`() {
        val rig = rigWithSegment(3_000)
        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        var taken = 0
        while (true) {
            assertEquals(taken < 7, rig.host.skipPrefixPending)
            val p = rig.host.takePrefix() ?: break
            assertEquals(1_024, p.size)
            assertArrayEquals("prefix chunk $taken is A's raw bytes", aBytes(taken * chunk, chunk), p)
            taken++
            assertEquals(1_200, rig.held)
            assertEquals(St.MIX, rig.state)
        }
        assertEquals(7, taken)
        val e0 = taken * chunk
        assertEquals(1_792, e0)
        assertNull(rig.host.takePrefix())
        // B arrives: the mix runs over A frames [1792, 2992).
        feedAndCheck(rig, 0, 1_900, aBase = 1_792, span = 1_200)
        assertEquals(St.IDLE, rig.state)
        assertFalse(rig.host.skipActive)

        val exact = rigWithSegment(3_000)
        assertEquals(1_200, exact.host.loadSkip(1_200 * 4, 1_200L))
        assertFalse(exact.host.skipPrefixPending)
        assertNull(exact.host.takePrefix())

        val begun = rigWithSegment(3_000)
        assertEquals(1_200, begun.host.loadSkip(3_000 * 4, 1_200L))
        begun.feed(bRun(0, chunk))
        assertFalse("no prefix once B has been mixed", begun.host.skipPrefixPending)
        assertNull(begun.host.takePrefix())
        assertNull("a host with no skip loaded offers no prefix", PassageSeam.HostRig(ch, rate).host.takePrefix())
    }

    /**
     * TA1 (what tested): B is exhausted before the span ends: with Sf = 1200 and only 700 frames of B fed (mixed 1:1
     *   with A frames 0..699 to the oracle), the zero-frame read's `drainTail` loop then serves exactly the other
     *   500 frames, each equal to the oracle of (A frame 700 + i, B = 0, 700 + i, 1200) on both channels - A
     *   continues in order, fading by the mix's own weights, none repeated - ends when nothing is owed, and
     *   the host is IDLE and not skip-active. The last frame's A weight is under 1 % (the fade reached its end).
     *
     * TA2 (user-observable): If the new track ends or fails during the fade, the old track's remainder fades out
     *   smoothly to silence instead of stopping dead or cutting to a click.
     *
     * TA3 (semantics; JVM, host half): CII-10 "B exhausting first -> A ramps" as the host implements it: the mix's
     *   own remaining weights, NOT a separate 20 ms ramp (the annex names a 20 ms ramp for this case; the host
     *   does not build one and the lock's item 4 says only that A's frames beyond the span are discarded) - the
     *   caller should rule whether that suffices. Fails if the remainder is not drained, repeats A frames, or does
     *   not end.
     */
    @Test
    fun `B exhausted first leaves A to fade out alone by the mix's own weights, each A frame once`() {
        val rig = rigWithSegment(3_000)
        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        feedAndCheck(rig, 0, 700, aBase = 0, span = 1_200)
        assertEquals(St.MIX, rig.state)
        assertEquals(500, rig.held)
        val tail = rig.serveAtZeroFrameRead()
        assertEquals(500, tail.size / ch)
        for (i in 0 until 500) {
            val idx = 700 + i
            val expect = PassageSeam.oracle(aVal(idx), 0f, idx, 1_200, 1f).toFloat()
            assertEquals("tail frame $idx L", expect, tail[i * ch], 5e-6f)
            assertEquals("tail frame $idx R", -expect, tail[i * ch + 1], 5e-6f)
        }
        assertTrue("the fade reached its end", PassageSeam.wA(1_199, 1_200) < 0.01)
        assertEquals(St.IDLE, rig.state)
        assertFalse(rig.host.skipActive)
    }

    /**
     * TA1 (what tested): Disposal mid-span: after `loadSkip` and 300 frames of B mixed, `dispose()` leaves the host
     *   IDLE, not skip-active, nothing held, `mixSpanFrames` 0, no prefix offered, and the next chunk passes
     *   through unchanged (returned frames equal the input, no A mixed in). The segment survives and the host can
     *   be loaded again: the second `loadSkip` mixes A from the segment's START (frames 0..) to the oracle - no
     *   state of the first skip leaks in. A dispose when never loaded is a no-op. Disposing a host with the
     *   natural hold engaged is unchanged (HOLD -> IDLE).
     *
     * TA2 (user-observable): If the listener seeks, stops or skips again during the fade, the fade is cancelled
     *   cleanly: no fragment of the old track is heard afterwards, and the next skip's fade starts fresh.
     *
     * TA3 (semantics; JVM): build lock item 1 "Disposal ... inherited" and Antecessor (g) (SOLVED by
     *   `disposePassage()`); G2-d. The rite's call of `disposePassage` is source-pinned in PassageSkipWiringPinTest.
     *   Fails if any skip field survives `dispose`.
     */
    @Test
    fun `disposal mid-span leaves nothing behind and the host loads again from the segment's start`() {
        val rig = rigWithSegment(3_000)
        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        feedAndCheck(rig, 0, 300, aBase = 0, span = 1_200)
        rig.dispose()
        assertEquals(St.IDLE, rig.state)
        assertFalse(rig.host.skipActive)
        assertEquals(0, rig.held)
        assertEquals(0, rig.host.mixSpanFrames)
        assertFalse(rig.host.skipPrefixPending)
        assertNull(rig.host.takePrefix())
        val probe = bRun(300, chunk)
        assertArrayEquals("IDLE passes through", probe, rig.feed(probe), 0f)
        assertTrue("the segment survives", rig.host.skipReady)

        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        feedAndCheck(rig, 0, 1_300, aBase = 0, span = 1_200)

        val fresh = rigWithSegment(100)
        fresh.dispose()
        assertEquals(St.IDLE, fresh.state)
    }

    /**
     * TA1 (what tested): `skipReady` (what the tap reads) is true only when the host is IDLE and has ADOPTED its
     *   segment: false before `adoptSkipSegment` (the background allocation has not completed); a segment built for
     *   another spec (a different rate) is refused, so `skipReady` stays false; true after the right adoption; the
     *   adopted buffer is kept by a second adoption (same instance: no re-allocation mid-play); false in HOLD (the
     *   natural hold engaged), false in MIX (the natural mix, armed with `armMix`), false while skip-loaded (a skip
     *   during a skip fade), true again after the mix completes or the host is disposed. `adoptSkipSegment` is a no-op
     *   in HOLD (the host is left without a segment).
     * TA2 (user-observable): Skipping again during a skip fade (or during a crossfade into the next song) does not
     *   start a second blended fade on top of the first: that skip is the plain cut of today. Until the buffer exists
     *   (the first moments of a session) a skip is also the plain cut.
     * TA3 (semantics; JVM, host half of G2-d "at most two branches" / CII-4; fold 2 item 3 "allocated once per session,
     *   off the pacing thread, keyed on the whole spec"): Fails if a busy host reports ready, a segment of another
     *   spec is adopted, or a second adoption replaces the buffer.
     */
    @Test
    fun `skipReady holds only for an idle host with an adopted segment - never in HOLD, MIX or while skip-loaded`() {
        val rig = PassageSeam.HostRig(ch, rate)
        assertFalse("before the allocation completes", rig.host.skipReady)
        val seg = allocateSkipSegment(spec, chunk)!!
        rig.host.adoptSkipSegment(seg, spec.copy(sampleRateHz = 48_000))
        assertFalse("a segment of another spec is refused", rig.host.skipReady)
        rig.host.adoptSkipSegment(seg, spec)
        assertTrue(rig.host.skipReady)
        val held = rig.host.skipSegmentBuffer
        rig.host.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        assertTrue("no re-allocation mid-play", held === rig.host.skipSegmentBuffer)

        assertTrue(rig.engage(2_000))
        assertEquals(St.HOLD, rig.state)
        assertFalse("HOLD", rig.host.skipReady)
        rig.feed(FloatArray(2_000 * ch))
        assertEquals(2_000, rig.arm(1f))
        assertEquals(St.MIX, rig.state)
        assertFalse("natural MIX", rig.host.skipReady)
        rig.feed(FloatArray(2_000 * ch))
        assertEquals(St.IDLE, rig.state)
        assertTrue(rig.host.skipReady)

        assertEquals(1_200, rig.host.loadSkip(3_000 * 4, 1_200L))
        assertFalse("skip-loaded", rig.host.skipReady)
        rig.dispose()
        assertTrue(rig.host.skipReady)

        val busy = PassageSeam.HostRig(ch, rate)
        assertTrue(busy.engage(2_000))
        busy.host.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        assertNull("an adoption in HOLD is a no-op", busy.host.skipSegmentBuffer)
    }

    /**
     * TA1 (what tested): The segment's size and the admission ceiling. `allocateSkipSegment` (a plain function, run off
     *   the pacing thread in production) at 8 kHz S16 stereo gives ONE size whatever the slider: (MAX_SKIP_SECONDS 3 s +
     *   M 1 s) x 8 x 4 = 128000 bytes, a direct little-endian buffer, a prefix buffer of one chunk (256 x 4 B), 4 bytes
     *   per frame and the spec it was built for. At 1.536 MHz S32 stereo (8 bytes per frame) the size
     *   4 s x 1,536,000 x 8 = 49,152,000 bytes exceeds the 32 MiB ceiling: null (the skip takes S = 0), and a host that
     *   never adopts one has `skipReady` false and `skipSegmentCapacityBytes` 0 (a failed allocation leaves the host
     *   coherent). The guard is 200 ms and M 1 s: the withdrawal's `releaseDue` gate fires at or under 1600 frames of
     *   fill (200 ms x 8) and not at 1601, with the natural guard (500 ms = 4000) unchanged by the default argument.
     * TA2 (user-observable): A very high-rate DAC, whose outgoing audio for the fade would not fit in the memory
     *   set aside, gets a plain skip rather than a crash or a stutter; every other rate gets the fade at any slider.
     * TA3 (semantics; JVM): Antecessor (c)/lock item 2 "sized by the admission ceiling (S = 0 if it would not fit)";
     *   fold 2 item 3 "sized for MAX_SKIP_SECONDS + M" so no slider move re-allocates; G and M constants (provisional,
     *   CII-6). Fails if the segment is sized by the slider, allocated past the ceiling, or not a little-endian direct buffer.
     */
    @Test
    fun `the segment is sized once for the maximum S plus M and is refused past the ceiling`() {
        val seg = allocateSkipSegment(spec, chunk)!!
        assertEquals(128_000, seg.buffer.capacity())
        assertTrue(seg.buffer.isDirect)
        assertEquals(java.nio.ByteOrder.LITTLE_ENDIAN, seg.buffer.order())
        assertEquals(chunk * 4, seg.prefixBuf.size)
        assertEquals(4, seg.bytesPerFrame)
        assertEquals(spec, seg.spec)
        val h = PassageHost(ch, chunk, rate)
        h.adoptSkipSegment(seg, spec)
        assertEquals(128_000, h.skipSegmentCapacityBytes)

        val wide = spec.copy(sampleRateHz = 1_536_000, subslotSize = 4, bitResolution = 32, payloadFormat = PayloadFormat.S32_LE)
        assertNull("past the ceiling", allocateSkipSegment(wide, chunk))
        val huge = PassageHost(ch, chunk, 1_536_000)
        assertEquals(0, huge.skipSegmentCapacityBytes)
        assertFalse(huge.skipReady)

        assertTrue(h.releaseDue(1_600 * 4, 4, PassageHost.SKIP_GUARD_MS))
        assertFalse(h.releaseDue(1_601 * 4, 4, PassageHost.SKIP_GUARD_MS))
        assertTrue(h.releaseDue(4_000 * 8, 8))
        assertFalse(h.releaseDue(4_001 * 8, 8))
        assertEquals(200L, PassageHost.SKIP_GUARD_MS)
        assertEquals(1_000L, PassageHost.SKIP_PREFIX_BUDGET_MS)
    }

    /**
     * TA1 (what tested): `skipFloorFrames` at 8 kHz is max(20 ms = 160, one chunk): 256 at chunk 256, 160 at chunk 64.
     *   `loadSkip` with Sf = 255 over an ample withdrawal returns 0 and leaves the host IDLE (skipActive false,
     *   skipReady true); with Sf = 256 it loads (returns 256, skipActive true). This is the floor the native
     *   withdrawal's minBytes and the tap's Sf floor are derived from.
     * TA2 (user-observable): A skip fade shorter than one processing chunk is never started; that skip is the plain cut.
     * TA3 (semantics; JVM): fold 2 item 1 "the tap's Sf floor becomes the host's minFrames()". Fails if the exported
     *   floor drifts from the floor `loadSkip` enforces.
     */
    @Test
    fun `the exported skip floor is the one loadSkip enforces`() {
        val h = PassageHost(ch, chunk, rate)
        assertEquals(256L, h.skipFloorFrames)
        assertEquals(160L, PassageHost(ch, 64, rate).skipFloorFrames)
        h.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        assertEquals(0, h.loadSkip(3_000 * 4, 255L))
        assertFalse(h.skipActive)
        assertTrue(h.skipReady)
        assertEquals(256, h.loadSkip(3_000 * 4, 256L))
        assertTrue(h.skipActive)
    }
}
