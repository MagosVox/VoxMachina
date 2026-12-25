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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.TempoGrid
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The beat at each end of a track and in its inner blocks, over synthetic tracks. A grid is "engaged" when it states a
 * beat. An engaged grid is judged against the beats as written: period within 0.05%, every beat of the stretch within
 * the stated time of the grid. A stretch with no trustworthy beat must not engage.
 *
 * Known and accepted, and so not asserted either way: an intro or outro of 20 s in which the off-beat dominates (a
 * loud off-beat bass and hat over a faint kick) can lock half a beat away.
 */
class TempoAccumulatorTest {

    /** A synthetic track: mono samples and the instants, as written, of the beats that are played. */
    private class Song(val rate: Int, val samples: FloatArray, val beats: DoubleArray) {
        val seconds get() = samples.size.toDouble() / rate
    }

    /**
     * One section: [kind] is "full" (kick, snare on alternate beats, off-beat hat), "none" (no beat, stray soft notes),
     * "pad" (no beat and no notes, only the held chord, faded in when it opens the track) or "clicks".
     */
    private class Part(val kind: String, val seconds: Double)

    private fun full(seconds: Double) = Part("full", seconds)
    private fun none(seconds: Double) = Part("none", seconds)
    private fun pad(seconds: Double) = Part("pad", seconds)

    private class Spec(
        val bpm: Double,
        val parts: List<Part>,
        val rate: Int = 22_050,
        val jitterMs: Double = 0.0,
        val drift: Double = 0.0,
        /** The tempo of the second half; 0 keeps [bpm] throughout. */
        val secondBpm: Double = 0.0,
        /** This many last beats each come 12% later than the one before. */
        val slowingBeats: Int = 0,
        val leadingSilence: Double = 0.0,
        val trailingSilence: Double = 0.0,
        val fadeSeconds: Double = 0.0,
        val snare: Double = 0.35,
        val hat: Double = 0.15,
    )

    private fun render(spec: Spec): Song {
        val rate = spec.rate
        val random = java.util.Random(11)
        val music = spec.parts.sumOf { it.seconds }
        val x = FloatArray(((music + spec.trailingSilence) * rate).toInt())
        fun gain(at: Double) = if (spec.fadeSeconds > 0) ((music - at) / spec.fadeSeconds).coerceIn(0.0, 1.0) else 1.0
        var bound = 0.0
        val bounds = spec.parts.map { bound += it.seconds; bound to it.kind }
        fun kindAt(at: Double) = bounds.firstOrNull { at < it.first }?.second ?: "none"

        val all = ArrayList<Double>()
        var t = 0.35
        while (t < music - 0.25) {
            all.add(t)
            val fraction = t / music
            val bpm = if (spec.secondBpm > 0 && fraction > 0.5) spec.secondBpm else spec.bpm
            t += 60.0 / bpm * (1 + spec.drift * fraction)
        }
        if (spec.slowingBeats > 0) {
            val from = all.size - spec.slowingBeats
            var interval = all[from] - all[from - 1]
            for (i in from until all.size) {
                interval *= 1.12
                all[i] = all[i - 1] + interval
            }
            while (all.last() > music - 0.2) all.removeAt(all.size - 1)
        }

        val beats = ArrayList<Double>()
        for ((i, written) in all.withIndex()) {
            val at = written + spec.jitterMs / 1000.0 * random.nextGaussian()
            val next = if (i + 1 < all.size) all[i + 1] - written else 60.0 / spec.bpm
            val g = gain(written)
            when (kindAt(written)) {
                "full" -> {
                    add(x, rate, at, KICK, 0.8 * g)
                    if (i % 2 == 1) add(x, rate, at, SNARE, spec.snare * g)
                    add(x, rate, at + next / 2, HAT, spec.hat * g)
                    if (g > 0.02) beats.add(written)
                }
                "clicks" -> {
                    add(x, rate, at, CLICK, 0.8 * g)
                    if (g > 0.02) beats.add(written)
                }
            }
        }
        // Stray soft notes and a pad run through the music, so that no part of it is silent.
        var u = 0.0
        while (u < music) {
            if (kindAt(u) == "pad") {
                u += 0.2
                continue
            }
            val loud = if (kindAt(u) == "none") 2.5 else 1.0
            add(x, rate, u, SOFT, (0.05 + 0.1 * random.nextDouble()) * loud * gain(u))
            u += 0.2 + random.nextDouble() * 1.1
        }
        if (spec.parts.none { it.kind == "clicks" }) {
            for (i in 0 until (music * rate).toInt()) {
                val s = i.toDouble() / rate
                val pad = (sin(2 * PI * 220.0 * s) + sin(2 * PI * 277.2 * s)) * (1 + 0.3 * sin(2 * PI * 0.31 * s))
                val fadeIn = if (spec.parts.first().kind == "pad") (s / 2.0).coerceAtMost(1.0) else 1.0
                x[i] += (0.04 * gain(s) * fadeIn * pad).toFloat()
            }
        }
        val before = (spec.leadingSilence * rate).toInt()
        val whole = FloatArray(before + x.size)
        System.arraycopy(x, 0, whole, before, x.size)
        val shift = before.toDouble() / rate
        return Song(rate, whole, DoubleArray(beats.size) { beats[it] + shift })
    }

