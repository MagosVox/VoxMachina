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

import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageSourceKind
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoStretch
import com.voxmachinaaudio.player.engine.session.PassageSeam.St
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PassageHost] under a beat-match plan, driven as the assembler drives it. The outgoing track's frame k is 1000+k on
 * channel 0 and its negation on channel 1, the incoming track's frame j is 5000+j likewise.
 */
class PassageHostStretchTest {

    private val rate = 8_000
    private val chunk = PassageSeam.RIG_CHUNK
    private val fade = 32_000 // the unmatched hold, frames
    private val guardAndThreshold = 4_000 + 16_000 // 500 ms and the 2 s prewarm threshold

    /** Periods 0.5 s out and 0.525 s in (s = 1.05); beats at the outgoing end and the incoming start. */
    private val beats = beatsOf(0.5, 0.0, 0.525, 0.0)

    private fun config(beats: PassageBeats?, transitionSeconds: Int = 12) =
        PassageSeam.configFor(fade.toLong(), rate, seconds = transitionSeconds).copy(beats = beats)

    private fun seq(base: Float, from: Int, n: Int): FloatArray =
        FloatArray(n * 2) { val v = base + from + it / 2; if (it % 2 == 1) -v else v }

    private fun PassageSeam.HostRig.engageWith(
        beats: PassageBeats?, depthFrames: Long = 1_000_000L, remaining: Long = 40_000L,
    ): Boolean = host.engage(config(beats), (depthFrames * 8).toInt(), 8, remaining)

    private val planned = PassageStretchPlan.heldFrames(beats, rate, 0, fade.toLong(), fade.toLong(), chunk.toLong()).toInt()

    /** One whole crossfade: 40000 outgoing frames, the arm, 40000 incoming. Everything the packer got, in order. */
    private fun crossfade(rig: PassageSeam.HostRig): Pair<FloatArray, Int> {
        val held = rig.feed(seq(1000f, 0, 40_000))
        val span = rig.arm()
        return (held + rig.feed(seq(5000f, 0, 40_000))) to span
    }

    /**
     * TA1: a crossfade with no beats, then with beats refused for each reason (tempo outside the limit, the chain busy,
     *   a ring one frame too shallow for h, no beat position that fits); asserts the packer's frames, the hold length
     *   and the span are identical, and no plan is reported.
     * TA2: a pair that cannot be matched gets exactly the crossfade it gets today.
     * TA3: local contract: a refusal falls through to the unmatched test in the same call.
     */
    @Test
    fun `with no plan the output is bit identical for every refusal`() {
        val control = PassageSeam.newHost(2, rate)
        assertTrue(control.engageWith(null))
        val (expected, span) = crossfade(control)
        assertEquals(fade, span)
        assertTrue("control: these beats do plan", planned in 1 until fade)

        val refusals = mapOf<String, (PassageSeam.HostRig) -> Boolean>(
            "tempo" to { it.engageWith(beatsOf(0.5, 0.0, 0.6, 0.0)) },
            "chain busy" to { it.host.chainBusy = true; it.engageWith(beats) },
            "ring too shallow" to { it.engageWith(beats, depthFrames = guardAndThreshold + planned - 1L) },
            "no beat fits" to { it.engageWith(beatsOf(5.0, 4.5, 5.0, 0.0)) },
        )
        for ((why, engage) in refusals) {
            val rig = PassageSeam.newHost(2, rate)
            assertTrue(why, engage(rig))
            assertNull(why, rig.host.plannedStretch?.heldFrames)
            assertNull(why, rig.host.plannedStretch)
            assertEquals(why, fade, rig.host.lfArmed)
            val (out, got) = crossfade(rig)
            assertEquals(why, span, got)
            assertArrayEquals(why, expected, out, 0f)
        }
        val exact = PassageSeam.newHost(2, rate)
        assertTrue(exact.engageWith(beats, depthFrames = guardAndThreshold + planned.toLong()))
        assertEquals("a ring of exactly G + threshold + h plans", planned, exact.host.plannedStretch?.heldFrames)
    }

