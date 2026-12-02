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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.engine.session.PassageSeam.St

/**
 * Rite of the Woven Passage, G1c (the late-seek fade): [PassageHost.engage]'s transient refusal, its
 * `remainingDeclaredFrames` cap and the structural latch. Pure JVM, one thread, real host.
 *
 * Hand-figured at 48 kHz stereo, 8 bytes per frame (stereo float32 wire), chunk 256, L = 6 s, the local prewarm
 * threshold 2 s, G = 500 ms:
 *   1 s = 48000 frames; L = 288000; G = 24000; threshold = 96000; G + threshold = 120000 (2.5 s);
 *   fade = min(L, dA/2, dB/2) with dA = dB = 576000 (12 s) -> 288000;
 *   floor = max(20 ms = 960, one chunk = 256) = 960;
 *   engage margin (wantsEngagement) = 1 s = 48000, so wanted while remaining <= fade + 48000 = 336000;
 *   lf = min(fade, cap, remaining), after the transient test (depth >= 120000, else a refusal that latches nothing).
 *   The cap (32 MiB / 8 - 256 = 4194048 frames) never binds at 48 kHz.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PassageHostLateSeekTest {

    private val ch = 2
    private val rate = 48_000
    private val bpf = 8
    private val l6 = 6L * 48_000L // 288000

    private fun host() = PassageHost(ch, PassageSeam.RIG_CHUNK, rate)

    private fun cfg(prewarmMs: Long = 2_000L, nextId: Long = 7L) =
        PassageSeam.configFor(l6, rate, seconds = 6, nextId = nextId, prewarmMs = prewarmMs)

    private fun bytes(frames: Long): Int = (frames * bpf).toInt()

    private fun engageLf(h: PassageHost, depthFrames: Long, remaining: Long, c: PassageConfig = cfg()): Int =
        if (h.engage(c, bytes(depthFrames), bpf, remaining)) h.lfArmed else 0

    private fun PassageHost.st() = St.valueOf(state.name)

    /**
     * TA1 (what tested): On a fresh host, `engage` with the ring 1 s deep (48000 < G + threshold 120000) and 6 s
     *   remaining (288000) returns false, leaves the host IDLE with lfArmed 0, and `wantsEngagement` still answers
     *   true (nothing latched); a second `engage` on the same host with the ring 2.5 s deep (120000) and 5.5 s
     *   remaining (264000) returns true with lfArmed = 264000 (= min(fade 288000, remaining 264000) = 5.5 s).
     *
     * TA2 (user-observable): A crossfade that cannot start yet because the output buffer is still refilling (just
     *   after a seek or at a track's start) is not given up for good: it begins as soon as the buffer has filled,
     *   and the listener hears the fade instead of a bare track change.
     *
     * TA3 (semantics): Preserves the Quenched Cog / Settled Range rule (never latch a refusal made on a transient
     *   quantity) and the G1c shape (1): transient refusal unlatched, structural refusal latched.
     */
    @Test
    fun `a shallow reservoir refuses without latching and a later deeper call engages`() {
        val h = host()
        val c = cfg()
        assertTrue(h.wantsEngagement(c, 288_000))
        assertFalse(h.engage(c, bytes(48_000), bpf, 288_000))
        assertEquals(St.IDLE, h.st())
        assertEquals(0, h.lfArmed)
        assertTrue("the transient refusal latched nothing", h.wantsEngagement(c, 288_000))
        assertTrue(h.engage(c, bytes(120_000), bpf, 264_000))
        assertEquals(St.HOLD, h.st())
        assertEquals("5.5 s", 264_000, h.lfArmed)
    }

    /**
     * TA1 (what tested): With the ring exactly 2.5 s deep (120000, the boundary where the transient test passes),
     *   lfArmed is 168000 for remaining 168000 (3.5 s: min(288000, 168000)), 72000 for remaining 72000 (1.5 s),
     *   and 288000 for remaining 336000 (7 s: the fade binds); with the ring 5 s deep (240000) and remaining
     *   168000 the figure is still 168000 (the ring's depth beyond the transient test does not enter the figure; the
     *   remaining cap binds). A ring one frame under 2.5 s (119999) refuses at remaining 288000.
     *
     * TA2 (user-observable): After a seek into the last seconds of a track the crossfade shortens second for
     *   second as the seek lands later (6 s fade down to 2.5 s before the end, then the remaining time, then none
     *   inside the prewarm window plus G) and never reaches past the end of the outgoing audio, so the track end
     *   is neither clipped nor padded.
     *
     * TA3 (semantics): Preserves the G1c bound Lf = min(L*R, dA/2, dB/2, cap, remaining) behind the transient test
     *   depth >= G + threshold (crusade "G1c, the late-seek fade") and the no-content-cut rule: the hold never
     *   exceeds A's declared remaining. NOTE: a former sixth term, depth + remaining - G - threshold, was dead (it
     *   binds only below G + threshold, where the transient test has already refused) and is gone; the remaining cap
     *   is the operative one at and above the boundary. The expected figures are the same either way.
     */
    @Test
    fun `the seek table - the fade is the remaining time down to the prewarm window plus G`() {
        assertEquals("3.5 s", 168_000, engageLf(host(), 120_000, 168_000))
        assertEquals("1.5 s", 72_000, engageLf(host(), 120_000, 72_000))
        assertEquals("fade binds at 7 s", 288_000, engageLf(host(), 120_000, 336_000))
        assertEquals("deeper ring, remaining cap still binds", 168_000, engageLf(host(), 240_000, 168_000))
        assertEquals("one frame under G + threshold", 0, engageLf(host(), 119_999, 288_000))
    }

    /**
     * TA1 (what tested): With the ring 60 s deep (2880000 frames) and remaining = fade + 1 s (336000), lfArmed =
     *   288000 = the fade; the same with dA = 400000 (fade 200000) gives 200000; the pre-G1c formula
     *   min(fade, depth - G - threshold) gives the same two values for these inputs.
     *
     * TA2 (user-observable): A crossfade begun from a track's normal play (full buffer, far from the end) is the
     *   same full-length fade as before this change: nothing the listener already hears moves.
     *
     * TA3 (semantics): Preserves G1c shape (4), steady state unchanged: with a deep reservoir and remaining >=
     *   fade, Lf = min(L*R, dA/2, dB/2) as at G1b-i, and the F-II-3 bound.
     */
    @Test
    fun `steady state - a deep reservoir with the whole fade remaining gives the old fade`() {
        assertEquals(288_000, engageLf(host(), 2_880_000, 336_000))
        val shortA = cfg().copy(outgoingDurationFrames = 400_000)
        assertEquals("dA/2", 200_000, engageLf(host(), 2_880_000, 336_000, shortA))
    }

    /**
     * TA1 (what tested): With the ring exactly 2.5 s deep (passing the transient test) and remaining 900 frames
     *   (under the 960 floor) `engage` returns false and `wantsEngagement` is false for that pair; a config naming
     *   another next entry (8) is wanted, and then the entry 7 pair is wanted again (the fold clears the latch
     *   once the config no longer names it); remaining exactly 960 engages with lfArmed 960 and 959 refuses; on a
     *   host with a 1000-frame chunk (floor 1000) remaining 960 is refused and latched.
     *
     * TA2 (user-observable): A seek to the final fraction of a second plays the plain gapless track change, with
     *   no inaudible sliver of fade attempted; and the engine does not re-try that same pair every chunk.
     *
     * TA3 (semantics): Preserves the 20 ms floor of "Shorten the fade" (crusade Status), the F6 latch fold (the
     *   latch never outlives its pair) and G1c shape (1): the structural refusal is latched, unlike the transient one.
     */
    @Test
    fun `a remaining under the floor refuses and latches, and the latch folds away on another entry`() {
        val h = host()
        val c7 = cfg(nextId = 7L)
        val c8 = cfg(nextId = 8L)
        assertTrue(h.wantsEngagement(c7, 900))
        assertFalse(h.engage(c7, bytes(120_000), bpf, 900))
        assertEquals(St.IDLE, h.st())
        assertFalse("structurally refused pair is latched", h.wantsEngagement(c7, 900))
        assertTrue("another next entry is wanted", h.wantsEngagement(c8, 900))
        assertTrue("and the first pair, no longer named in between, is wanted again", h.wantsEngagement(c7, 900))
        assertEquals("floor boundary 960", 960, engageLf(host(), 120_000, 960))
        assertEquals("one frame under the floor", 0, engageLf(host(), 120_000, 959))
        val bigChunk = PassageHost(ch, 1_000, rate)
        assertFalse("under one chunk is structural", bigChunk.engage(c7, bytes(120_000), bpf, 960))
        assertFalse(bigChunk.wantsEngagement(c7, 960))
    }

    /**
     * TA1 (what tested): With a network threshold of 8 s (prewarmThresholdMs 8000: threshold 384000, G + threshold
     *   = 408000 = 8.5 s): a ring 8 s deep (384000) refuses without latching (wantsEngagement true), and a ring
     *   8.5 s deep (408000) with remaining 4 s (192000) engages with lfArmed 192000 (min(288000, 192000)).
     *
     * TA2 (user-observable): On a network source, whose next-track preparation starts earlier, the fade stops
     *   8.5 s before the end instead of 2.5 s, and a seek into that window plays the plain track change.
     *
     * TA3 (semantics): Preserves the G1c transient test's use of config.prewarmThresholdMs (the live prewarm threshold the
     *   coordinator published), so the fade never eats the next track's preparation window.
     */
    @Test
    fun `the network threshold moves the transient boundary to 8_5 s`() {
        val h = host()
        val c = cfg(prewarmMs = 8_000L)
        assertFalse(h.engage(c, bytes(384_000), bpf, 288_000))
        assertTrue("not latched", h.wantsEngagement(c, 288_000))
        assertTrue(h.engage(c, bytes(408_000), bpf, 192_000))
        assertEquals(192_000, h.lfArmed)
    }

    /**
     * TA1 (what tested): Host half of the session's Held-branch backstop, at 8 kHz (chunk 256): after engaging
     *   with Lf 2000 and feeding 1000 frames of A (held 1000, nothing packed, `holding` true), `releaseDue` is
     *   false at a ring depth of 4001 frames and true at G = 500 ms = 4000 frames (8 bytes per frame);
     *   `release(null)` then `serveLead` returns exactly the 1000 held frames in order, unmixed, and the host is
     *   IDLE.
     *
     * TA2 (user-observable): If the decode is too slow to fill the hold (the buffer runs down to half a second
     *   while A's tail is still being held), the held tail is played out whole and the track change stays gapless,
     *   without a fade and without a gap or a lost sample.
     *
     * TA3 (semantics): Preserves the release-at-G idiom of the Starved and Phase-2 sites (G1b2-6) and charter.D1
     *   (a held tail is never dropped): a release serves every held frame once, in order. The session wiring is
     *   pinned in PassageWiringPinTest; a behavioural session test is infeasible on the JVM rig (see that pin).
     */
    @Test
    fun `a holding host released at G serves its held tail whole and in order`() {
        val rig = PassageSeam.HostRig(ch, 8_000)
        assertTrue(rig.engage(2_000))
        var fed = 0
        var packed = 0
        while (fed < 1_000) {
            val n = minOf(PassageSeam.RIG_CHUNK, 1_000 - fed)
            val base = fed
            packed += rig.feed(FloatArray(n * ch) { idx -> 1000f + base + idx / ch }).size
            fed += n
        }
        assertEquals("nothing packed while the hold fills", 0, packed)
        assertTrue(rig.host.holding)
        assertEquals(1_000, rig.held)
        assertFalse(rig.host.releaseDue(4_001 * 8, 8))
        assertTrue(rig.host.releaseDue(4_000 * 8, 8))
        rig.host.release(null)
        var k = 0
        while (true) {
            val out = rig.serveLead(PassageSeam.RIG_CHUNK)
            if (out.isEmpty()) break
            for (f in 0 until out.size / ch) assertEquals(1000f + k + f, out[f * ch], 0f)
            k += out.size / ch
        }
        assertEquals("every held frame served once", 1_000, k)
        assertEquals(St.IDLE, rig.state)
    }

    /** Frames [from, from + n) of a stream whose frame k has the value base + k on both channels. */
    private fun seqRun(base: Float, from: Int, n: Int): FloatArray = FloatArray(n * ch) { idx -> base + from + idx / ch }

    /**
     * TA1 (what tested): At 8 kHz (chunk 256) A's first 300 frames (values 1000..1299) pass through an IDLE host
     *   unchanged (300 packed); then `engage` with Lf = 2000 and A declaring exactly 2000 frames still to come
     *   (Lf equal to the full remaining chain) returns true with lfArmed 2000; feeding exactly those 2000 frames
     *   (values 1300..3299) packs 0 and leaves held = 2000 in HOLD; `armMix(1f, 1f)` returns the span 2000 and the
     *   state is MIX; feeding 2500 frames of B (values 5000..7499) returns as many frames as fed, frame 0 of the
     *   mix equals A's 1300 (the frame right after the last packed 1299, wA(0) = 1, wB(0) = 0, to 5e-3), every
     *   mixed frame j < 2000 equals the oracle of (A 1300 + j, B 5000 + j, j, 2000, 1) to 5e-3 on both channels,
     *   frames j >= 2000 are B exactly, and the host ends IDLE with nothing held.
     *
     * TA2 (user-observable): A listener who seeks to just where the crossfade begins (the whole remainder of the
     *   outgoing track is the fade) hears the track continue without a click at the start of the fade, the
     *   whole remainder fade out under the next track's opening, and the next track play on cleanly afterwards.
     *
     * TA3 (semantics): Preserves the no-content-cut rule and G1c's boundary case Lf = A's whole declared remaining
     *   (the hold may equal, never exceed, what A has left), charter.C1(a) (the mix at the packer's input) and
     *   G1b-4 (written = input - held; 0 + 300 packed, 2000 held). Production-independent oracle:
     *   [PassageSeam.oracle].
     */
    @Test
    fun `Lf equal to the whole remaining chain holds all of it and mixes continuously from the last packed frame`() {
        val rig = PassageSeam.HostRig(ch, 8_000)
        val prefix = rig.feed(seqRun(1000f, 0, 300))
        assertEquals("an IDLE host packs everything", 300, prefix.size / ch)
        val lastPacked = prefix[(300 - 1) * ch]
        assertEquals(1299f, lastPacked, 0f)

        assertTrue(rig.engage(2_000, remainingFrames = 2_000))
        assertEquals(2_000, rig.host.lfArmed)
        var packed = 0
        var fed = 0
        while (fed < 2_000) {
            val n = minOf(PassageSeam.RIG_CHUNK, 2_000 - fed)
            packed += rig.feed(seqRun(1300f, fed, n)).size / ch
            fed += n
        }
        assertEquals("the whole remainder is held, nothing packed", 0, packed)
        assertEquals(2_000, rig.held)
        assertEquals(St.HOLD, rig.state)

        assertEquals("span is Lf", 2_000, rig.arm(1f))
        assertEquals(St.MIX, rig.state)
        var j = 0
        while (j < 2_500) {
            val n = minOf(PassageSeam.RIG_CHUNK, 2_500 - j)
            val o = rig.feed(seqRun(5000f, j, n))
            assertEquals("1:1 at $j", n, o.size / ch)
            for (f in 0 until n) {
                val idx = j + f
                val expect = if (idx < 2_000) PassageSeam.oracle(1300f + idx, 5000f + idx, idx, 2_000, 1f).toFloat() else 5000f + idx
                assertEquals("frame $idx ch0", expect, o[f * ch], 5e-3f)
                assertEquals("frame $idx ch1", expect, o[f * ch + 1], 5e-3f)
                if (idx == 0) assertEquals("continuous with the last packed frame", lastPacked + 1f, o[0], 5e-3f)
            }
            j += n
        }
        assertEquals(St.IDLE, rig.state)
        assertEquals(0, rig.held)
    }

    /**
     * TA1 (what tested): At 8 kHz, two cases of engage(Lf 2000) with A declaring R frames remaining (R = 2000, the
     *   whole chain; R = 3000, 500 packed before the hold): feed F frames (1000 of 2000; 2500 of 3000), each frame
     *   k carrying 1000 + k; the host is in HOLD with nothing latched (`wantsEngagement` true), then
     *   `release(null)` (the session's backstop-style release mid-fill); asserts `wantsEngagement` of the same
     *   config is then false at the original remaining and at the remaining left (latched), the host serves its
     *   lead via `serveRelease` and goes IDLE; and the remaining R - F frames then fed pass through unchanged.
     *   Lead frames served + frames packed before the release + pass-through frames == R, with value k at
     *   position k (nothing lost, repeated or reordered), on both channels.
     *
     * TA2 (user-observable): If the next track is late and the fade is called off while the end of the outgoing
     *   track is being held back, the outgoing track still plays out whole, in order, and the engine does not try
     *   to start the same crossfade again a moment later.
     *
     * TA3 (semantics): Preserves charter.D1 (a held tail is never dropped: every held frame is served once, in
     *   order), the F6 latch (a released pair is not re-engaged while the config still names it, so no
     *   engage/release loop) and G1c's no-content-cut rule: with Lf = the full remaining, the release serves
     *   exactly A's declared remaining. The session wiring is pinned in PassageWiringPinTest.
     */
    @Test
    fun `a release mid-fill latches the pair and serves every declared frame once, in order`() {
        for ((remaining, feedFrames) in listOf(2_000 to 1_000, 3_000 to 2_500)) {
            val rig = PassageSeam.HostRig(ch, 8_000)
            val cfg = rig.config(2_000)
            assertTrue("R=$remaining wanted before engaging", rig.host.wantsEngagement(cfg, remaining.toLong()))
            assertTrue(rig.engage(2_000, remainingFrames = remaining.toLong()))
            val served = ArrayList<Float>()
            var fed = 0
            while (fed < feedFrames) {
                val n = minOf(PassageSeam.RIG_CHUNK, feedFrames - fed)
                rig.feed(seqRun(1000f, fed, n)).forEach { served.add(it) }
                fed += n
            }
            val packedBefore = served.size / ch
            assertEquals("R=$remaining: the rest is held", feedFrames - packedBefore, rig.held)
            assertEquals(St.HOLD, rig.state)

            rig.host.release(null)
            assertFalse("R=$remaining original remaining: latched", rig.host.wantsEngagement(cfg, remaining.toLong()))
            assertFalse("R=$remaining remaining left: latched", rig.host.wantsEngagement(cfg, (remaining - feedFrames).toLong()))
            var lead = 0
            while (true) {
                val out = rig.serveLead(PassageSeam.RIG_CHUNK)
                if (out.isEmpty()) break
                lead += out.size / ch
                out.forEach { served.add(it) }
            }
            assertEquals("R=$remaining: the lead is everything held", feedFrames - packedBefore, lead)
            assertEquals(St.IDLE, rig.state)

            val rest = remaining - feedFrames
            var passed = 0
            while (passed < rest) {
                val n = minOf(PassageSeam.RIG_CHUNK, rest - passed)
                val chunk = seqRun(1000f, feedFrames + passed, n)
                val o = rig.feed(chunk)
                assertTrue("R=$remaining: post-release pass-through is unchanged", chunk.contentEquals(o))
                o.forEach { served.add(it) }
                passed += n
            }
            assertEquals("R=$remaining: every declared frame is delivered once", remaining, served.size / ch)
            for (k in 0 until remaining) {
                assertEquals("R=$remaining frame $k ch0", 1000f + k, served[k * ch], 0f)
                assertEquals("R=$remaining frame $k ch1", 1000f + k, served[k * ch + 1], 0f)
            }
            assertFalse("R=$remaining: still latched after the tail", rig.host.wantsEngagement(cfg, 1_000L))
        }
    }

    /**
     * TA1 (what tested): the session now hands the host `(currentTargetFrames - framesEmitted).coerceAtLeast(0L)` (Rite of the Anchored Ceiling close, B4); the claim
     *   that 0 is treated as the old negative was is checked on the REAL host, side by side, for a remaining of 0 and of -132,095 (a 131,072-tap room's decay past the
     *   declared end at block 1,024): `wantsEngagement` answers the same (true: 0 and -132,095 are both <= the window 336,000); `engage` with a ring deep enough to pass the
     *   transient test (120,000) refuses both (lf = min(fade, cap, remaining) is 0 or negative, below the 960 floor), leaves both hosts IDLE with lfArmed 0, and latches the
     *   pair in both (a second `wantsEngagement` is false for both).
     * TA2 (user-observable): no crossfade is ever attempted inside the room's decay after a track's declared end, exactly as before the clamp.
     * TA3 (semantics): the B4 cure's "no behaviour change" (the PassageHost contract never receives a negative remaining; engage's Lf floor refuses 0 as it refused a negative).
     */
    @Test
    fun `a remaining clamped to zero is treated exactly as the negative it replaced`() {
        val results = listOf(0L, -132_095L).map { remaining ->
            val h = host()
            val c = cfg()
            val wanted = h.wantsEngagement(c, remaining)
            val engaged = h.engage(c, bytes(120_000), bpf, remaining)
            listOf(wanted, engaged, h.st(), h.lfArmed, h.wantsEngagement(c, remaining))
        }
        assertEquals(listOf(true, false, St.IDLE, 0, false), results[0])
        assertEquals("0 and a negative remaining are indistinguishable to the host", results[0], results[1])
    }
}