    private fun add(x: FloatArray, rate: Int, at: Double, voice: Int, level: Double) {
        val start = (at * rate).roundToInt()
        val length = (rate * DURATIONS[voice]).toInt()
        val noise = java.util.Random(voice.toLong() + 5)
        var phase = 0.0
        for (i in 0 until length) {
            val j = start + i
            val u = i.toDouble() / rate
            val value = when (voice) {
                KICK -> {
                    phase += 2 * PI * (50 + 100 * exp(-u / 0.02)) / rate
                    sin(phase) * exp(-u / 0.06) * min(1.0, u / 0.003) + 0.25 * (noise.nextDouble() * 2 - 1) * exp(-u / 0.003)
                }
                SNARE -> (noise.nextDouble() * 2 - 1) * exp(-u / 0.015)
                HAT -> (noise.nextDouble() * 2 - 1) * exp(-u / 0.0015)
                CLICK -> (noise.nextDouble() * 2 - 1) * exp(-u / 0.001)
                else -> sin(2 * PI * 440 * u) * min(1.0, u / 0.04) * exp(-u / 0.12)
            }
            if (j >= 0 && j < x.size) x[j] += (level * value).toFloat()
        }
    }

    private fun rowOf(samples: FloatArray, rate: Int, channels: Int = 1, slice: Int = 4_096): TempoGrid {
        val accumulator = TempoAccumulator(rate, channels)
        val buffer = FloatArray(slice * channels)
        var at = 0
        val frames = samples.size / channels
        while (at < frames) {
            val n = min(slice, frames - at)
            System.arraycopy(samples, at * channels, buffer, 0, n * channels)
            accumulator.accumulate(buffer, n)
            at += n
        }
        return accumulator.finish()
    }

    private fun rowOf(song: Song) = rowOf(song.samples, song.rate)

    /** A grid that states a beat, as positions from the decoded start. */
    private class Grid(val period: Double, val beat: Double)

    private fun engaged(grid: BeatGrid, beat: Double) = if (grid.periodSec > 0.0) Grid(grid.periodSec, beat) else null

    private fun head(grid: TempoGrid) = engaged(grid.head, grid.head.beatSec)
    private fun tail(grid: TempoGrid, song: Song) = engaged(grid.tail, song.seconds - grid.tail.beatSec)
    private fun blocks(grid: TempoGrid) = grid.blocks.map { engaged(it, it.beatSec) }

    private fun offGrid(grid: Grid, instant: Double): Double {
        val r = (instant - grid.beat).mod(grid.period)
        return min(r, grid.period - r)
    }

