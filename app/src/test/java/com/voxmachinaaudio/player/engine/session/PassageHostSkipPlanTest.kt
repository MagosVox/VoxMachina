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
import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The host half of a matched skip: what a plan changes, and that everything that voids it leaves today's skip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PassageHostSkipPlanTest {

    private val ch = 2
    private val rate = 8_000
    private val chunk = PassageSeam.RIG_CHUNK
    private val withdrawn = 16_000
    private val span = 4_000
    private val spec = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 2, bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE, endpointAddress = 0x07, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    // The outgoing beat 1024 frames in, one every 4000; the cut at 0 and no delay: the wait is 1024, four chunks.
    private val outgoing = BeatGrid(0.5, 1024.0 / 8_000).let {
        TempoGrid(head = it, tail = it, firstBlockEndSec = 1_000.0, blockStepSec = 1.0, blocks = emptyList())
    }
    private val incoming = BeatGrid(0.525, 0.0)

    private fun loaded(): PassageSeam.HostRig {
        val rig = PassageSeam.HostRig(ch, rate)
        rig.host.adoptSkipSegment(allocateSkipSegment(spec, chunk)!!, spec)
        val segment = rig.host.skipSegmentBuffer!!
        for (k in 0 until withdrawn) {
            val v = (6_000 * kotlin.math.sin(k * 0.05)).toInt().toShort()
            segment.putShort(k * 4, v)
            segment.putShort(k * 4 + 2, v)
        }
        assertEquals(span, rig.host.loadSkip(withdrawn * 4, span.toLong()))
        return rig
    }

    private val published = ArrayList<CrossfadeStretch>()

    private fun plan(rig: PassageSeam.HostRig, discarded: Long = withdrawn.toLong(), exact: Boolean = true, tempo: BeatGrid = incoming) =
        rig.host.planSkip(
            SkipMatch(outgoing, tempo, exact) { published += it }, cutFrames = 0L, discardedFrames = discarded,
            positionFrames = 0L, positionExact = exact, withdrawnBytes = withdrawn * 4, mixEndFrames = -1L,
        )

    private fun steady(rig: PassageSeam.HostRig) {
        rig.host.chainSteadyFrames = Int.MAX_VALUE.toLong()
    }

    private fun prefix(rig: PassageSeam.HostRig, chunks: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        repeat(chunks) { out.write(rig.host.takePrefix()!!) }
        return out.toByteArray()
    }

    private fun mix(rig: PassageSeam.HostRig): FloatArray =
        rig.feed(FloatArray(6_000 * ch) { 0.1f + (it % 97) * 1e-4f })

    /** The skip with no plan at all, after [chunks] prefix chunks. */
    private fun today(chunks: Int): Pair<ByteArray, FloatArray> {
        val rig = loaded()
        return prefix(rig, chunks) to mix(rig)
    }

    private fun assertToday(label: String, rig: PassageSeam.HostRig, before: ByteArray, chunks: Int) {
        val (bytes, mixed) = today(chunks)
        assertArrayEquals("$label: the raw frames", bytes, before)
        assertArrayEquals("$label: the mix", mixed, mix(rig), 0f)
        assertTrue("$label: nothing published", published.isEmpty())
    }

    /**
     * TA1: a plan from a zero cut with the beat 1024 frames on; asserts four raw chunks of wait, each the withdrawn
     *   bytes, then the mix over today's span, publishing 3810 held frames at 1.05 once, with an A side that differs
     *   from the unmatched one.
     * TA2: the old song plays on just long enough, then fades at the new tempo over the usual length.
     * TA3: local contract: the wait in whole chunks and h = round(span / s).
     */
    @Test
    fun `a plan waits its exact chunks and stretches over today's span`() {
        val rig = loaded()
        steady(rig)
        plan(rig)
        var chunks = 0
        val out = java.io.ByteArrayOutputStream()
        while (rig.host.skipWaitPending) {
            out.write(rig.host.takePrefix()!!)
            chunks++
        }
        assertEquals(4, chunks)
        assertArrayEquals(today(4).first, out.toByteArray())
        assertEquals(span, rig.host.mixSpanFrames)
        assertTrue("nothing is published before the mix starts", published.isEmpty())
        val mixed = mix(rig)
        assertEquals(listOf(CrossfadeStretch(1.05, 3810)), published)
        val plain = today(4).second
        assertEquals(plain.size, mixed.size)
        assertFalse("the leaving side is stretched", plain.contentEquals(mixed))
        assertArrayEquals("after the span both are the new song alone", plain.copyOfRange(span * ch, plain.size),
            mixed.copyOfRange(span * ch, mixed.size), 0f)
        assertEquals(PassageSeam.St.IDLE, rig.state)
    }

    /**
     * TA1: a plan, then one prefix chunk past the wait (the next track late), a changed chain delay, or a busy chain
     *   before the first mixed chunk; asserts raw frames and mix identical to the unmatched skip's and nothing shown.
     * TA2: when the match can no longer be kept, the skip sounds exactly as it does without it.
     * TA3: regression guard over the one check at the mix's first chunk.
     */
    @Test
    fun `a late next track, a new delay or a busy chain drops the plan to today's mix`() {
        val voids: List<Triple<String, Int, (PassageSeam.HostRig) -> Unit>> = listOf(
            Triple("late", 5) { _ -> },
            Triple("delay", 4) { rig -> rig.host.noteChain(64, false, chunk) },
            Triple("busy", 4) { rig -> rig.host.noteChain(0, true, chunk) },
        )
        for ((label, chunks, void) in voids) {
            val rig = loaded()
            steady(rig)
            plan(rig)
            assertTrue("$label: planned", rig.host.skipWaitPending)
            val before = prefix(rig, chunks)
            void(rig)
            assertToday(label, rig, before, chunks)
        }
    }

    /**
     * TA1: refusals at the plan (a busy chain, a position not exact, a tempo past the limit, no beat, a delay changed
     *   within the discarded audio); asserts no wait and the unmatched skip's frames.
     * TA2: a skip that cannot be matched is the ordinary skip.
     * TA3: regression guard over planSkip's refusals.
     */
    @Test
    fun `a refused plan leaves today's skip`() {
        val refusals: List<Pair<String, (PassageSeam.HostRig) -> Unit>> = listOf(
            "busy" to { rig -> rig.host.noteChain(0, true, chunk); plan(rig) },
            "inexact" to { rig -> steady(rig); plan(rig, exact = false) },
            "tempo" to { rig -> steady(rig); plan(rig, tempo = BeatGrid(0.56, 0.0)) },
            "no beat" to { rig -> steady(rig); plan(rig, tempo = BeatGrid.NONE) },
            "new delay" to { rig -> steady(rig); rig.host.noteChain(64, false, chunk); plan(rig) },
        )
        for ((label, attempt) in refusals) {
            val rig = loaded()
            attempt(rig)
            assertFalse("$label: no wait", rig.host.skipWaitPending)
            assertToday(label, rig, prefix(rig, 4), 4)
        }
    }

    /**
     * TA1: a delay change, then a few chunks, a skip discarding more than those; the same after enough chunks that the
     *   discarded audio is all newer than the change; asserts refused, then planned.
     * TA2: just after changing a sound setting a skip is ordinary, and matched again once the old audio is gone.
     * TA3: regression guard: the delay must have held over every frame the cut discards.
     */
    @Test
    fun `a changed delay blocks the plan until the older audio is out of the ring`() {
        for ((chunks, planned) in listOf(2 to false, 62 to false, 63 to true)) {
            val rig = loaded()
            steady(rig)
            rig.host.noteChain(64, false, chunk) // the change itself starts the count
            repeat(chunks) { rig.host.noteChain(64, false, chunk) }
            plan(rig, discarded = 16_000L)
            assertEquals("$chunks chunks (${chunks * chunk} frames) since the change", planned, rig.host.skipWaitPending)
        }
    }

    /**
     * TA1: the same plan with the last mix ending one frame after the cut, then exactly at it; asserts refused with the
     *   unmatched skip's frames, then planned.
     * TA2: a skip is matched again from the moment the earlier fade has been heard out.
     * TA3: local contract: a cut before the mix's end is refused, a cut at it is not.
     */
    @Test
    fun `a cut before the last mix's end is refused and a cut at it is planned`() {
        val end = 5_000L
        for ((cut, planned) in listOf(end - 1 to false, end to true)) {
            val rig = loaded()
            steady(rig)
            rig.host.planSkip(
                SkipMatch(outgoing, incoming, true) { published += it }, cutFrames = cut,
                discardedFrames = withdrawn.toLong(), positionFrames = 0L, positionExact = true,
                withdrawnBytes = withdrawn * 4, mixEndFrames = end,
            )
            assertEquals("cut $cut, mix end $end", planned, rig.host.skipWaitPending)
            if (!planned) assertToday("cut $cut", rig, prefix(rig, 4), 4)
        }
    }
}