    /**
     * TA1: a slower outgoing side (s below 1), whose hold is longer than the unmatched one; asks `wantsEngagement`
     *   with and without beats just outside today's window, then engages there with a shallow ring and again later.
     * TA2: a longer hold is started early enough, and when it cannot be, the ordinary crossfade still starts at its
     *   own time with its own length.
     * TA3: local contract: the plan opens the window at max(h, Lf) + 1 s; a refusal there latches nothing.
     */
    @Test
    fun `a longer plan opens the window earlier and its refusal leaves the unmatched engagement`() {
        val longer = beatsOf(0.5, 0.3, 0.46, 0.0)
        val wide = config(longer, transitionSeconds = fade / rate).copy(outgoingDurationFrames = 4L * fade, nextDurationFrames = 4L * fade)
        val host = PassageSeam.newHost(2, rate).host
        val remaining = fade + 9_000L // past today's window of fade + 1 s
        assertFalse(host.wantsEngagement(wide.copy(beats = null), remaining))
        assertTrue(host.wantsEngagement(wide, remaining))
        assertFalse(host.engage(wide, (guardAndThreshold + 1_000) * 8, 8, remaining))
        assertEquals(PassageState.IDLE, host.state)
        assertTrue(host.wantsEngagement(wide, fade + 8_000L))
        assertTrue(host.engage(wide, (guardAndThreshold + 1_000) * 8, 8, fade + 8_000L))
        assertNull(host.plannedStretch?.heldFrames)
        assertEquals(fade, host.lfArmed)

        val deep = PassageSeam.newHost(2, rate).host
        assertTrue(deep.engage(wide, 1_000_000 * 8, 8, remaining))
        assertTrue("h ${deep.lfArmed} is longer than today's $fade", deep.lfArmed > fade)
        assertEquals(deep.lfArmed, deep.plannedStretch?.heldFrames)
    }

    /**
     * TA1: engages a plan, feeds the outgoing track in chunks, arms and feeds the incoming one; asserts the frames
     *   packed during the hold are the outgoing ones untouched, the span is round(h s) while the source count is h,
     *   mix frame j is the oracle of the stretched held tail (built by a second stretcher over exactly those h frames)
     *   and incoming frame j from j = 0, and every frame after the span is the incoming one.
     * TA2: the next track is never altered and starts on the first mixed frame; the outgoing one plays on untouched
     *   until the crossfade, then every held frame is heard once, stretched.
     * TA3: local contract: only the held tail is stretched, as the mix pulls it.
     */
    @Test
    fun `the held tail is stretched once over the span and the incoming track enters at mix frame zero`() {
        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.engageWith(beats))
        assertEquals(planned, rig.host.lfArmed)
        assertEquals(1.05, rig.host.plannedStretch!!.stretch, 1e-12)
        // A row that arrives after the engagement does not move the latched plan.
        assertFalse(rig.host.wantsEngagement(config(beatsOf(0.5, 0.0, 0.48, 0.0)), 40_000L))
        assertEquals(1.05, rig.host.plannedStretch!!.stretch, 1e-12)
        val fed = planned + 1_000
        assertArrayEquals(seq(1000f, 0, 1_000), rig.feed(seq(1000f, 0, fed)), 0f)

        val span = PassageStretchPlan.spanFor(planned.toLong(), 1.05).toInt()
        assertEquals(span, rig.host.spanForArm)
        assertEquals(span, rig.arm())
        assertEquals(planned, rig.host.mixSourceFrames)
        assertEquals(span, rig.host.mixSpanFrames)