    /**
     * [grid] is engaged, its period within 0.05% of the mean written interval over [from]..[to] and every written beat
     * there within [within] seconds of it.
     */
    private fun assertRight(what: String, grid: Grid?, song: Song, from: Double, to: Double, within: Double) {
        assertTrue("$what: not engaged", grid != null)
        val beats = song.beats.filter { it in from..to }
        assertTrue("$what: too few written beats", beats.size > 8)
        val written = (beats.last() - beats.first()) / (beats.size - 1)
        assertEquals("$what: period", written, grid!!.period, written * 0.0005)
        val worst = beats.maxOf { offGrid(grid, it) }
        assertTrue("$what: a beat is ${worst * 1000} ms off", worst <= within)
    }

    private fun assertHead(what: String, row: TempoGrid, song: Song, within: Double = 0.010) =
        assertRight("$what head", head(row), song, 0.0, song.beats.first() + 23.0, within)

    private fun assertTail(what: String, row: TempoGrid, song: Song, within: Double = 0.010) =
        assertRight("$what tail", tail(row, song), song, song.beats.last() - 23.0, song.seconds, within)

    private fun assertBothEnds(what: String, spec: Spec, within: Double = 0.010) {
        val song = render(spec)
        val row = rowOf(song)
        assertHead(what, row, song, within)
        assertTail(what, row, song, within)
    }

    /**
     * TA1: steady drums at 72, 124 and 172 BPM and bare clicks at 96; asserts both ends engaged, right to 10 ms.
     * TA2: an ordinary track with a steady beat can be matched at either end.
     * TA3: local contract: beat times in seconds, the tail's counted back from the decoded end.
     */
    @Test
    fun `steady drums and clicks give the beat at both ends`() {
        for (bpm in listOf(72.0, 124.0, 172.0)) assertBothEnds("drums $bpm", Spec(bpm, listOf(full(60.0))))
        assertBothEnds("clicks 96", Spec(96.0, listOf(Part("clicks", 60.0))))
    }

    /**
     * TA1: drums at 124 BPM rendered at 44.1 and 96 kHz, and at 22.05 kHz in the left channel of a stereo stream.
     * TA2: the answer does not depend on the file's rate or on which side the drums sit.
     * TA3: local contract: the mono fold sees every channel; times are in seconds at any rate.
     */
    @Test
    fun `any rate and a beat in one stereo channel give the same beat`() {
        for (rate in listOf(44_100, 96_000)) assertBothEnds("$rate Hz", Spec(124.0, listOf(full(55.0)), rate = rate))
        val song = render(Spec(124.0, listOf(full(55.0))))
        val stereo = FloatArray(song.samples.size * 2) { if (it % 2 == 0) song.samples[it / 2] else 0f }
        val row = rowOf(stereo, song.rate, channels = 2)
        assertHead("left only", row, song)
        assertTail("left only", row, song)
    }

    /**
     * TA1: 6 s without a beat at each end; a 20 s breakdown in the middle; 4 s of silence after the last beat; a
     *   fade-out over the last 20 s while the beat goes on.
     * TA2: a short intro, a breakdown, trailing silence or a fade does not cost a track its match.
     * TA3: local contract: each end is judged from its first or last sound, on its own.
     */
    @Test
    fun `quiet openings, breakdowns, silence and fades leave the ends right`() {
        assertBothEnds("6 s intro and outro", Spec(124.0, listOf(none(6.0), full(55.0), none(6.0))), within = 0.030)
        assertBothEnds("mid breakdown", Spec(96.0, listOf(full(30.0), none(20.0), full(30.0))))
        assertBothEnds("trailing silence", Spec(128.0, listOf(full(55.0)), trailingSilence = 4.0))
        assertBothEnds("fade with beat", Spec(124.0, listOf(full(60.0)), fadeSeconds = 20.0, trailingSilence = 2.0), within = 0.030)
    }

