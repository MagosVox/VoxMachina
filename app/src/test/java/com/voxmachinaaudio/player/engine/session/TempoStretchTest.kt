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

import com.voxmachinaaudio.player.common.TempoSource
import com.voxmachinaaudio.player.common.TempoStretch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** The pitch-preserving time stretch of a held tail. */
class TempoStretchTest {

    private val rate = 48_000

    private fun source(x: FloatArray, channels: Int) = TempoSource { from, frames, into ->
        System.arraycopy(x, from * channels, into, 0, frames * channels)
    }

    /** [x] stretched into [span] frames, asked for [slice] frames at a time. */
    private fun render(
        x: FloatArray, span: Int, channels: Int = 1, slice: Int = 4_096, beat: Double = 0.0, period: Double = 0.0,
    ): FloatArray {
        val stretch = TempoStretch(channels, rate)
        stretch.begin(source(x, channels), x.size / channels, span, beat, period)
        val out = FloatArray(span * channels)
        val chunk = FloatArray(slice * channels)
        var at = 0
        while (true) {
            val n = stretch.render(chunk, slice)
            if (n == 0) break
            System.arraycopy(chunk, 0, out, at * channels, n * channels)
            at += n
        }
        assertEquals("frames rendered", span, at)
        assertEquals(0, stretch.remainingFrames)
        return out
    }

    private fun noise(frames: Int): FloatArray {
        val random = Random(5)
        return FloatArray(frames) { random.nextFloat() - 0.5f }
    }

    private fun tone(frames: Int, hz: Double) = FloatArray(frames) { (0.5 * sin(2 * PI * hz * it / rate)).toFloat() }

    /**
     * TA1: noise stretched to shorter, longer and equal lengths, and into a few frames; asserts the exact length,
     *   the first and last source frames at the two ends, no sample above the source peak, and a copy when equal.
     * TA2: the held end of a track plays for exactly as long as planned, from where it left off to its last sample,
     *   and never louder.
     * TA3: local contract: output 0 is source 0, output span - 1 is source h - 1.
     */
    @Test
    fun `the output has the exact length, both ends and no higher peak`() {
        val x = noise(2 * rate)
        val peak = x.maxOf { abs(it) }
        for (span in listOf(x.size * 9 / 10, x.size * 11 / 10, x.size + 1)) {
            val out = render(x, span, period = 0.5 * rate)
            assertEquals("first of $span", x.first(), out.first(), 0f)
            assertEquals("last of $span", x.last(), out.last(), 0f)
            assertTrue("peak of $span", out.all { abs(it) <= peak })
        }
        assertArrayEquals(x, render(x, x.size, period = 0.5 * rate), 0f)
        for (frames in listOf(1, 2, 50)) render(x.copyOf(frames), frames + 3)
        render(x, 0)
    }

    /**
     * TA1: a stereo pair (the second channel the first negated) rendered in one call's worth and in slices of 1, 7,
     *   256 and 1000 frames.
     * TA2: the stretched music does not depend on how the engine happens to chunk it, and the two channels stay
     *   together.
     * TA3: local contract: slice independence, one join for all channels.
     */
    @Test
    fun `the result is the same however the calls divide it`() {
        val mono = noise(rate)
        val x = FloatArray(mono.size * 2) { if (it % 2 == 0) mono[it / 2] else -mono[it / 2] }
        val span = mono.size * 108 / 100
        val whole = render(x, span, channels = 2, slice = span, beat = 1_000.0, period = 0.4 * rate)
        for (slice in listOf(1, 7, 256, 1_000)) {
            assertArrayEquals("$slice", whole, render(x, span, 2, slice, 1_000.0, 0.4 * rate), 0f)
        }
        for (f in 0 until span) assertEquals("frame $f", whole[2 * f], -whole[2 * f + 1], 0f)
    }

    /**
     * TA1: one click on each beat, stretched both ways; asserts each inner click comes out once, within two frames of
     *   its beat's place in the output, and that nothing else sounds.
     * TA2: the drum hits of the outgoing track land where the match planned them, none doubled or lost.
     * TA3: local contract: a beat at source x sits at x span / h; material with nothing periodic keeps it exact.
     */
    @Test
    fun `clicks on the beat land on the stretched beat`() {
        val h = 4 * rate
        val period = 0.5 * rate
        val beats = (0..6).map { (7_000 + it * period).toInt() }
        val x = FloatArray(h)
        beats.forEach { x[it] = 0.9f }
        for (span in listOf(h * 92 / 100, h * 108 / 100)) {
            val out = render(x, span, beat = 7_000.0, period = period)
            val heard = out.indices.filter { abs(out[it]) > 0.01f }
            assertEquals("span $span: $heard", beats.size, heard.size)
            beats.zip(heard).forEach { (beat, at) ->
                assertEquals("span $span beat $beat", (beat.toDouble() * span / h).roundToInt().toDouble(), at.toDouble(), 2.0)
            }
        }
    }

    /**
     * TA1: a 440 Hz tone, with beats at 120 BPM, stretched by 8 percent each way; asserts the tone's frequency,
     *   counted from its upward zero crossings, stays within 1 percent.
     * TA2: a held note keeps its pitch while the tempo changes.
     * TA3: local contract: a stretch, not a resample (which would move the pitch by 8 percent).
     */
    @Test
    fun `a held tone keeps its pitch`() {
        val x = tone(4 * rate, 440.0)
        for (span in listOf(x.size * 92 / 100, x.size * 108 / 100)) {
            val out = render(x, span, beat = 0.0, period = 0.5 * rate)
            var crossings = 0
            for (i in 1 until out.size) if (out[i - 1] < 0f && out[i] >= 0f) crossings++
            assertEquals("span $span", 440.0, crossings * rate.toDouble() / out.size, 4.4)
        }
    }

    /**
     * TA1: two seconds of silence stretched.
     * TA2: a silent ending stays silent.
     * TA3: local contract: the matcher has no energy to divide by and writes zeros.
     */
    @Test
    fun `silence stays silent`() {
        assertTrue(render(FloatArray(2 * rate), 2 * rate * 107 / 100, period = 0.5 * rate).all { it == 0f })
    }

    /**
     * TA1: after a warm-up, the bytes this thread allocates across one `begin` and the whole render of a second of
     *   audio, the least of three readings.
     * TA2: the stretch cannot stall playback on the garbage collector.
     * TA3: local contract: everything is allocated by the constructor.
     */
    @Test
    fun `begin and render allocate nothing`() {
        val x = tone(rate, 220.0)
        val span = rate * 106 / 100
        val from = source(x, 1)
        val stretch = TempoStretch(1, rate)
        val chunk = FloatArray(1_024)
        fun run() {
            stretch.begin(from, x.size, span, 100.0, 0.25 * rate)
            while (stretch.render(chunk, 1_024) > 0) Unit
        }
        repeat(5) { run() }
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val thread = Thread.currentThread().id
        val least = (1..3).minOf {
            val before = bean.getThreadAllocatedBytes(thread)
            run()
            bean.getThreadAllocatedBytes(thread) - before
        }
        assertEquals(0L, least)
    }
}
