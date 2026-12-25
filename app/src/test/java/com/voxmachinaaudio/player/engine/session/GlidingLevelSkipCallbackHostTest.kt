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
import com.voxmachinaaudio.player.common.PassageLaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G3 (lock G3 step 2): the level callback on the REAL [PassageHost], one thread, driven through [PassageSeam.HostRig]
 * the way the assembler drives it (PassageHostSkipTest's rig and numbers).
 *
 * Hand-figured at 8 kHz stereo S16_LE (4 bytes per frame), chunk 256, floor = max(20 ms = 160, one chunk) = 256. A frame k is the packed code
 * 1000 + 5k on the left and its negative on the right, decoded by THIS test as code / 32767 (never read back from the unpacker); B frame j is
 * 0.25 + j * 1e-5 on the left and its negative on the right. A withdrawal of 3000 frames with Sf = 1200 loads a span of min(1200, 3000) = 1200 and a
 * raw-prefix budget of (3000 - 1200) / 256 * 256 = 1792 frames (7 chunks), so A frames [1792, 2992) are the mixed ones when the prefix is taken in
 * full. The callback returns the heard law of gA = 1.0 -> gB = 0.25 with the wire held (cA(k) = g(k) / 1, g(k) = 1 - 0.75 (k + 1) / 1200), whose scale at
 * k = 200 is 1 - 0.75 * 201 / 1200 = 0.874375 and at k = 0 is 0.999375; UNITY (cA = cB = 1) would differ by 0.125 at k = 200, so a mix run BEFORE the
 * callback (or without it) is visible.
 *
 * The bindings that name a G3 signature are in [GlidingSeam]. Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class GlidingLevelSkipCallbackHostTest {

    private val ch = 2
    private val rate = 8_000
    private val chunk = PassageSeam.RIG_CHUNK
    private val spec = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 2, bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE, endpointAddress = 0x07, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private val gA = 1.0
    private val gB = 0.25
    private val span = 1200

    private fun code(k: Int) = 1000 + 5 * k
    private fun aVal(k: Int) = code(k) / 32_767.0f
    private fun bVal(j: Int) = 0.25f + j * 1e-5f
    private fun bRun(from: Int, n: Int) = FloatArray(n * ch) { idx -> val f = from + idx / ch; if (idx % ch == 0) bVal(f) else -bVal(f) }

    private fun rigWithSegment(frames: Int): PassageSeam.HostRig {
        val rig = PassageSeam.HostRig(ch, rate)
        rig.host.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        val seg = rig.host.skipSegmentBuffer!!
        for (k in 0 until frames) { seg.putShort(k * 4, code(k).toShort()); seg.putShort(k * 4 + 2, (-code(k)).toShort()) }
        return rig
    }

    private val heardLaw get() = PassageLaw.of(gA.toFloat(), gB.toFloat()).withWireHeld()

    /** Asserts frames [from, from + n) of [out] against the oracle under the heard law, A frame (aBase + index), B frame index, left and right. */
    private fun assertHeard(out: FloatArray, from: Int, n: Int, aBase: Int, bSilent: Boolean = false) {
        for (f in 0 until n) {
            val k = from + f
            val a = aVal(aBase + k); val b = if (bSilent) 0f else bVal(k)
            val want = GlidingSeam.heardOut(a, b, k, span, GlidingSeam.cA(gA, gB, span, k), GlidingSeam.cB(gA, gB, span, k))
            assertEquals("frame $k L", want, out[f * ch].toDouble(), 5e-6)
            assertEquals("frame $k R", -want, out[f * ch + 1].toDouble(), 5e-6)
        }
    }

    /**
     * TA1 (what tested): A skip loaded with a level callback and the whole raw prefix taken through `takePrefix()` (7 chunks): the callback has run
     *   ZERO times after the prefix; the first B chunk fed to `process` (256 frames) runs it exactly once; and every one of that chunk's 256 mixed
     *   frames equals the oracle under the callback's heard law (A frame 1792 + k, B frame k, cA(k) and cB(k) hand-figured), which at k = 200 differs
     *   from the unity mix by 0.125 of A's sample: the law was installed BEFORE the first frame was mixed.
     * TA2 (user-observable): On a skip, the outgoing track's guard and raw tail play at its own level and the glide begins at the crossfade's first
     *   mixed frame, not a chunk late and not on the raw tail.
     * TA3 (semantics; JVM, real host): Lock G3 step 2 "The host takes and nulls it at the first `mixIn` with `skipLoaded && mixIndex == 0`, before
     *   mixing ... the callback never fires on a prefix chunk"; the Antecessor's `deferredBody` take-and-null idiom. Fails if the callback runs on a
     *   prefix chunk, after the first chunk's mix, or not at all.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the callback runs once at the first mixed chunk, never on a prefix chunk, and before the mix`() {
        val rig = rigWithSegment(3000)
        var calls = 0
        assertEquals(span, GlidingSeam.loadSkipWith(rig.host, 3000 * 4, 1200L) { _ -> calls++; heardLaw })
        repeat(7) { assertNotNull("prefix chunk", rig.host.takePrefix()) }
        assertFalse("the budget is spent: the next chunk is B's", rig.host.skipPrefixPending)
        assertEquals("never on a prefix chunk", 0, calls)
        val out = rig.feed(bRun(0, chunk))
        assertEquals("once, at the first mixed chunk", 1, calls)
        assertEquals(chunk, out.size / ch)
        assertHeard(out, 0, chunk, 1792)
        val k = 200
        val unity = PassageSeam.oracle(aVal(1792 + k), bVal(k), k, span, 1f).toFloat()
        assertTrue("discriminates: the unity mix differs from the heard law at k = 200", Math.abs(unity - out[k * ch]) > 0.01f)
    }

    /**
     * TA1 (what tested): With no prefix (the withdrawal is exactly the span, 1200 frames, prefix budget (1200 - 1200) / 256 * 256 = 0), the zero-frame
     *   read that fades A out alone (`drainTail`, B = 0) is the FIRST entry into the mix: it runs the callback once, and the tail frames it returns are
     *   A frames 0 .. 1199 scaled by cA(k) wA(k), by the heard law (checked at k = 0, 599 and 1199 and across the first returned chunk).
     * TA2 (user-observable): A skip pressed with the next track unavailable at the end of the queue still glides the outgoing track down by the same
     *   law rather than dropping it.
     * TA3 (semantics; JVM, real host): Lock G3 step 2 "`drainTail` enters there too". Fails if the callback is hooked on `process` only, so a tail-only
     *   mix runs under the unity law, or runs twice.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `drainTail enters the callback when the tail is the first mix`() {
        val rig = rigWithSegment(1200)
        var calls = 0
        assertEquals(span, GlidingSeam.loadSkipWith(rig.host, 1200 * 4, 1200L) { _ -> calls++; heardLaw })
        assertFalse("no prefix", rig.host.skipPrefixPending)
        val out = rig.serveAtZeroFrameRead()
        assertEquals(1, calls)
        assertEquals(span, out.size / ch)
        for (k in listOf(0, 1, 255, 256, 599, 1199)) {
            val want = GlidingSeam.heardOut(aVal(k), 0f, k, span, GlidingSeam.cA(gA, gB, span, k), GlidingSeam.cB(gA, gB, span, k))
            assertEquals("tail frame $k", want, out[k * ch].toDouble(), 5e-6)
        }
        val unity599 = PassageSeam.oracle(aVal(599), 0f, 599, span, 1f)
        assertTrue("discriminates against the unity tail", Math.abs(unity599 - out[599 * ch]) > 0.01)
    }

    /**
     * TA1 (what tested): A callback that THROWS (it counts, then throws) is taken and nulled BEFORE it is called: the first chunk may surface the
     *   throw or not (the host is not asked to swallow it), but the next chunk and every later one never calls it again (count stays 1 after three
     *   more chunks). A second, good callback loaded after a `dispose()` is not confused with the first.
     * TA2 (user-observable): A level lookup that fails once never re-fires at every chunk of the crossfade: the skip degrades to one missed glide, not
     *   a stream of exceptions on the pacing thread.
     * TA3 (semantics; JVM, real host): Lock G3 step 2 "take-and-null before the call" ("The callback runs once"); I4's `finally` depends on it, since a
     *   re-fired callback would move the entry a second time. Fails if the field is nulled after the call.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `a throwing callback is taken and nulled first and never fires again`() {
        val rig = rigWithSegment(1200)
        var calls = 0
        assertEquals(span, GlidingSeam.loadSkipWith(rig.host, 1200 * 4, 1200L) { _ -> calls++; throw IllegalStateException("level read failed") })
        runCatching { rig.feed(bRun(0, chunk)) }
        assertEquals("called once", 1, calls)
        repeat(3) { i -> runCatching { rig.feed(bRun(chunk * (i + 1), chunk)) } }
        assertEquals("never again", 1, calls)
    }

    /**
     * TA1 (what tested): `dispose()` after a load drops the callback: a reload WITHOUT a callback on the same host (the segment persists) feeds its
     *   first chunk with the callback count still 0 and the mix is the unity mix (cA = cB = 1: the oracle with scale 1 at k = 200 and k = 255); and a
     *   host disposed before any mix and then fed (now IDLE) passes frames through unchanged and never calls it.
     * TA2 (user-observable): A skip superseded by a seek or another tap never glides the NEXT skip by the previous skip's levels.
     * TA3 (semantics; JVM, real host): Lock G3 step 2 "`dispose` drops it", `queue.T14` (the event discards the content the frames belong to). Fails if
     *   the callback survives a dispose.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `dispose drops the callback, and a reload without one mixes under the unity law`() {
        val rig = rigWithSegment(1200)
        var calls = 0
        GlidingSeam.loadSkipWith(rig.host, 1200 * 4, 1200L) { _ -> calls++; heardLaw }
        rig.dispose()
        val idle = rig.feed(bRun(0, chunk))
        assertEquals("an IDLE host passes B through", chunk, idle.size / ch)
        assertEquals(0, calls)
        assertEquals(span, GlidingSeam.loadSkipWith(rig.host, 1200 * 4, 1200L, null))
        val out = rig.feed(bRun(0, chunk))
        assertEquals("the disposed callback never runs on the reload", 0, calls)
        for (k in listOf(0, 200, 255)) {
            val want = PassageSeam.oracle(aVal(k), bVal(k), k, span, 1f).toFloat()
            assertEquals("unity frame $k", want, out[k * ch], 5e-6f)
        }
    }

    /**
     * TA1 (what tested): Across the whole span (1200 frames fed as five chunks of 256 and one of 176, no prefix) the callback runs exactly once; chunk 2
     *   (frames 256 .. 511) is still mixed under the callback's heard law, not reset to unity and not re-evaluated (the oracle at every frame of it).
     * TA2 (user-observable): The glide is one continuous curve across the crossfade, not restarted at each chunk.
     * TA3 (semantics; JVM, real host): Lock G3 step 2 "The callback runs once"; the law is per host, latched at the first chunk like the natural fade's
     *   (G2 step 2). Fails if the law is applied to the first chunk only.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the callback's law holds for every chunk of the span and the callback ran once`() {
        val rig = rigWithSegment(1200)
        var calls = 0
        assertEquals(span, GlidingSeam.loadSkipWith(rig.host, 1200 * 4, 1200L) { _ -> calls++; heardLaw })
        var at = 0
        while (at < span) {
            val n = minOf(chunk, span - at)
            val out = rig.feed(bRun(at, n))
            assertEquals(n, out.size / ch)
            if (at == 256) for (f in 0 until n) {
                val k = at + f
                val want = GlidingSeam.heardOut(aVal(k), bVal(k), k, span, GlidingSeam.cA(gA, gB, span, k), GlidingSeam.cB(gA, gB, span, k))
                assertEquals("chunk 2 frame $k", want, out[f * ch].toDouble(), 5e-6)
            }
            at += n
        }
        assertEquals(1, calls)
    }
}