    /**
     * TA1: beats scattered by 8 ms and by 15 ms (standard deviation), and a tempo drifting 2% over the track.
     * TA2: a played, not programmed, beat is matched where it is steady enough.
     * TA3: local contract: when engaged, within 30 ms of the written beat. At 15 ms a refusal is also right.
     */
    @Test
    fun `jitter and a slow drift still give each end's beat`() {
        assertBothEnds("jitter 8 ms", Spec(124.0, listOf(full(60.0)), jitterMs = 8.0), within = 0.030)
        val song = render(Spec(96.0, listOf(full(60.0)), jitterMs = 15.0))
        val row = rowOf(song)
        head(row)?.let { assertRight("jitter 15 ms head", it, song, 0.0, song.beats.first() + 23.0, 0.030) }
        tail(row, song)?.let { assertRight("jitter 15 ms tail", it, song, song.beats.last() - 23.0, song.seconds, 0.030) }
        assertBothEnds("drift 2%", Spec(124.0, listOf(full(90.0)), drift = 0.02), within = 0.030)
    }

    /**
     * TA1: a track 20 s without a beat at both its start and its end.
     * TA2: a beatless intro or outro is left to the ordinary crossfade.
     * TA3: local contract: neither end engages.
     */
    @Test
    fun `a beatless intro and a beatless outro are refused`() {
        val song = render(Spec(124.0, listOf(none(20.0), full(40.0), none(20.0))))
        val row = rowOf(song)
        assertEquals("head", null, head(row)?.period)
        assertEquals("tail", null, tail(row, song)?.period)
    }

    /**
     * TA1: the last four beats each 12% later than the one before, with and without 3 s of silence after; and a
     *   fade-out over 20 s in which the beat has stopped.
     * TA2: a track that winds down is never beat matched out.
     * TA3: local contract: the tail does not engage; the head still does.
     */
    @Test
    fun `a slowing or beatless ending is refused`() {
        for ((what, spec) in listOf(
            "slowing" to Spec(124.0, listOf(full(60.0)), slowingBeats = 4),
            "slowing, then silence" to Spec(124.0, listOf(full(60.0)), slowingBeats = 4, trailingSilence = 3.0),
            "faded, beat gone" to Spec(124.0, listOf(full(40.0), none(20.0)), fadeSeconds = 20.0, trailingSilence = 2.0),
        )) {
            val song = render(spec)
            val row = rowOf(song)
            assertEquals("$what tail", null, tail(row, song)?.period)
            assertHead(what, row, song)
        }
    }

    /**
     * TA1: after 40 s of drums, 12, 20 and 30 s of a held pad and of silence; then 4 s of silence and a 6 s pad.
     * TA2: a track that ends on a long held note or a long gap is not beat matched out; a short one does not matter.
     * TA3: local contract: the tail is none when the last sound lies more than 8 s before the decoded end; the head
     *   is judged on its own.
     *
     * Known and not asserted: 12 s of soft noise at the tail counts as sound, and the tail still states a beat.
     */
    @Test
    fun `a tail that stopped sounding more than eight seconds before the end is refused`() {
        for (seconds in listOf(12.0, 20.0, 30.0)) {
            for ((what, spec) in listOf(
                "pad $seconds" to Spec(124.0, listOf(full(40.0), pad(seconds))),
                "silence $seconds" to Spec(124.0, listOf(full(40.0)), trailingSilence = seconds),
            )) {
                val song = render(spec)
                val row = rowOf(song)
                assertEquals("$what tail", null, tail(row, song)?.period)
                assertHead(what, row, song)
            }
        }
        for ((what, spec) in listOf(
            "4 s silence" to Spec(124.0, listOf(full(40.0)), trailingSilence = 4.0),
            "6 s pad" to Spec(124.0, listOf(full(40.0), pad(6.0))),
        )) {
            val song = render(spec)
            assertTail(what, rowOf(song), song, within = 0.030)
        }
    }

