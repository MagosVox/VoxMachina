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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioTrack
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.LatchedStretchPlan
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageMix
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoStretch
import com.voxmachinaaudio.player.common.TempoSource
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The crossfade between two songs of one Heretical session: every output frame against [PassageMix]'s own arithmetic,
 * where the shown song moves, and what each refusal, edit, starved read and early end leaves in the output. See
 * [JoinRig] for the seams; the crossfade stage, its hold, the join and the session are the real ones.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class HereticalCrossfadeSessionTest {

    private companion object {
        const val RATE = 48_000
        const val FADE = 48_000 // one second
        const val CHUNK = 4_096
        const val A = 240_000
        const val B = 144_000
        const val EPS = 1e-6f
    }

    private val rigs = ArrayList<JoinRig>()

    @After
    fun tearDown() {
        rigs.forEach { it.scope.cancel() }
        ScriptedOutput.reset()
    }

    private fun track(rig: JoinRig) = rig.also { rigs += it }

    /** Two tones per song at pitches no other song has, so a frame out of place shows. */
    private fun song(n: Int, frames: Int, gain: Float = 1f) = SongSpec(frames, RATE, gain) { i ->
        (0.3 * sin(2 * PI * (110.0 * (n + 2)) * i / RATE) + 0.1 * sin(2 * PI * (977.0 + 131 * n) * i / RATE)).toFloat()
    }

    private fun rig(songs: List<SongSpec>, fade: Int = 1, lag: Int = 0, beats: PassageBeats? = null) =
        track(JoinRig(songs, lag = lag, fadeSeconds = fade, beats = beats))

    private fun samples(s: SongSpec) = FloatArray(s.frames) { s.value(it) }

    private fun join(vararg parts: FloatArray): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) { p.copyInto(out, at); at += p.size }
        return out
    }

    private fun FloatArray.scaled(g: Float) = FloatArray(size) { this[it] * g }

    private fun stereo(mono: FloatArray) = FloatArray(mono.size * 2) { if (it % 2 == 0) mono[it / 2] else -mono[it / 2] }

    /** What is heard over the fade: [PassageMix] of [out] and [into] under the law held at the louder level. */
    private fun mixed(out: FloatArray, into: FloatArray, gA: Float, gB: Float): FloatArray {
        val span = out.size
        val law = PassageLaw.of(gA, gB).withWireHeld()
        val sum = FloatArray(span * 2)
        PassageMix.mix(stereo(out), 0, stereo(into), 0, sum, 0, span, 2, 0, span, law)
        return FloatArray(span) { sum[it * 2] * law.wire }
    }

    /** [a] into [b], unmatched, over [span] frames. */
    private fun faded(a: FloatArray, b: FloatArray, span: Int = FADE, gA: Float = 1f, gB: Float = 1f): FloatArray {
        val head = FloatArray(span) { if (it < b.size) b[it] else 0f }
        return join(
            a.copyOfRange(0, a.size - span).scaled(gA),
            mixed(a.copyOfRange(a.size - span, a.size), head, gA, gB),
            if (b.size > span) b.copyOfRange(span, b.size).scaled(gB) else FloatArray(0),
        )
    }

    private fun assertPlayed(label: String, expected: FloatArray, r: JoinRig) {
        assertEquals("$label: outcome", SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertEquals("$label: frames written", expected.size, r.frames)
        assertArrayEquals("$label: samples", expected, r.left(), EPS)
    }

    // ---------------------------------------------------------------------------------------- the mix itself

    /**
     * TA1: two songs with a one-second crossfade, at equal levels, into a louder and into a quieter song: the output is
     *   the first song up to one second before its end, then PassageMix of its last second with the next song's first,
     *   times the louder level, then the next song at its own level. The hold grows by at most one chunk a turn, reaches
     *   the whole second, and every turn writes one chunk while it fills but the one that completes it, which writes a
     *   chunk less the 2944 frames that were still lacking.
     * TA2: songs blend into each other over the chosen time with no jump in loudness, nothing lost and nothing doubled.
     * TA3: local contract: one mix, the law of the other output path, stepped levels only at the mix's ends.
     * Breaks caught: wrong mix weights or law, a fade of the wrong length or place, the level applied early, late or
     *   ramped, B's frames within the committing read left at the louder level, a turn that writes nothing while filling.
     */
    @Test
    fun `the crossfade is the passage mix sample for sample at every pair of levels`() {
        for ((gA, gB) in listOf(1f to 1f, 0.25f to 1f, 1f to 0.5f)) {
            val a = song(0, A, gA)
            val b = song(1, B, gB)
            val r = rig(listOf(a, b))
            var held = 0
            var most = 0
            // What the completing turn keeps back of its chunk: the hold's length past a whole number of chunks.
            val kept = FADE % CHUNK
            var completions = 0
            var written = 0
            r.beforeRead = { read ->
                val now = r.crossfade.heldFrames
                val turn = r.frames - written
                written = r.frames
                if (r.crossfade.state == PassageState.HOLD) {
                    assertTrue("the hold grew by ${now - held} in one turn", now - held <= CHUNK)
                    if (now == FADE && held < FADE) {
                        completions++
                        assertEquals("the completing turn", CHUNK - 2944, turn)
                    }
                    assertEquals("one chunk a turn", minOf(read * CHUNK - completions * kept, A - FADE), r.frames)
                }
                held = now
                most = maxOf(most, now)
            }
            r.session.start()
            assertEquals("levels $gA to $gB: the whole second was held", FADE, most)
            assertEquals("levels $gA to $gB: one short turn", 1, completions)
            val expected = faded(samples(a), samples(b), gA = gA, gB = gB)
            // The session's very first chunk ramps from unity to the first song's level.
            val dry = samples(a)
            for (i in 0 until CHUNK) expected[i] = dry[i] * (1f + (gA - 1f) * (i * (1f / CHUNK)))
            assertPlayed("levels $gA to $gB", expected, r)
            assertEquals(listOf(1L), r.queue.handOvers)
            assertEquals(listOf(listOf(1), listOf(1)), listOf(r.closesOf(0), r.closesOf(1)))
        }
    }

    /**
     * TA1: with the head 6000 frames behind the writing, the queue, position, length and diagnostics stay the first
     *   song's until the head reaches the mix's first frame, and are the next song's from there, counted from zero.
     *   While the tail is held the position is the head, not what was read. The session says a crossfade is heard exactly
     *   while the head is inside the mix, and says so twice: once on, once off.
     * TA2: the screen turns to the next song when it starts to be heard; the seek bar never runs ahead; a restart or
     *   resume during the hold comes back where the listener was.
     * TA3: local contract: the boundary is the mix's first frame.
     * Breaks caught: a boundary stamped at the outgoing song's end or at the commit, position counted from frames read,
     *   a confession that is early, late or never withdrawn.
     */
    @Test
    fun `the shown song turns at the first mixed frame and the blend is named while heard`() {
        val boundary = (A - FADE).toLong()
        val r = rig(listOf(song(0, A), song(1, B)), lag = 6_000)
        var told = 0
        r.session.onCrossfadeAudible = { told++ }
        var inMix = 0
        var holding = 0
        r.beforeRead = {
            val head = maxOf(0, r.frames - r.lag).toLong()
            val heardB = head >= boundary
            assertEquals("position at head $head", if (heardB) head - boundary else head, r.session.playbackHeadPositionFrames())
            assertEquals("length at head $head", if (heardB) B * 1000L / RATE else A * 1000L / RATE, r.session.probedDurationMs)
            assertEquals("diagnostics at head $head", if (heardB) "song 1" else "song 0", r.session.currentDiagSnapshot().sourceFormatLabel)
            assertEquals("queue at head $head", if (heardB) 1L else 0L, r.qm.currentEntryId())
            assertEquals("hand-over open at head $head", r.frames > boundary && !heardB, r.join.handOverOpen)
            val audible = head >= boundary && head < boundary + FADE
            assertEquals("crossfade named at head $head", audible, r.session.crossfadeAudible)
            if (audible) inMix++
            if (r.crossfade.heldFrames > 0 && !heardB) holding++
        }
        r.session.start()
        assertTrue("judged inside the mix and during the hold", inMix > 0 && holding > 0)
        assertEquals(2, told)
        assertEquals(false, r.session.crossfadeAudible)
    }

    /**
     * TA1: the session is paused inside the mix and resumed: the blend's name is withdrawn at the pause and given again
     *   after it; the output is unchanged. A second session is stopped inside the mix: the name is withdrawn.
     * TA2: the readout never says a crossfade is sounding over silence.
     * TA3: queue charter: the published transition state follows the audible span.
     * Breaks caught: a confession left standing over a pause or a stop.
     */
    @Test
    fun `pause and stop withdraw the named blend`() {
        val a = song(0, A)
        val b = song(1, B)
        val paused = rig(listOf(a, b))
        val heard = ArrayList<Boolean>()
        var didPause = false
        paused.session.onCrossfadeAudible = {
            heard += paused.session.crossfadeAudible
            if (!paused.session.crossfadeAudible && heard.size == 2) paused.session.resume()
        }
        paused.beforeRead = { if (!didPause && paused.session.crossfadeAudible) { didPause = true; paused.session.pause() } }
        paused.session.start()
        assertEquals(listOf(true, false, true, false), heard)
        assertPlayed("paused inside the mix", faded(samples(a), samples(b)), paused)

        val stopped = rig(listOf(a, b))
        stopped.beforeRead = { if (stopped.session.crossfadeAudible) stopped.session.stop() }
        stopped.session.start()
        assertEquals(false, stopped.session.crossfadeAudible)
        assertTrue("stopped inside the mix", stopped.frames > A - FADE && stopped.frames < A)
    }

    /**
     * TA1: both songs carry a beat: 0.5 s with a beat at 0.1 s against 0.52 s with a beat at 0.2 s. The output is the
     *   first song up to h frames before its end, then PassageMix of those h frames, stretched by TempoStretch under the
     *   shared plan, with the next song's first frames over the span, then the next song untouched.
     * TA2: two songs with a beat cross with their beats together, the outgoing one eased to the incoming tempo.
     * TA3: local contract: the match, the limit and the stretch of the other output path; the incoming song is never
     *   stretched.
     * Breaks caught: beats ignored or swapped, a hold of the transition length under a plan, a plan dropped at the arm,
     *   the incoming song stretched or shifted.
     */
    @Test
    fun `songs with beats are matched and the outgoing tail alone is stretched`() {
        val beats = PassageBeats(BeatGrid(0.5, 0.1), BeatGrid(0.52, 0.2))
        val a = song(0, A)
        val b = song(1, B)
        val h = PassageStretchPlan.heldFrames(
            beats, RATE, 0, todayFrames = FADE.toLong(), maxHeldFrames = 2L * FADE, minFrames = CHUNK.toLong(),
        ).toInt()
        assertTrue("fixture: a plan exists, h=$h", h > 0)
        val plan = LatchedStretchPlan().apply { latch(h.toLong(), beats, RATE, 0) }
        val span = plan.spanFrames
        assertTrue("fixture: the stretch changes the length", span != h)
        val tail = stereo(samples(a).copyOfRange(A - h, A))
        val stretched = FloatArray(span)
        TempoStretch(2, RATE).apply {
            begin(TempoSource { from, frames, into -> tail.copyInto(into, 0, from * 2, (from + frames) * 2) }, h, span, plan.beatFrame, plan.beatPeriodFrames)
            val block = FloatArray(CHUNK * 2)
            var at = 0
            while (at < span) {
                val n = minOf(CHUNK, span - at)
                render(block, n)
                for (i in 0 until n) stretched[at + i] = block[i * 2]
                at += n
            }
        }
        val expected = join(
            samples(a).copyOfRange(0, A - h),
            mixed(stretched, samples(b).copyOfRange(0, span), 1f, 1f),
            samples(b).copyOfRange(span, B),
        )
        val r = rig(listOf(a, b), beats = beats)
        r.session.start()
        assertPlayed("matched", expected, r)
    }

    // ---------------------------------------------------------------------------------------- nothing set, nothing changed

    /**
     * TA1: two songs with beats, the incoming one faster, so the best hold is longer than the one-second mix. Into a
     *   long outgoing song the hold is that plan, over a second; into a two-second one it stops at half the song.
     * TA2: a matched crossfade may start a little earlier to land on the beat, but never eats past half of a short song.
     * TA3: local contract: a matched hold is bounded by half the outgoing song, not by the transition length.
     * Breaks caught: the hold cut at the mix length, or let past half the song.
     * NOT exercised: the bound of half the unread rest, which binds only when a song is engaged late.
     */
    @Test
    fun `a matched hold may outlast the mix but never half the outgoing song`() {
        val beats = PassageBeats(BeatGrid(0.52, 0.416), BeatGrid(0.5, 0.1))
        for (outgoing in listOf(A, 2 * FADE)) {
            val r = rig(listOf(song(0, outgoing), song(1, B)), beats = beats)
            var peak = 0
            r.beforeRead = { peak = maxOf(peak, r.crossfade.heldFrames) }
            r.session.start()
            val h = PassageStretchPlan.heldFrames(
                beats, RATE, 0, todayFrames = FADE.toLong(), maxHeldFrames = outgoing / 2L, minFrames = CHUNK.toLong(),
            ).toInt()
            assertTrue("fixture: a plan exists for $outgoing, h=$h", h > 0)
            if (outgoing == A) assertTrue("fixture: the plan is longer than the mix, h=$h", h > FADE)
            assertTrue("held $peak of $outgoing", peak <= outgoing / 2)
            assertEquals("held for $outgoing", h, peak)
        }
    }

    /**
     * TA1: when the commit closes the outgoing song's decoder, the hand-over already reads as open; when a queue edit
     *   turns the staged song away, it reads as closed.
     * TA2: a tap on the list in the instant one song gives way to the next acts on the song that is heard.
     * TA3: local contract: the flag is up from before the admission reads the published next entry.
     * Breaks caught: the flag raised only after the old source is closed; a flag left up by a refusal.
     */
    @Test
    fun `the hand-over is open from before the commit closes the old song and closed after a refusal`() {
        val a = song(0, A)
        val r = rig(listOf(a, song(1, B)), lag = 6_000)
        var open: Boolean? = null
        a.onClose = { if (open == null) open = r.join.handOverOpen }
        r.session.start()
        assertEquals("open at the old song's close", true, open)
        assertEquals(false, r.join.handOverOpen)

        val c = rig(listOf(song(0, A), song(1, B)))
        var removed = false
        c.beforeRead = {
            if (!removed && c.crossfade.state == PassageState.HOLD) {
                removed = true
                c.qm.removeTrack(1)
            }
        }
        c.session.start()
        assertTrue("fixture: removed while held", removed)
        assertEquals(false, c.join.handOverOpen)
    }

    /**
     * TA1: the crossfade length is set only when 47488 frames of the outgoing song are left unread. The next beat
     *   position, 24672 frames, lies past half of that and within the outgoing tempo's allowance of it: the hold taken
     *   is the unmatched half, 23744, and the beat plan is not.
     * TA2: a matched fade taken up late still fits what can be read ahead before the song ends.
     * TA3: local contract: a matched hold is bounded by half of the unread rest.
     * Breaks caught: a matched hold bounded by half the whole song alone.
     */
    @Test
    fun `a matched hold taken up late never exceeds half the unread rest`() {
        val beats = PassageBeats(BeatGrid(0.52, 0.41), BeatGrid(0.5, 0.1))
        val r = rig(listOf(song(0, A), song(1, B)), fade = 0, beats = beats)
        r.storeSeconds = 1
        var peak = 0
        r.beforeRead = {
            if (r.frames >= 46 * CHUNK) r.fadeSeconds = 1
            peak = maxOf(peak, r.crossfade.heldFrames)
        }
        r.session.start()
        val rest = A - 47 * CHUNK
        val unbounded = PassageStretchPlan.heldFrames(
            beats, RATE, 0, todayFrames = rest / 2L, maxHeldFrames = A / 2L, minFrames = CHUNK.toLong(),
        )
        assertTrue("fixture: the song's half would take the plan, h=$unbounded", unbounded > rest / 2)
        assertEquals(rest / 2, peak)
    }

    /**
     * TA1: with no length set, three songs through the real stage come out back to back, bit for bit, and nothing is ever
     *   held.
     * TA2: with crossfade off, the gapless join is exactly what it was.
     * TA3: local contract: a zero length leaves the path untouched.
     * Breaks caught: a stage that buffers, delays or scales with the crossfade off.
     */
    @Test
    fun `with no length the joined output is bit for bit the songs`() {
        val songs = listOf(song(0, 40_000), song(1, 40_000), song(2, 40_000))
        val r = rig(songs, fade = 0)
        r.beforeRead = { assertEquals(0, r.crossfade.heldFrames) }
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals(join(*songs.map(::samples).toTypedArray()), r.left(), 0f)
    }

    /**
     * TA1: DSD at 64 and 128 times the base rate is blended; DSD at 256 and DST are joined bare, whichever of the two
     *   songs carries it.
     * TA2: the heaviest DSD albums play on gaplessly instead of dropping out under a crossfade.
     * TA3: local contract: the two refusals, and no other.
     * Breaks caught: the threshold moved, DST blended, only one of the two songs looked at.
     */
    @Test
    fun `DST and DSD above 128 are joined without a blend`() {
        data class Cell(val name: String, val hz: Long, val decoder: String, val blends: Boolean, val dst: Boolean = false)
        val cells = listOf(
            Cell("DSD64", 2_822_400L, "DSD decimator", true),
            Cell("DSD128", 5_644_800L, "DSD decimator", true),
            Cell("DSD256", 11_289_600L, "DSD decimator", false),
            Cell("DST", 2_822_400L, "DST → DSD (DFF)", false, dst = true),
            // The refusal reads the record, not the display label.
            Cell("labelled DST only", 2_822_400L, "DST → DSD (DFF)", true),
        )
        for (cell in cells) for (marked in 0..1) {
            val songs = listOf(song(0, A), song(1, B))
            songs[marked].dsd = cell.hz to cell.decoder
            songs[marked].dst = cell.dst
            val r = rig(songs)
            r.session.start()
            val bare = join(samples(songs[0]), samples(songs[1]))
            val expected = if (cell.blends) faded(samples(songs[0]), samples(songs[1])) else bare
            assertPlayed("${cell.name} on song $marked", expected, r)
        }
    }

    // ---------------------------------------------------------------------------------------- slow and starved chains

    /**
     * TA1: with a track that never holds enough, every turn writes one chunk, nothing is ever held, and the two songs are
     *   joined as they are.
     * TA2: a phone that cannot read ahead plays on without a fade, never with a dropout or a stall.
     * TA3: local contract: a second read is made only over a track that still holds enough.
     * Breaks caught: a read kept over a low track, or the hold's target raised before the frames exist (a turn that
     *   writes nothing).
     */
    @Test
    fun `a track that never holds enough takes no fade and writes a chunk on every turn`() {
        val a = song(0, A)
        val b = song(1, B)
        val r = rig(listOf(a, b))
        r.room = { false }
        r.beforeRead = { read ->
            if (r.crossfade.state == PassageState.HOLD) {
                assertEquals("one chunk a turn", minOf(read * CHUNK, A), r.frames)
                assertEquals("nothing is read ahead", 0, r.crossfade.heldFrames)
            }
        }
        r.session.start()
        assertPlayed("low track", join(samples(a), samples(b)), r)
    }

    // ---------------------------------------------------------------------------------------- what the session answers

    /**
     * TA1: the output has a capacity of 9000 frames: with the head 6000 frames behind what was written the session's own
     *   answer is yes, with 5999 it is no, and it is yes again after a pause and resume.
     * TA2: a fade is read ahead only over a track that is two thirds full, also after a pause.
     * TA3: local contract: what is held is the frames written less the head, against the track's own capacity.
     * Breaks caught: another fraction, the format's size taken over the track's, a count that a pause disturbs.
     */
    @Test
    fun `the session answers from the frames queued in the track, also after a pause`() {
        for ((lag, expected) in listOf(6_000 to true, 5_999 to false)) {
            val r = rig(listOf(song(0, A), song(1, B)), lag = lag)
            ScriptedOutput.bufferFrames = 9_000
            r.room = null
            var paused = false
            var asked = 0
            // The head stands exactly [lag] behind: the rig's own creeps on while nothing is written.
            ScriptedOutput.head = { maxOf(0, r.frames - lag).toLong() }
            r.beforeRead = { read ->
                if (r.frames >= A / 2) ScriptedOutput.head = { r.frames.toLong() }
                if (read >= 3 && r.frames < A / 2) {
                    assertEquals("lag $lag at read $read, paused=$paused", expected, r.crossfade.trackHoldsEnough())
                    asked++
                    if (read == 6 && !paused) {
                        paused = true
                        r.session.pause()
                        thread { Thread.sleep(100); r.session.resume() }
                    }
                }
            }
            r.session.start()
            assertTrue("fixture: asked after the pause, $asked", paused && asked > 6)
        }
    }

    /**
     * TA1: a dead output object is recreated mid song: the new track counts from zero, so the session answers no while it
     *   holds 4096 frames of 9000, and yes once it holds 6000.
     * TA2: after the output is rebuilt the fade does not read ahead over an empty track.
     * TA3: local contract: the count starts again with the track.
     * Breaks caught: the frames written before the loss still counted as queued.
     */
    @Test
    fun `the session answers from the new track after a dead object recovery`() {
        val r = rig(listOf(song(0, A), song(1, B)), lag = 6_000)
        ScriptedOutput.bufferFrames = 9_000
        r.room = null
        var lostAt = -1
        val answers = ArrayList<Boolean>()
        ScriptedOutput.head = { maxOf(0, r.frames - 6_000).toLong() }
        r.beforeRead = { read ->
            if (read == 6) {
                lostAt = r.frames
                ScriptedOutput.writeError = AudioTrack.ERROR_DEAD_OBJECT
                ScriptedOutput.head = { maxOf(0, r.frames - lostAt - 6_000).toLong() }
            } else if (lostAt >= 0 && answers.size < 3) {
                answers += r.crossfade.trackHoldsEnough()
                if (answers.size == 3) ScriptedOutput.head = { (r.frames - lostAt).toLong() }
            }
        }
        r.session.start()
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertEquals("fixture: the write failed once", 0, ScriptedOutput.writeError)
        assertEquals(listOf(false, true, true), answers)
    }

    /**
     * TA1: the outgoing decoder gives nothing for five reads while the hold fills, and again while it is full; the
     *   incoming one gives nothing for five reads inside the mix. Each time the output is the same as with no stall.
     * TA2: a decoder or network hiccup near the end of a song costs no part of either song and does not end playback.
     * TA3: local contract: a read of nothing that is not the end is tried again; held frames are given out, never lost.
     * Breaks caught: a stall read as the end, held frames dropped, a mix that skips on or ends early.
     */
    @Test
    fun `a brief stall while filling, full or mixing changes nothing heard`() {
        val a = song(0, A)
        val b = song(1, B)
        val stalls = listOf<Pair<String, (JoinRig) -> Boolean>>(
            "filling" to { r -> r.crossfade.state == PassageState.HOLD && r.crossfade.heldFrames in 8_000..24_000 },
            "full" to { r -> r.crossfade.state == PassageState.HOLD && r.crossfade.heldFrames == FADE && r.frames > 120_000 },
            "mixing" to { r -> r.crossfade.state == PassageState.MIX && r.frames > A - FADE + 3 * CHUNK },
        )
        for ((label, due) in stalls) {
            val r = rig(listOf(a, b))
            var left = 5
            var armed = false
            r.beforeRead = {
                if (!armed && due(r)) {
                    armed = true
                    val song = if (label == "mixing") 1 else 0
                    r.decoders[song]!!.last().stalled = { left-- > 0 }
                }
            }
            r.session.start()
            assertTrue("$label: the stall happened", armed && left <= 0)
            assertPlayed(label, faded(samples(a), samples(b)), r)
        }
    }

    /**
     * TA1: the incoming decoder gives nothing for good inside the mix: after the wait, the rest of the held tail is mixed
     *   with silence and written, and the session ends as finished.
     * TA2: if the next song dies mid-blend, the ending of this one is still heard whole and playback does not hang.
     * TA3: local contract: a failure ends in the held frames played, never in a stop that loses them or a loop.
     * Breaks caught: the tail discarded at the wait's end, or a wait that never ends.
     */
    @Test(timeout = 25_000)
    fun `a next song that starves inside the mix leaves the tail to play out`() {
        val a = song(0, A)
        val b = song(1, B)
        val r = rig(listOf(a, b))
        var given = -1
        r.beforeRead = {
            if (given < 0 && r.crossfade.state == PassageState.MIX && r.frames > A - FADE + 3 * CHUNK) {
                given = r.frames - (A - FADE)
                r.decoders[1]!!.last().stalled = { true }
            }
        }
        r.session.start()
        assertTrue("the stall fell inside the mix", given in 1 until FADE)
        assertPlayed("starved", faded(samples(a), samples(b).copyOfRange(0, given)), r)
    }

    /**
     * TA1: the next song declares two seconds and ends after 20,000 frames: the rest of the mix is the held tail against
     *   silence, and every frame of the first song's tail is written.
     * TA2: a short or cut-off next file never takes the end of this song with it.
     * TA3: local contract: no content is cut that the other output path does not cut.
     * Breaks caught: the hold dropped when the incoming song ends inside the mix.
     */
    @Test
    fun `a next song that ends inside the mix leaves the tail to play out`() {
        val a = song(0, A)
        val b = song(1, 20_000).apply { declaredFrames = 96_000 }
        val r = rig(listOf(a, b))
        r.session.start()
        assertPlayed("short next", faded(samples(a), samples(b)), r)
    }

    /**
     * TA1: the second song ends inside the first mix and a third is committed into it: the mix runs on to its end with
     *   the third song's frames following the second's, and the level after it is the third song's.
     * TA2: a very short song between two others never leaves three songs stacked or one at another's loudness.
     * TA3: local contract: never more than the tail and one incoming stream; the step at the end takes the latest level.
     * Breaks caught: a second arm inside a mix, the level taken from the second song or applied mid-mix.
     */
    @Test
    fun `a third song committed inside a mix joins the same mix and sets the level after it`() {
        val a = song(0, A)
        val b = song(1, 20_000).apply { declaredFrames = 96_000 }
        val c = song(2, 96_000, gain = 0.5f)
        val r = rig(listOf(a, b, c))
        r.session.start()
        val incoming = join(samples(b), samples(c))
        val expected = join(
            samples(a).copyOfRange(0, A - FADE),
            mixed(samples(a).copyOfRange(A - FADE, A), incoming.copyOfRange(0, FADE), 1f, 1f),
            incoming.copyOfRange(FADE, incoming.size).scaled(0.5f),
        )
        assertPlayed("third song", expected, r)
        assertEquals(listOf(1L, 2L), r.queue.handOvers)
    }

    /**
     * TA1: the listener's level is changed inside the mix, up and down: the mix is unchanged, the first frame after it
     *   stands at the level the mix was armed with, and the new level is reached by a ramp over that one chunk.
     * TA2: moving a level setting during a crossfade neither makes the blend jump nor clicks at its end.
     * TA3: local contract: a change during a mix is kept for its end and then taken as any other change is.
     * Breaks caught: the change applied inside the mix, stepped at the mix's end, lost, or overwritten by the song's own
     *   level.
     */
    @Test
    fun `a level changed inside the mix waits for its end`() {
        for (level in listOf(1.5f, 0.5f)) {
            val a = song(0, A)
            val b = song(1, B)
            val r = rig(listOf(a, b))
            var changed = false
            r.beforeRead = {
                if (!changed && r.crossfade.state == PassageState.MIX) { changed = true; r.session.updateGain(GainState(level)) }
            }
            r.session.start()
            assertTrue(changed)
            val expected = faded(samples(a), samples(b))
            for (i in A until expected.size) {
                val at = i - A
                expected[i] *= if (at < CHUNK) 1f + (level - 1f) * (at * (1f / CHUNK)) else level
            }
            assertPlayed("level changed to $level", expected, r)
        }
    }

    // ---------------------------------------------------------------------------------------- the filling rule

    /**
     * The stage alone over a chain whose n-th read takes [cost] milliseconds, writing into a 160 ms track that plays in
     * real time: a write waits only until it fits, and the stage is told whether two thirds are still queued at the
     * moment it asks. A track that empties is counted.
     */
    private class Timed(private val cost: (Int) -> Double, private val bound: Boolean = true) {
        private var now = 0L
        var reads = 0
        var dry = 0
        /** Run inside the chain read of that number, counted from 1. */
        var onRead: (Int) -> Unit = {}
        /** The answer is no whatever the track holds. */
        var low = false
        private val track = 160_000_000L
        private var level = 0L
        private var drainedAt = 0L
        private var written = false
        private val chain = object : PcmFloatSource {
            override val sampleRateHz = RATE
            override val channelCount = 2
            override val sourceBitDepth = 16
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
                val ms = cost(reads)
                reads++
                now += (ms * 1_000_000).toLong()
                onRead(reads)
                target.fill(reads * 0.001f, 0, requestedFrames * 2)
                return requestedFrames
            }
            override fun close() {}
        }
        val fade = HereticalCrossfadeSource(chain).also { stage ->
            if (bound) stage.supplyRoom { drain(); !low && level * 3 >= track * 2 }
        }
        val out = FloatArray(CHUNK * 2)

        fun engage() = assertTrue("fixture: engaged", fade.engage(HereticalFadeStore.of(FADE.toLong(), null, RATE, 0), FADE.toLong()))

        private fun drain() {
            level -= now - drainedAt
            drainedAt = now
            if (level < 0) {
                if (written) dry++
                level = 0
            }
        }

        /** One turn of the session: a read of the stage, then the write of what it gave. Returns the chain reads made. */
        fun turn(): Int {
            val before = reads
            val frames = fade.readInterleaved(out, CHUNK)
            drain()
            val length = frames * 1_000_000_000L / RATE
            if (level + length > track) {
                now += level + length - track
                drain()
            }
            level += length
            written = true
            now += 200_000L
            drain()
            return reads - before
        }

        /** Turns with nothing engaged until the track is full. */
        fun prime() = repeat(6) { turn() }
    }

    private fun fill(t: Timed, turns: Int = 200): List<Int> {
        t.prime()
        t.engage()
        return List(turns) { t.turn() }
    }

    /**
     * TA1: every read takes 43 ms at 48 kHz, over half a chunk: the hold reaches the whole length and the modelled track
     *   never runs dry.
     * TA2: a phone busy with a heavy chain still gets its fade, without a dropout.
     * TA3: local contract: a second read is made whenever the track still holds two thirds after the first.
     * Breaks caught: the read's own time still deciding, a hold that never grows, reads that outrun the track.
     */
    @Test
    fun `reads of 43 ms fill the fade and never drain the track`() {
        val t = Timed({ 43.0 })
        fill(t)
        assertEquals("filled", FADE, t.fade.heldFrames)
        assertEquals("dry", 0, t.dry)
    }

    /**
     * TA1: one read in three, four, five or seven takes 100 ms among reads of 20 ms: the fade fills and a 160 ms track
     *   never runs dry, also where the dear read follows a kept one.
     * TA2: one hard moment of the music does not cost a dropout.
     * TA3: local contract: two thirds queued after the first read covers a second of 100 ms.
     * Breaks caught: a second read allowed over a lower track.
     */
    @Test
    fun `a read of 100 ms after a kept one never drains the track`() {
        var afterKept = 0
        for (period in listOf(3, 4, 5, 7)) {
            val cost = { n: Int -> if (n % period == period - 1) 100.0 else 20.0 }
            val t = Timed(cost)
            t.prime()
            t.engage()
            repeat(200) {
                val first = t.reads
                if (t.turn() == 2 && cost(first + 1) > 50.0) afterKept++
            }
            assertEquals("filled, period $period", FADE, t.fade.heldFrames)
            assertEquals("dry, period $period", 0, t.dry)
        }
        assertTrue("fixture: a dear read followed a kept one, $afterKept", afterKept > 0)
    }

    /**
     * TA1: told the track holds less than two thirds, every turn reads once and nothing is held, however cheap the reads.
     * TA2: a track that has run low is filled back first.
     * TA3: local contract: no second read over a low track.
     * Breaks caught: the answer ignored.
     */
    @Test
    fun `a track below two thirds gets no second read`() {
        val t = Timed({ 5.0 }).apply { low = true }
        assertEquals(List(40) { 1 }, fill(t, 40))
        assertEquals(0, t.fade.heldFrames)
    }

    /**
     * TA1: a stage no session has bound reads once on every turn of a hold.
     * TA2: nothing is read ahead where what is queued is not known.
     * TA3: local contract: the default answer is no.
     * Breaks caught: a default that allows the second read.
     */
    @Test
    fun `a stage with no session never adds a read`() {
        val t = Timed({ 5.0 }, bound = false)
        assertEquals(List(40) { 1 }, fill(t, 40))
        assertEquals(0, t.fade.heldFrames)
    }

    /**
     * TA1: a stage engaged before any read of its session, over an empty track, reads once on its first turn.
     * TA2: a session's first moments are never read ahead over an empty track.
     * TA3: local contract: an empty track is below two thirds.
     * Breaks caught: the first turn taken for a full one.
     */
    @Test
    fun `the first turn of a session makes no second read`() {
        val t = Timed({ 5.0 })
        t.engage()
        assertEquals(1, t.turn())
        assertEquals(0, t.fade.heldFrames)
    }

    /**
     * TA1: the next song begins in the first read of a turn with nothing held: its frames are passed on as they are and
     *   the chain is read once. With a chunk held, in the first read or in the second of a turn, the turn passes the mix
     *   of the held frames with that read's.
     * TA2: a song that ends just as its fade is taken up loses nothing, and blends with whatever was held.
     * TA3: local contract: a frame read from the chain is given out, held or mixed, never overwritten.
     * Breaks caught: a read after the commit into the same buffer; a second read's frames held after the arm.
     */
    @Test
    fun `a commit in either read of a turn loses no frame`() {
        val empty = Timed({ 5.0 })
        empty.prime()
        empty.engage()
        val first = empty.reads + 1
        empty.onRead = { if (it == first) empty.fade.arm(1f, 1f) }
        assertEquals(1, empty.turn())
        assertArrayEquals(FloatArray(CHUNK * 2) { first * 0.001f }, empty.out, 0f)

        for (inSecond in listOf(false, true)) {
            val t = Timed({ 5.0 })
            t.prime()
            t.engage()
            assertEquals("fixture: a first turn over a full track keeps a read", 2, t.turn())
            assertEquals(CHUNK, t.fade.heldFrames)
            // What is held is the chunk read last; the second read of the next turn follows a kept first one.
            val held = t.reads
            val at = held + if (inSecond) 2 else 1
            t.onRead = { if (it == at) t.fade.arm(1f, 1f) }
            t.turn()
            assertEquals("the commit's read is the turn's last", at, t.reads)
            val span = if (inSecond) 2 * CHUNK else CHUNK
            val expected = mixed(FloatArray(span) { held * 0.001f }, FloatArray(span) { at * 0.001f }, 1f, 1f)
            val label = "in the ${if (inSecond) "second" else "first"} read"
            assertArrayEquals(label, expected.copyOf(CHUNK), FloatArray(CHUNK) { t.out[it * 2] }, EPS)
        }
    }

    /**
     * TA1: a hold length of four chunks and 40 frames, the track told to hold two thirds on alternate turns, then not at
     *   all for 40 turns with 40 frames still lacking, then throughout: every chain read asks for a whole chunk, no chunk
     *   passed on is short of one by more than that remainder, the length is reached, and what comes out is what was read.
     * TA2: a track that stays somewhat low costs no run of tiny reads just before the fade is ready.
     * TA3: local contract: a small remainder never shrinks a read. The chain numbers its frames.
     * Breaks caught: the read cut to what the hold lacks; a frame lost or repeated.
     */
    @Test
    fun `a small remainder never shrinks the chain reads`() {
        val length = 4 * CHUNK + 40
        val asked = ArrayList<Int>()
        var given = 0
        val chain = object : PcmFloatSource {
            override val sampleRateHz = RATE
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
                asked += requestedFrames
                for (i in 0 until requestedFrames) { target[i * 2] = given.toFloat(); target[i * 2 + 1] = -given.toFloat(); given++ }
                return requestedFrames
            }
            override fun close() {}
        }
        var enough = true
        val fade = HereticalCrossfadeSource(chain)
        fade.supplyRoom { enough }
        assertTrue("fixture: engaged", fade.engage(HereticalFadeStore.of(length.toLong(), null, RATE, 0), length.toLong()))
        val out = FloatArray(CHUNK * 2)
        val heard = ArrayList<Float>()
        val passed = ArrayList<Int>()
        fun turn(answer: Boolean) {
            enough = answer
            val n = fade.readInterleaved(out, CHUNK)
            passed += n
            for (i in 0 until n) heard += out[i * 2]
        }

        repeat(8) { turn(it % 2 == 0) }
        assertEquals("fixture: only the remainder is lacking", 4 * CHUNK, fade.heldFrames)
        repeat(40) { turn(false) }
        repeat(4) { turn(true) }
        assertEquals("the length is reached", length, fade.heldFrames)

        assertEquals("every read a whole chunk", List(asked.size) { CHUNK }, asked)
        val short = passed.filter { it < CHUNK - 40 }
        assertTrue("short chunks $short", short.isEmpty())
        fade.release()
        while (fade.heldFrames > 0) turn(true)
        assertEquals("none lost or repeated", List(given) { it.toFloat() }, heard)
    }

    // ---------------------------------------------------------------------------------------- edits

    /** Run [edit] once, at the first read where [due] holds, with the tail held and nothing mixed. */
    private fun editWhileHeld(r: JoinRig, due: (JoinRig) -> Boolean, edit: JoinRig.() -> Unit) {
        var done = false
        r.beforeRead = {
            if (!done && r.crossfade.state == PassageState.HOLD && due(r)) { done = true; r.edit() }
            // The later join is not under test.
            if (done && r.queue.handOvers.isNotEmpty()) r.fadeSeconds = 0
        }
        r.session.start()
        assertTrue("the edit was made while the tail was held", done)
    }

    private val whileFilling: (JoinRig) -> Boolean = { it.crossfade.heldFrames in 8_000..24_000 }
    private val whileFull: (JoinRig) -> Boolean = { it.crossfade.heldFrames == FADE && it.frames > 120_000 }

    /**
     * TA1: the next song is removed while the hold fills, and again while it is full, with nothing to replace it: the
     *   first song plays whole and unmixed, every held frame once, and the session ends as finished.
     * TA2: removing the upcoming song in the last seconds never cuts the end of the one playing.
     * TA3: local contract: a forfeited hold is released unmixed.
     * Breaks caught: held frames dropped or repeated at a release; the end of the queue with a full hold losing it.
     */
    @Test
    fun `removing the next song while the tail is held plays every held frame`() {
        for ((label, due) in listOf("filling" to whileFilling, "full" to whileFull)) {
            val a = song(0, A)
            val r = rig(listOf(a, song(1, B)))
            editWhileHeld(r, due) { qm.removeTrack(1) }
            assertPlayed("removed while $label", samples(a), r)
            assertEquals(emptyList<Long>(), r.queue.handOvers)
        }
    }

    /**
     * TA1: another song is moved to be next while the hold fills: the first song fades into that one over the whole
     *   second, and the displaced song follows.
     * TA2: a late reorder still gives a crossfade, into the song now next.
     * TA3: local contract: a changed next entry releases the hold; a new pair may engage in the time left.
     * Breaks caught: the mix made with the displaced song, frames lost at the change, no new engagement.
     */
    @Test
    fun `a reorder while the hold fills fades into the new next song`() {
        val a = song(0, A)
        val b = song(1, B)
        val c = song(2, B)
        val r = rig(listOf(a, b, c))
        editWhileHeld(r, whileFilling) { qm.moveDisplayEntry(2, 1) }
        assertPlayed("reordered", join(faded(samples(a), samples(c)), samples(b)), r)
        assertEquals(listOf(2L, 1L), r.queue.handOvers)
    }

    /**
     * TA1: the song after the next one is removed once the next one is heard and the mix is still sounding: the mix
     *   completes as it would have.
     * TA2: editing the queue during a crossfade is silent.
     * TA3: local contract: the mix always completes.
     * Breaks caught: a release or restart driven by the published next while in the mix.
     */
    @Test
    fun `a queue edit inside the mix changes nothing heard`() {
        val a = song(0, A)
        val b = song(1, B)
        val r = rig(listOf(a, b, song(2, B)))
        var edited = false
        r.beforeRead = {
            if (!edited && r.crossfade.state == PassageState.MIX && r.qm.currentEntryId() == 1L) {
                edited = true
                r.qm.removeTrack(2)
            }
        }
        r.session.start()
        assertTrue("the edit fell inside the mix", edited)
        assertPlayed("edited inside the mix", faded(samples(a), samples(b)), r)
    }
}