        val tail = seq(1000f, 1_000, planned)
        val stretched = FloatArray(span * 2)
        TempoStretch(2, rate).apply {
            begin({ from, n, into -> System.arraycopy(tail, from * 2, into, 0, n * 2) }, planned, span, planned.toDouble(), 4_000.0)
            val slice = FloatArray(chunk * 2)
            var at = 0
            while (at < span) {
                val n = render(slice, chunk)
                System.arraycopy(slice, 0, stretched, at * 2, n * 2)
                at += n
            }
        }
        val out = rig.feed(seq(5000f, 0, span + 500))
        assertEquals((span + 500) * 2, out.size)
        for (j in 0 until span) {
            val expect = PassageSeam.oracle(stretched[2 * j], 5000f + j, j, span, 1f).toFloat()
            assertEquals("frame $j", expect, out[2 * j], 5e-3f)
            assertEquals("frame $j ch1", -expect, out[2 * j + 1], 5e-3f)
        }
        assertArrayEquals(seq(5000f, span, 500), out.copyOfRange(span * 2, out.size), 0f)
        assertEquals(St.IDLE, rig.state)
        assertNull(rig.host.plannedStretch?.heldFrames)
    }

    /**
     * TA1: a plan armed with the incoming source ending after 1000 frames, the rest drained at the zero-frame read;
     *   asserts the mix is span frames in all and the host ends IDLE.
     * TA2: at the end of a short next track the stretched tail still fades out whole.
     * TA3: local contract: the drain serves the plan's span.
     */
    @Test
    fun `a stretched tail drains to the end of its span`() {
        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.engageWith(beats))
        rig.feed(seq(1000f, 0, planned))
        val span = rig.arm()
        val mixed = rig.feed(seq(5000f, 0, 1_000))
        assertEquals(span * 2, mixed.size + rig.serveAtZeroFrameRead().size)
        assertEquals(St.IDLE, rig.state)
        assertEquals(0, rig.held)
    }

    /**
     * TA1: for a plan that is true at engagement, `planHolds` against a hold one chunk short of h, a busy chain and a
     *   changed chain delay; then the arm with the delay changed, and again with the chain busy, asserting no plan, a
     *   span of the held frames, and every mix frame the unmatched law over the unstretched tail and the incoming one.
     * TA2: when the match is no longer true the tracks still crossfade, the ordinary way.
     * TA3: local contract: a stale plan is dropped at the arm and the held tail takes the unmatched mix.
     */
    @Test
    fun `a voided plan is dropped at the arm and the held tail mixes unmatched`() {
        val voids = mapOf<String, (PassageSeam.HostRig) -> Unit>(
            "delay changed" to { it.host.chainDelayFrames = 256 },
            "chain busy" to { it.host.chainBusy = true },
        )
        for ((why, void) in voids) {
            val rig = PassageSeam.newHost(2, rate)
            assertTrue(rig.engageWith(beats))
            rig.feed(seq(1000f, 0, planned - chunk))
            assertFalse("short of h", rig.host.planHolds())
            rig.feed(seq(1000f, planned - chunk, chunk))
            assertTrue(why, rig.host.planHolds())
            void(rig)
            assertFalse(why, rig.host.planHolds())

            assertEquals(why, planned, rig.arm())
            assertNull(why, rig.host.plannedStretch)
            assertEquals(why, St.MIX, rig.state)
            assertEquals(why, planned, rig.host.mixSourceFrames)
            val out = rig.feed(seq(5000f, 0, planned))
            for (j in 0 until planned) {
                val expect = PassageSeam.oracle(1000f + j, 5000f + j, j, planned, 1f).toFloat()
                assertEquals("$why frame $j", expect, out[2 * j], 5e-3f)
            }
            assertEquals(why, St.IDLE, rig.state)
        }
    }

    /**
     * TA1: a host just built, engaged with beats before any chunk has told it the chain's state; asserts the unmatched
     *   hold and no plan, and that the same engagement plans once the chain is known to be at rest.
     * TA2: a match is never made on a processing delay that has not been read yet.
     * TA3: local contract: `chainBusy` is true until the first write.
     */
    @Test
    fun `a new host latches no plan before its first chunk`() {
        val fresh = PassageHost(2, chunk, rate)
        assertTrue(fresh.chainBusy)
        assertTrue(fresh.engage(config(beats), 1_000_000 * 8, 8, 40_000L))
        assertNull(fresh.plannedStretch)
        assertEquals(fade, fresh.lfArmed)

        val rested = PassageHost(2, chunk, rate).also { it.chainBusy = false }
        assertTrue(rested.engage(config(beats), 1_000_000 * 8, 8, 40_000L))
        assertEquals(planned, rested.plannedStretch?.heldFrames)
    }

    /**
     * TA1: a plan latched and its h held, then ring-out fed in behind the note that it is ring-out; asserts the arm
     *   drops the plan and mixes the held frames unmatched.
     * TA2: a track that ran out before the next was ready crossfades the ordinary way.
     * TA3: local contract: ring-out in the hold voids the plan.
     */
    @Test
    fun `ring out entering the hold drops the plan at the arm`() {
        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.engageWith(beats))
        rig.feed(seq(1000f, 0, planned))
        rig.host.noteRingOut()
        rig.feed(FloatArray(chunk * 2))
        assertEquals(planned, rig.held)
        assertFalse(rig.host.planHolds())
        assertEquals(planned, rig.arm())
        assertNull(rig.host.plannedStretch)
    }

    /**
     * TA1: an incoming track of 50000 frames, under twice the h the pair would otherwise take; asserts the plan's h and
     *   span are at most half of it, and that after the plan is dropped at the arm `armValid` still admits the fade.
     * TA2: a short next track is matched over less, and a match lost at the last moment still leaves a crossfade.
     * TA3: local contract: h is bounded by dB / 2; the unmatched arm measures the next track against the held frames.
     */
    @Test
    fun `a short incoming track bounds h and keeps the fade when the plan is dropped`() {
        val incoming = 50_000L
        assertTrue("control: the unbounded h is over half of it", 2L * planned > incoming)
        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.host.engage(config(beats).copy(nextDurationFrames = incoming), 1_000_000 * 8, 8, 40_000L))
        val h = rig.host.plannedStretch!!.heldFrames
        assertTrue("h $h", 2L * h <= incoming)
        assertTrue("span ${rig.host.spanForArm}", 2L * rig.host.spanForArm <= incoming)
        rig.feed(seq(1000f, 0, h))

        rig.host.chainDelayFrames = 256
        rig.host.dropStalePlan()
        assertNull(rig.host.plannedStretch)
        assertEquals(h, rig.host.spanForArm)
        assertTrue(
            PassageHost.armValid(
                com.voxmachinaaudio.player.common.FidelityPolicy.WIDE, true, true, rate, 7L, rig.host.armedNextEntryId,
                incoming, rig.host.heldFrames, PassageSourceKind.PCM, 44_100, rig.host.spanForArm,
            ),
        )
    }

    /**
     * TA1: a late engagement, 25500 frames of the outgoing track declared to remain, where the largest fit under the
     *   bare remainder (24000) lies within 250 ms of it; the track then delivers 1900 frames (under 250 ms) fewer.
     *   Asserts the plan takes 20000, the hold fills, the plan still holds and arms; and that with ample remaining the
     *   h is the one the planner gives without any slack.
     * TA2: a track that ends a little earlier than its declared length still crossfades after a late start (a seek
     *   near the end), and an ordinary transition is matched as before.
     * TA3: local contract: the remaining-frames bound on h is taken 250 ms short.
     */
    @Test
    fun `a track under a quarter second short still fades after a late engagement`() {
        val remaining = 25_500L
        val delivered = remaining.toInt() - 1_900
        val bare = PassageStretchPlan.heldFrames(beats, rate, 0, remaining, remaining, chunk.toLong())
        assertEquals("control: without slack the plan would outrun what arrives", 24_000L, bare)
        assertTrue(bare > delivered)

        val normal = PassageSeam.newHost(2, rate)
        assertTrue(normal.engageWith(beats))
        assertEquals(planned, normal.host.plannedStretch?.heldFrames)

        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.host.wantsEngagement(config(beats), remaining))
        assertTrue(rig.engageWith(beats, remaining = remaining))
        assertEquals(20_000, rig.host.plannedStretch!!.heldFrames)
        rig.feed(seq(1000f, 0, delivered))
        assertEquals(20_000, rig.held)
        assertTrue(rig.host.planHolds())
        assertEquals(PassageStretchPlan.spanFor(20_000L, 1.05).toInt(), rig.arm())
        assertEquals(St.MIX, rig.state)
    }

    /**
     * TA1: disposes a planned host while holding and again while mixing (what a seek, a skip or a stop does); asserts
     *   it passes chunks through with no plan, and that its next unmatched crossfade is identical to a fresh host's.
     * TA2: after a seek, skip or stop during a matched transition nothing of it lingers in what plays next.
     * TA3: local contract: dispose clears the plan. A pause feeds the host nothing, so it has no case here.
     */
    @Test
    fun `dispose during the hold or the mix leaves no plan behind`() {
        val fresh = PassageSeam.newHost(2, rate)
        assertTrue(fresh.engageWith(null))
        val expected = crossfade(fresh).first
        for (mixing in listOf(false, true)) {
            val rig = PassageSeam.newHost(2, rate)
            assertTrue(rig.engageWith(beats))
            rig.feed(seq(1000f, 0, planned))
            if (mixing) {
                rig.arm()
                rig.feed(seq(5000f, 0, 1_000))
            }
            rig.dispose()
            assertEquals(St.IDLE, rig.state)
            assertNull(rig.host.plannedStretch?.heldFrames)
            assertEquals(0, rig.host.mixSourceFrames)
            val through = seq(9000f, 0, chunk)
            assertArrayEquals(through, rig.feed(through), 0f)
            assertTrue(rig.engageWith(null))
            assertArrayEquals("mixing=$mixing", expected, crossfade(rig).first, 0f)
        }
    }

    /**
     * TA1: a placement deferred behind a released tail when a seek arrives (what the session does: run it, then
     *   dispose), from a planned hold; asserts the body ran once, no plan remains, and the next engagement latches the
     *   same plan again.
     * TA2: seeking across a track change drops that transition's match, and the next one is matched as usual.
     * TA3: local contract: release clears the plan; nothing is latched against the pair afterwards.
     */
    @Test
    fun `a seek over a deferred placement drops the plan and the next approach plans afresh`() {
        val rig = PassageSeam.newHost(2, rate)
        assertTrue(rig.engageWith(beats))
        rig.feed(seq(1000f, 0, planned))
        var runs = 0
        rig.release { runs++ }
        assertTrue(rig.host.owesRelease)
        rig.host.runDeferred()
        rig.dispose()
        assertEquals(1, runs)
        assertNull(rig.host.plannedStretch?.heldFrames)
        assertTrue(rig.host.wantsEngagement(config(beats), 40_000L))
        assertTrue(rig.engageWith(beats))
        assertEquals(planned, rig.host.plannedStretch?.heldFrames)
    }
}