    /**
     * TA1: before 40 s of drums, 12 s of silence, and 12, 20 and 30 s of a held pad that fades in; then 4 s of silence.
     * TA2: a track that opens on a long gap or a long held note is not beat matched in; a short gap does not matter.
     * TA3: local contract: the head is none when the first sound lies more than 8 s after the decoded start. A pad's
     *   own onset counts as sound; its head is refused because no beat fits it. The tail is judged on its own.
     */
    @Test
    fun `a head that starts sounding more than eight seconds in is refused`() {
        for ((what, spec) in listOf(
            "silence 12" to Spec(124.0, listOf(full(40.0)), leadingSilence = 12.0),
            "pad 12" to Spec(124.0, listOf(pad(12.0), full(40.0))),
            "pad 20" to Spec(124.0, listOf(pad(20.0), full(40.0))),
            "pad 30" to Spec(124.0, listOf(pad(30.0), full(40.0))),
        )) {
            val song = render(spec)
            val row = rowOf(song)
            assertEquals("$what head", null, head(row)?.period)
            assertTail(what, row, song)
        }
        val song = render(Spec(124.0, listOf(full(40.0)), leadingSilence = 4.0))
        assertHead("4 s silence", rowOf(song), song)
    }

    /**
     * TA1: white noise, silence, and a tenth of a second and eight seconds of drums.
     * TA2: a track with no beat, or too short to judge, is never matched and never breaks the scan.
     * TA3: local contract: no grid engages.
     */
    @Test
    fun `noise, silence and very short audio are refused`() {
        val random = java.util.Random(5)
        val noise = FloatArray(22_050 * 60) { random.nextFloat() - 0.5f }
        val drums = render(Spec(124.0, listOf(full(8.0)))).samples
        for ((what, samples) in listOf(
            "noise" to noise,
            "silence" to FloatArray(22_050 * 60),
            "8 s" to drums,
            "0.1 s" to drums.copyOf(2_205),
            "nothing" to FloatArray(0),
        )) {
            val row = rowOf(samples, 22_050)
            assertEquals("$what head", BeatGrid.NONE, row.head)
            assertEquals("$what tail", BeatGrid.NONE, row.tail)
            assertTrue("$what blocks", row.blocks.all { it == BeatGrid.NONE })
        }
    }

    /**
     * Every instant [grid] names within 24 s of the head is a written beat, to 10 ms; for a grid that may name only
     * every other beat.
     */
    private fun assertOnBeats(what: String, grid: Grid, song: Song) {
        var instant = grid.beat
        while (instant < song.beats.first() - 0.010) instant += grid.period
        var named = 0
        while (instant <= song.beats.first() + 23.0) {
            val nearest = song.beats.minOf { abs(it - instant) }
            assertTrue("$what: $instant is ${nearest * 1000} ms from a beat", nearest <= 0.010)
            instant += grid.period
            named++
        }
        assertTrue("$what: $named beats named", named > 8)
    }

    /**
     * TA1: a kick on every beat with a snare on alternate beats: quiet (0.2 against the kick's 0.8) at 90 to 172 BPM,
     *   strong (0.8 and 1.2) at 75 to 118 BPM and at 124 to 172 BPM.
     * TA2: a backbeat is read on the beat, except that a fast track with a strong one may be matched on every other
     *   beat, never between beats.
     * TA3: local contract: the true period below 120 BPM and for a quiet snare; from 120 BPM up with a snare of equal
     *   or greater level, the true period or twice it, every named instant being a written beat. Levels between are
     *   not pinned.
     */
    @Test
    fun `a strong backbeat reads the beat, or from 120 BPM possibly every other one`() {
        for (bpm in listOf(90.0, 124.0, 150.0, 172.0)) {
            assertBothEnds("snare 0.2 at $bpm", Spec(bpm, listOf(full(50.0)), snare = 0.2))
        }
        for (bpm in listOf(75.0, 96.0, 118.0)) {
            for (level in listOf(0.8, 1.2)) assertBothEnds("snare $level at $bpm", Spec(bpm, listOf(full(50.0)), snare = level))
        }
        for (bpm in listOf(124.0, 150.0, 172.0)) {
            for (level in listOf(0.8, 1.2)) {
                val song = render(Spec(bpm, listOf(full(50.0)), snare = level))
                val row = rowOf(song)
                for ((end, grid) in listOf("head" to head(row), "tail" to tail(row, song))) {
                    val what = "snare $level at $bpm $end"
                    assertTrue("$what: not engaged", grid != null)
                    val beats = grid!!.period / (60.0 / bpm)
                    assertEquals("$what: period in beats", if (beats < 1.5) 1.0 else 2.0, beats, 0.0005 * beats)
                    if (end == "head") {
                        assertOnBeats(what, grid, song)
                    } else {
                        for (k in 0..11) {
                            val instant = grid.beat - k * grid.period
                            val nearest = song.beats.minOf { abs(it - instant) }
                            assertTrue("$what: ${nearest * 1000} ms from a beat", nearest <= 0.010)
                        }
                    }
                }
            }
        }
    }

    /**
     * TA1: off-beat hats at low levels at 75 and 90 BPM.
     * TA2: quiet hats do not make a slow track read at double its tempo.
     * TA3: local contract: the period is the kick's.
     */
    @Test
    fun `quiet off-beat hats never double the tempo`() {
        for (bpm in listOf(75.0, 90.0)) {
            for (level in listOf(0.06, 0.2)) assertBothEnds("hat $level at $bpm", Spec(bpm, listOf(full(50.0)), snare = 0.0, hat = level))
        }
    }

    /**
     * TA1: clicks at 120 and at 121.2 BPM; asserts each period to 0.05% and therefore told apart.
     * TA2: two tracks a hair apart are still stretched by the right amount.
     * TA3: local contract: the period's precision.
     */
    @Test
    fun `two tempos one percent apart are told apart`() {
        val periods = listOf(120.0, 121.2).map { bpm ->
            val grid = head(rowOf(render(Spec(bpm, listOf(Part("clicks", 50.0))))))!!
            assertEquals("$bpm", 60.0 / bpm, grid.period, 60.0 / bpm * 0.0005)
            grid.period
        }
        assertTrue("$periods", periods[0] - periods[1] > 60.0 / 121.2 * 0.008)
    }

    /**
     * TA1: from a steady track's tail grid, the beat 12 s before the last one is predicted and compared with the
     *   written beat.
     * TA2: the two beats still meet at the far side of a long fade.
     * TA3: local contract: period and phase together hold to 10 ms over 12 s.
     */
    @Test
    fun `a beat extrapolated across a twelve second fade lands within ten milliseconds`() {
        val song = render(Spec(124.0, listOf(full(60.0))))
        val grid = tail(rowOf(song), song)!!
        val target = song.beats.last { it <= song.beats.last() - 12.0 }
        assertTrue("${offGrid(grid, target) * 1000} ms", offGrid(grid, target) <= 0.010)
    }

    /**
     * TA1: a steady track's block grid, looked up at three cut times, carried 12 s past that block's end and compared
     *   with every written beat there.
     * TA2: a skip part way through a track lands on the beat that is actually playing.
     * TA3: local contract: a block's beat and period, projected past its own audio, hold to 10 ms over 12 s.
     */
    @Test
    fun `a block's grid holds for twelve seconds past its end`() {
        val song = render(Spec(124.0, listOf(full(96.0))))
        val row = rowOf(song)
        for (cut in listOf(30.0, 50.0, 70.0)) {
            val index = ((cut - row.firstBlockEndSec) / row.blockStepSec).toInt()
            val end = row.firstBlockEndSec + index * row.blockStepSec
            val block = row.blockEndingBy(cut)
            val grid = engaged(block, block.beatSec)
            assertTrue("no beat in the block ending at $end", grid != null)
            val later = song.beats.filter { it > end && it <= end + 12.0 }
            val worst = later.maxOf { offGrid(grid!!, it) }
            assertTrue("block ending at $end: ${worst * 1000} ms", later.size > 8 && worst <= 0.010)
        }
    }

    /**
     * TA1: a track whose tempo rises 5% half way; asserts each end has its own tempo, every block wholly on one side
     *   has that side's beat, and no block holding at least 4 s of each side states a beat.
     * TA2: a skip before and after the change matches the tempo actually playing.
     * TA3: local contract: blocks of 24 s every 12 s, each judged alone.
     */
    @Test
    fun `a tempo change mid-track gives each side its own beat`() {
        val song = render(Spec(124.0, listOf(full(96.0)), secondBpm = 124.0 * 1.05))
        val row = rowOf(song)
        assertEquals("block step", BLOCK_STEP_SECONDS, row.blockStepSec, 0.05)
        assertEquals("first block end, 24 s after the first sound at 0", STRETCH_SECONDS, row.firstBlockEndSec, 0.25)
        val change = song.beats.first { it > 48.0 }
        assertHead("before the change", row, song)
        assertTail("after the change", row, song)
        val blocks = blocks(row)
        var sides = 0
        for ((i, grid) in blocks.withIndex()) {
            val end = row.firstBlockEndSec + i * row.blockStepSec
            val start = end - STRETCH_SECONDS
            when {
                end <= change -> assertRight("block to $end", grid, song, start, end, 0.010).also { sides = sides or 1 }
                start >= change -> assertRight("block to $end", grid, song, start, end, 0.010).also { sides = sides or 2 }
                change - start >= 4.0 && end - change >= 4.0 -> assertTrue("block across the change ($start..$end)", grid == null)
            }
        }
        assertEquals("blocks were judged on both sides", 3, sides)
    }

    /**
     * TA1: one track fed whole, in 4096-frame slices and in 997-frame slices; then with NaN and infinite samples in
     *   it; and the input compared with a copy.
     * TA2: the stored beat does not depend on the decoder's chunking, and a damaged sample neither throws nor spoils
     *   the track.
     * TA3: local contract: slice-size independence; non-finite samples count as no onset; input is only read.
     */
    @Test
    fun `slicing, damaged samples and the input buffer`() {
        val song = render(Spec(124.0, listOf(full(50.0))))
        val row = rowOf(song)
        assertEquals(row, rowOf(song.samples, song.rate, slice = song.samples.size))
        assertEquals(row, rowOf(song.samples, song.rate, slice = 997))
        val fed = song.samples.copyOf()
        TempoAccumulator(song.rate, 1).accumulate(fed, fed.size)
        assertArrayEquals(song.samples, fed, 0f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val damaged = song.samples.copyOf()
            for (at in 100_000 until 100_050) damaged[at] = bad
            val after = rowOf(damaged, song.rate)
            assertHead("$bad", after, song)
            assertTail("$bad", after, song)
        }
    }

    /**
     * TA1: the block lookup just before the first block's end, at it, just before and at the second's, far past the
     *   last, at a negative and a NaN time, and on a grid without blocks.
     * TA2: a skip is matched on the audio that has just played, never on audio still to come.
     * TA3: local contract: the latest block ending at or before the time.
     */
    @Test
    fun `the block lookup takes the latest block ending by the time`() {
        val a = BeatGrid(0.5, 0.125)
        val b = BeatGrid(0.25, 0.0625)
        val grid = TempoGrid(BeatGrid.NONE, BeatGrid.NONE, 24.0, 12.0, listOf(a, b))
        assertEquals(BeatGrid.NONE, grid.blockEndingBy(23.999))
        assertEquals(a, grid.blockEndingBy(24.0))
        assertEquals(a, grid.blockEndingBy(35.999))
        assertEquals(b, grid.blockEndingBy(36.0))
        assertEquals(b, grid.blockEndingBy(10_000.0))
        assertEquals(b, grid.blockEndingBy(Double.POSITIVE_INFINITY))
        assertEquals(BeatGrid.NONE, grid.blockEndingBy(-1.0))
        assertEquals(BeatGrid.NONE, grid.blockEndingBy(Double.NaN))
        assertEquals(BeatGrid.NONE, TempoGrid.NONE.blockEndingBy(100.0))
    }

    /** Values a 4-byte float holds exactly, so that a round trip is equality. */
    private fun sample(blocks: Int) = TempoGrid(
        BeatGrid(0.5, 0.125), BeatGrid(0.484375, 0.25), 24.375, 12.0,
        List(blocks) { BeatGrid(if (it % 3 == 0) 0.0 else 0.5, if (it % 3 == 0) 0.0 else 0.375) },
    )

    /**
     * TA1: grids with no, one and seven blocks, NONE, and an estimated grid, encoded and decoded.
     * TA2: what a scan found is what is read back, including "tried, no beat".
     * TA3: local contract: exact for float values, to float precision otherwise.
     */
    @Test
    fun `a grid survives encoding`() {
        for (grid in listOf(sample(0), sample(1), sample(7), TempoGrid.NONE)) {
            assertEquals(grid, TempoGrid.decode(grid.encode()))
        }
        assertTrue("NONE is stored as some bytes", TempoGrid.NONE.encode().isNotEmpty())
        val found = rowOf(render(Spec(124.0, listOf(full(50.0)))))
        val read = TempoGrid.decode(found.encode())
        assertEquals(found.blocks.size, read.blocks.size)
        for ((a, b) in (listOf(found.head, found.tail) + found.blocks).zip(listOf(read.head, read.tail) + read.blocks)) {
            assertEquals(a.periodSec, b.periodSec, 1e-6)
            assertEquals(a.beatSec, b.beatSec, 1e-6)
        }
    }

    /**
     * TA1: a 124 BPM block beat encoded, decoded and counted forward to three hours.
     * TA2: the stored precision does not shift a beat audibly, however long the track.
     * TA3: local contract: 4-byte floats keep the unfolded beat within 1 ms at 10800 s.
     */
    @Test
    fun `a stored beat unfolds to within a millisecond at three hours`() {
        val exact = BeatGrid(60.0 / 124, 0.3217)
        val grid = TempoGrid(exact, exact, 24.0, 12.0, listOf(exact))
        val read = TempoGrid.decode(grid.encode()).blocks.single()
        val beats = (10_800.0 / exact.periodSec).toInt()
        assertEquals(exact.beatSec + beats * exact.periodSec, read.beatSec + beats * read.periodSec, 0.001)
    }

    /**
     * TA1: decoding an empty array, arrays of every length that is not header plus whole blocks, a truncated grid, and
     *   arrays holding NaN, an infinity, a negative value, or blocks with no step.
     * TA2: a damaged stored value reads as "no beat"; it never crashes playback or invents a beat.
     * TA3: local contract: NONE for anything that is not an encoding.
     */
    @Test
    fun `empty and malformed arrays decode to no beat`() {
        val good = sample(2).encode()
        for (length in 0..good.size + 9) {
            if (length >= HEADER_BYTES && (length - HEADER_BYTES) % 8 == 0) continue
            assertEquals("length $length", TempoGrid.NONE, TempoGrid.decode(good.copyOf(length)))
        }
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, -1f)) {
            for (slot in 0 until good.size / 4) {
                val damaged = good.copyOf()
                ByteBuffer.wrap(damaged).order(ByteOrder.LITTLE_ENDIAN).putFloat(slot * 4, bad)
                assertEquals("$bad in slot $slot", TempoGrid.NONE, TempoGrid.decode(damaged))
            }
        }
        val stepless = good.copyOf()
        ByteBuffer.wrap(stepless).order(ByteOrder.LITTLE_ENDIAN).putFloat(5 * 4, 0f)
        assertEquals("blocks with no step", TempoGrid.NONE, TempoGrid.decode(stepless))
    }

    /**
     * TA1: the encoded size of a three-hour track's 899 blocks, and of four minutes'.
     * TA2: the library database grows by a few kilobytes per track at the very most.
     * TA3: local contract: 24 bytes and 8 per block.
     */
    @Test
    fun `a three hour track stays a few kilobytes`() {
        val blocks = (3 * 3600 - 24) / 12 + 1
        assertEquals(HEADER_BYTES + 8 * blocks, sample(blocks).encode().size)
        assertTrue("${sample(blocks).encode().size}", sample(blocks).encode().size <= 7_300)
        assertEquals(176, sample(19).encode().size)
    }

    private companion object {
        const val STRETCH_SECONDS = 24.0
        const val BLOCK_STEP_SECONDS = 12.0
        const val HEADER_BYTES = 24
        const val KICK = 0
        const val SNARE = 1
        const val HAT = 2
        const val CLICK = 3
        const val SOFT = 4
        val DURATIONS = doubleArrayOf(0.18, 0.15, 0.05, 0.01, 0.3)
    }
}
