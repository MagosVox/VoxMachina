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
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * One Heretical session running its songs into each other: what comes out, when the shown song, its level and its readouts move,
 * what is refused, and what each act between the hand-over and the hearing leaves behind. See [JoinRig] for the seams.
 * The AudioTrack's head is scripted, so "heard" is exact. Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class HereticalJoinSessionTest {

    private val rigs = ArrayList<JoinRig>()

    @After
    fun tearDown() {
        rigs.forEach { it.scope.cancel() }
        ScriptedOutput.reset()
    }

    private fun track(rig: JoinRig) = rig.also { rigs += it }

    /** Distinct per song and never zero. */
    private fun song(n: Int, frames: Int = 10_000, rate: Int = 48_000, gain: Float = 1f) =
        SongSpec(frames, rate, gain) { 0.1f * (n + 1) + (it % 101) / 4096f }

    private fun expected(specs: List<SongSpec>, outRate: Int): FloatArray {
        val out = ArrayList<Float>()
        for (s in specs) {
            val times = if (outRate % s.rate == 0) outRate / s.rate else 1
            for (i in 0 until s.frames) repeat(times) { out.add(s.value(i)) }
        }
        return out.toFloatArray()
    }

    // ---------------------------------------------------------------------------------------- every frame once, in order

    private fun assertAllPlayed(label: String, specs: List<SongSpec>, outRate: Int = 48_000) {
        val r = track(JoinRig(specs, outRate))
        r.session.start()
        assertEquals("$label: outcome", SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals("$label: the output is the songs back to back", expected(specs, outRate), r.left(), 0f)
        val later = (1 until specs.size).map { it.toLong() }
        assertEquals("$label: the queue was handed on once per join", later, r.queue.handOvers)
        assertEquals("$label: the queue stands on the last song", specs.size - 1L, r.qm.currentEntryId())
        assertEquals("$label: each join was heard once, in order", specs.size - 1, r.heardChanges.size)
        assertEquals("$label: heard entries", later, r.heardChanges.map { it.second })
        for (n in specs.indices) assertEquals("$label: song $n's decoder closed exactly once", listOf(1), r.closesOf(n))
    }

    /**
     * TA1: two and three short songs at the output rate, and three at half of it (one kernel kept): the recorded output is the
     *   songs back to back, sample for sample; the queue is handed on once per join; each decoder closed once.
     * TA2: an album plays through with no gap, no lost or repeated instant, and the queue moves once per song.
     * TA3: local contract: a join loses, repeats and silences no frame; one advance per natural change.
     */
    @Test
    fun `songs of one rate run into each other frame for frame`() {
        assertAllPlayed("two, direct", listOf(song(0), song(1)))
        assertAllPlayed("three, direct", listOf(song(0), song(1), song(2)))
        assertAllPlayed("three, resampled", listOf(song(0), song(1), song(2)), outRate = 96_000)
    }

    /**
     * TA1: a resampled song then one at the output rate, and a direct song then one needing a kernel: back to back.
     * TA2: songs of different sample rates join with the second song's opening intact.
     * TA3: as above. LIMIT: a real kernel's ratio, look-ahead and flush are native: the device swap witness.
     */
    @Test
    fun `songs of different rates run into each other`() {
        assertAllPlayed("resampled then direct", listOf(song(0), song(1, rate = 96_000)), outRate = 96_000)
        assertAllPlayed("direct then resampled", listOf(song(0), song(1, rate = 44_100)))
    }

    /**
     * TA1: three songs with an effect that rings 3000 frames above the join: the output equals that echo computed over the three
     *   songs concatenated.
     * TA2: with sound effects on, the reverberation of one song carries on under the next instead of stopping or restarting.
     * TA3: Doctrine/architecture.md: effects run after resampling; a join resets nothing above it.
     */
    @Test
    fun `an effect above the join rings on into the next song`() {
        val specs = listOf(song(0), song(1), song(2))
        val r = track(JoinRig(specs, echoDelay = 3_000))
        r.session.start()
        val dry = expected(specs, 48_000)
        val wet = FloatArray(dry.size) { dry[it] + if (it >= 3_000) 0.5f * dry[it - 3_000] else 0f }
        assertArrayEquals(wet, r.left(), 0f)
    }

    // ---------------------------------------------------------------------------------------- what follows the heard frame

    /**
     * TA1: song A (0.5, level 1) into song B (0.25, level 0.5) with the head 6000 frames behind the writing. The level steps
     *   exactly at frame 10,000. Before every read: while the head is short of frame 10,000 the queue stands on A and the session reports
     *   A's position, length and diagnostics; from that frame on the queue stands on B, advanced once, and B's are reported, from zero.
     * TA2: the screen, the seek bar, the readouts and the level change when the listener hears the next song, not before, and
     *   neither song is heard at the other's level.
     * TA3: local contract: the song heard is the song shown and levelled.
     */
    @Test
    fun `position, length, level and readouts follow the heard frame`() {
        val a = SongSpec(10_000) { 0.5f }
        val b = SongSpec(12_000, gain = 0.5f) { 0.25f }
        val r = track(JoinRig(listOf(a, b), lag = 6_000))
        var sawB = 0
        r.beforeRead = {
            val head = maxOf(0, r.frames - r.lag).toLong()
            // Judged after at least one write past the head's arrival, which is when the session looks.
            val heardB = head >= 10_000
            val label = if (heardB) "song 1" else "song 0"
            assertEquals("position at head $head", if (heardB) head - 10_000 else head, r.session.playbackHeadPositionFrames())
            assertEquals("length at head $head", if (heardB) 250L else 208L, r.session.probedDurationMs)
            assertEquals("diagnostics at head $head", label, r.session.currentDiagSnapshot().sourceFormatLabel)
            assertEquals("the queue at head $head", if (heardB) 1L else 0L, r.qm.currentEntryId())
            if (heardB) sawB++
        }
        r.session.start()
        assertArrayEquals(FloatArray(22_000) { if (it < 10_000) 0.5f else 0.125f }, r.left(), 0f)
        assertEquals("the queue advanced once", listOf(1L), r.queue.handOvers)
        assertTrue("the second song was judged while heard", sawB > 0)
        assertEquals(listOf<Pair<Long?, Long?>>(null to 1L), r.heardChanges)
    }

    /**
     * TA1: repeat-one, a one-song queue at its end, and a two-song queue at the end of its second: no further song is built or
     *   handed on beyond the last lawful one.
     * TA2: repeat-one restarts as before; the last song ends and stays the current one.
     * TA3: local contract: the queue advances exactly once per natural change.
     */
    @Test
    fun `repeat-one and the end of the queue join nothing`() {
        val repeat = track(JoinRig(listOf(song(0), song(1)), repeatMode = RepeatMode.ONE))
        repeat.session.start()
        val last = track(JoinRig(listOf(song(0))))
        last.session.start()
        for (r in listOf(repeat, last)) {
            assertEquals(emptyList<Long>(), r.stageCalls)
            assertEquals(emptyList<Long>(), r.queue.handOvers)
            assertEquals(10_000, r.frames)
        }
    }

    // ---------------------------------------------------------------------------------------- refusals

    private fun assertOnlyFirst(label: String, r: JoinRig) {
        assertEquals("$label: outcome", SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertArrayEquals("$label: the current song is whole and nothing follows", expected(listOf(song(0)), 48_000), r.left(), 0f)
        assertEquals("$label: the queue was not handed on", emptyList<Long>(), r.queue.handOvers)
        assertEquals("$label: nothing heard changed", 0, r.heardChanges.size)
        assertEquals("$label: song 0 closed once", listOf(1), r.closesOf(0))
    }

    /**
     * TA1: the next song's build answers "not for this output", throws, or its resampler cannot be built: song A plays whole, the
     *   queue is not handed on, the build is tried once, whatever was opened is closed once.
     * TA2: a next song that cannot be joined is started afresh as before; playback never stops or stutters on it.
     * TA3: local contract: what cannot be staged falls back to the restart, never to a stop.
     */
    @Test
    fun `a refused, failing or unbuildable next song leaves the current one to end`() {
        val refused = track(JoinRig(listOf(song(0), song(1)))).apply { beforeStage = { false } }
        val threw = track(JoinRig(listOf(song(0), song(1)))).apply { beforeStage = { throw java.io.IOException("unreadable") } }
        val noKernel = track(JoinRig(listOf(song(0), song(1, rate = 44_100)), refuseKernelForRate = 44_100))
        for ((label, r) in listOf("refused" to refused, "threw" to threw, "no resampler" to noKernel)) {
            r.session.start()
            assertOnlyFirst(label, r)
            assertEquals("$label: built once", listOf(1L), r.stageCalls)
        }
        assertEquals("the unbuildable song's decoder is closed once", listOf(1), noKernel.closesOf(1))
    }

    /**
     * TA1: the build is held past the song's end, and in a second session until after stop(); both sessions end without it; the
     *   build, not cancellable, then completes and its decoder is closed exactly once.
     * TA2: a slow next song neither delays the end of this one nor leaves a file open.
     * TA3: local contract: every session end retires the build without waiting; a late result closes itself.
     */
    @Test
    fun `a session ends without waiting for a late build, which then closes itself`() {
        for (stopIt in listOf(false, true)) {
            val gate = CountDownLatch(1) // blocks the build thread, as a slow native open does: cancellation cannot end it
            val r = track(JoinRig(listOf(song(0), song(1))))
            r.awaitStaging = false
            r.beforeStage = { gate.await(10, TimeUnit.SECONDS) }
            if (stopIt) r.beforeRead = { read -> if (read == 1) r.session.stop() }
            r.session.start() // returns with the build still held (it would take 10 s otherwise)
            assertEquals("the session ended with the build still held", emptyList<Int>(), r.closesOf(1))
            gate.countDown()
            r.settle()
            assertEquals(if (stopIt) SessionOutcome.CANCELLED else SessionOutcome.COMPLETED, r.session.terminalOutcome())
            assertEquals(emptyList<Long>(), r.queue.handOvers)
            assertEquals("stop=$stopIt: the late song is closed once", listOf(1), r.closesOf(1))
            assertEquals(listOf(1), r.closesOf(0))
        }
    }

    /**
     * TA1: stop() while the next song is already under the resampler but not committed: both decoders closed exactly once.
     * TA2: none directly; a leaked or twice-freed native decoder ends in failed playback or a crash.
     * TA3: local contract: the session owns and closes the swap; nothing closed twice or left open.
     */
    @Test
    fun `a stop with a song staged closes each decoder once`() {
        val r = track(JoinRig(listOf(song(0), song(1))))
        var staged = false
        r.beforeRead = { if (r.swappable.hasPendingSwap) { staged = true; r.session.stop() } }
        r.session.start()
        assertTrue("the next song was staged", staged)
        assertEquals(listOf(1), r.closesOf(0))
        assertEquals(listOf(1), r.closesOf(1))
    }

    // ---------------------------------------------------------------------------------------- edits after staging

    /** Run [edit] in the very read that would commit: song 0 has ended, song 1 is under the resampler. */
    private fun editAtTheCommit(r: JoinRig, edit: JoinRig.() -> Unit) {
        var done = false
        r.beforeRead = { if (!done && r.swappable.hasPendingSwap && r.frames == 10_000) { done = true; r.edit() } }
        r.session.start()
        assertTrue("the edit was made at the commit", done)
    }

    /**
     * TA1: the next entry changes one read after song 1 was staged, while song 0 still has audio: song 1 is dropped (closed once),
     *   song 2 is staged and joins. A change that leaves the next entry alone (a song added at the end) drops nothing.
     * TA2: reordering near the end of a song still gives a seamless join into the new next song, and editing elsewhere in the
     *   queue does not cost one.
     * TA3: local contract: a change of the published next entry retires the staged song and stages again.
     */
    @Test
    fun `an edit in time stages the new next song`() {
        val moved = track(JoinRig(listOf(song(0, 20_000), song(1), song(2))))
        var edited = false
        moved.beforeRead = { if (!edited && moved.swappable.hasPendingSwap) { edited = true; moved.qm.moveDisplayEntry(2, 1) } }
        moved.session.start()
        assertArrayEquals(expected(listOf(song(0, 20_000), song(2), song(1)), 48_000), moved.left(), 0f)
        assertEquals(listOf(2L, 1L), moved.queue.handOvers)
        assertEquals("the dropped build and the later real one", listOf(1, 1), moved.closesOf(1))

        val added = track(JoinRig(listOf(song(0, 20_000), song(1))))
        var appended = false
        added.beforeRead = { if (!appended && added.swappable.hasPendingSwap) { appended = true; added.qm.addTrack(request(0)) } }
        added.session.start()
        assertEquals("staged once", 1L, added.stageCalls.count { it == 1L }.toLong())
        assertEquals(1L, added.queue.handOvers.first())
    }

    // ---------------------------------------------------------------------------------------- between the hand-over and the hearing

    /**
     * TA1: with the head 12,000 frames behind, stop() after the hand-over and before the head reaches the boundary: song 0 is still
     *   the heard one, at its own position, and no change of heard song is reported.
     * TA2: stopping in the last instant of a song does not show, count or resume the next one.
     * TA3: local contract: the song heard is the song shown and recorded. The queue never moved.
     */
    @Test
    fun `a stop before the boundary is heard leaves the first song heard`() {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000)), lag = 12_000))
        var at = -1L
        r.beforeRead = {
            if (at < 0 && r.inUnheardWindow) {
                at = (r.frames - r.lag).toLong()
                r.session.stop()
            }
        }
        r.session.start()
        assertTrue("the stop fell before the boundary: head $at", at in 0 until 10_000)
        assertEquals(0, r.heardChanges.size)
        assertEquals("the queue never left the first song", 0L, r.qm.currentEntryId())
        assertEquals(emptyList<Long>(), r.queue.handOvers)
        assertEquals("song 0", r.session.currentDiagSnapshot().sourceFormatLabel)
    }


    /**
     * TA1: the track dies (a write answers DEAD_OBJECT) after the hand-over with the head behind the boundary, and is rebuilt:
     *   the boundary is completed once, at once.
     * TA2: after an output hiccup at a join the screen shows the song that is now playing.
     * TA3: local contract: what the lost track held died with it, the boundary included.
     */
    @Test
    fun `a lost output between the hand-over and the boundary completes it`() {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000)), lag = 8_000))
        var failed = false
        var heardAtNextRead = -1
        r.beforeRead = {
            if (failed && heardAtNextRead < 0) heardAtNextRead = r.heardChanges.size
            if (!failed && r.inUnheardWindow) { failed = true; ScriptedOutput.writeError = AudioTrack.ERROR_DEAD_OBJECT }
        }
        r.session.start()
        assertTrue(failed)
        assertEquals("heard as soon as the new track was up", 1, heardAtNextRead)
        assertEquals(1, r.heardChanges.size)
    }

    // ---------------------------------------------------------------------------------------- an effect that delays

    // The graphic EQ holds its 256-frame block and the room its 1024-frame block; neither loads on the JVM, so a delay of
    // their sum stands in for both engaged at once.
    private val blockLatency = 256 + 1_024

    private fun delayedRig(lag: Int = 0) = track(
        JoinRig(listOf(SongSpec(10_000) { 0.5f }, SongSpec(12_000, gain = 0.5f) { 0.25f }), lag = lag, effectDelay = blockLatency),
    )

    /**
     * TA1: with the sound effects holding 1280 frames, the level steps no more than 1280 frames ahead of the second song's
     *   first audible frame, and never after it.
     * TA2: at a join the level moves at most a few tens of milliseconds before the next song is heard.
     * TA3: local contract: level and boundary stand at the resampler's join; the effects' block latency bounds the offset.
     */
    @Test
    fun `the level steps within the effects block latency of the audible join`() {
        val r = delayedRig()
        r.session.start()
        val out = r.left()
        val audible = 10_000 + blockLatency
        val step = (blockLatency until out.size).first { out[it] != 0.5f }
        assertTrue("level stepped at $step, the next song is audible at $audible", step in audible - blockLatency..audible)
    }

    /**
     * TA1: the same, the head behind: the next song is shown no earlier than 1280 frames before it is audible.
     * TA2: the screen names the next song within a few tens of milliseconds of its start.
     * TA3: as above.
     */
    @Test
    fun `the next song is shown within the effects block latency of the audible join`() {
        val r = delayedRig(lag = 6_000)
        var shownAt = -1
        r.beforeRead = {
            if (shownAt < 0 && r.session.currentDiagSnapshot().sourceFormatLabel == "song 1") shownAt = r.frames - r.lag
        }
        r.session.start()
        val audible = 10_000 + blockLatency
        assertTrue("shown at head $shownAt, audible at $audible", shownAt >= audible - blockLatency && shownAt <= audible + 4_096)
    }

    // ---------------------------------------------------------------------------------------- the low-end stage's ring-out

    /** What one song with the low-end stage gives on its own, ring-out included. */
    private fun rungOut(spec: SongSpec): FloatArray {
        val chain = HereticalDspChainSource(FakeDecoder(spec), null, null, null, null, temperedStage = lowEndStage(spec.rate))
        val out = ArrayList<Float>()
        val buf = FloatArray(4096 * 2)
        while (true) {
            val n = chain.readInterleaved(buf, 4096)
            if (n <= 0) break
            for (i in 0 until n) out.add(buf[i * 2])
        }
        return out.toFloatArray()
    }

    /**
     * TA1: a first song with the low-end stage and a next song staged: the first song's frames up to its last content frame,
     *   then the second song's first frame, with none of the stage's ring-out between.
     * TA2: a join with BassPrint on adds no tail of near-silence between two songs.
     * TA3: local contract: a join adds no frame.
     */
    @Test
    fun `no ring-out stands between a staged next song and the one before`() {
        val r = track(JoinRig(listOf(song(0), song(1)), tempered = setOf(0)))
        r.session.start()
        val alone = rungOut(song(0))
        assertTrue("control: the stage does ring out", alone.size > 10_000)
        val want = alone.copyOf(10_000) + expected(listOf(song(1)), 48_000)
        assertArrayEquals(want, r.left(), 0f)
    }

    /**
     * TA1: the same song with nothing to stage, and with its staged next song cancelled by repeat-one: the whole ring-out is
     *   played, frame for frame as the chain gives it alone.
     * TA2: the last song of a queue still fades out naturally with BassPrint on.
     * TA3: local contract: only a join trims the ring-out.
     */
    @Test
    fun `the ring-out is whole when nothing is staged or the stage was cancelled`() {
        val last = track(JoinRig(listOf(song(0)), tempered = setOf(0)))
        last.session.start()
        assertArrayEquals("nothing staged", rungOut(song(0)), last.left(), 0f)

        val cancelled = track(JoinRig(listOf(song(0, 20_000), song(1)), tempered = setOf(0)))
        var done = false
        cancelled.beforeRead = {
            if (!done && cancelled.swappable.hasPendingSwap) { done = true; cancelled.qm.setRepeatMode(RepeatMode.ONE) }
        }
        cancelled.session.start()
        assertTrue("a next song had been staged", done)
        assertArrayEquals("stage cancelled", rungOut(song(0, 20_000)), cancelled.left(), 0f)
    }

    // ---------------------------------------------------------------------------------------- a filter change after staging

    /**
     * TA1: the next song needs a resampler and is staged; the filter mode then changes and the new build is slow. No build
     *   runs on the pacing thread, and the output is either the first song alone or both songs at their right ratios.
     * TA2: changing the filter near the end of a song causes no dropout and no burst at the wrong pitch.
     * TA3: local contract: a next song whose resampler is not ready is not swapped in.
     */
    @Test
    fun `a filter change after staging builds nothing on the pacing thread`() {
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        val release = CountDownLatch(1)
        val pacing = Thread.currentThread()
        val builtOnPacing = java.util.concurrent.atomic.AtomicInteger()
        val executor = java.util.concurrent.Executor { job ->
            val t = Thread(job, "stage").apply { isDaemon = true; start() }
            if (!slow.get()) t.join(10_000)
        }
        val r = track(JoinRig(listOf(song(0), song(1, rate = 24_000)), stageExecutor = executor))
        r.onKernelBuild = {
            if (Thread.currentThread() === pacing) builtOnPacing.incrementAndGet()
            else if (slow.get()) release.await(10, TimeUnit.SECONDS)
        }
        try {
            editAtTheCommit(r) {
                slow.set(true)
                resampler.offerFilterMode(ResamplerFilterMode.entries.first { it != ResamplerFilterMode.MATHEMATICAL })
            }
        } finally {
            release.countDown()
        }
        assertEquals("builds on the pacing thread", 0, builtOnPacing.get())
        val alone = expected(listOf(song(0)), 48_000)
        val both = expected(listOf(song(0), song(1, rate = 24_000)), 48_000)
        val out = r.left()
        assertTrue("${out.size} frames are neither the first song nor both at their ratios", out.contentEquals(alone) || out.contentEquals(both))
    }

    // ---------------------------------------------------------------------------------------- a level change in the window

    /**
     * TA1: the resampler still owes the first song's last frames after the hand-over; the settings' level changes then, and the
     *   new level is pushed to the stage as the pipeline does. The next song's first frame and all after it stand at it.
     * TA2: switching ReplayGain in the last instant of a song is not undone when the next one starts.
     * TA3: local contract: the next song starts at the level the settings give it at its first frame.
     */
    @Test
    fun `a level changed between the hand-over and the boundary is the one the next song starts at`() {
        val r = track(JoinRig(listOf(SongSpec(20_000) { 0.5f }, SongSpec(12_000) { 0.25f }), outRate = 96_000, kernelHold = 10_000))
        var changed = false
        var staged = false
        r.beforeRead = {
            if (r.swappable.hasPendingSwap) staged = true
            if (!changed && staged && !r.swappable.hasPendingSwap && r.join.boundary == null && r.heardChanges.isEmpty()) {
                changed = true
                r.levelOverride = 0.5f
                r.session.updateGain(GainState(0.5f))
            }
        }
        r.session.start()
        assertTrue("the window between hand-over and boundary was reached", changed)
        val next = r.left().copyOfRange(40_000, r.frames)
        assertArrayEquals(FloatArray(24_000) { 0.125f }, next, 0f)
    }

    // ---------------------------------------------------------------------------------------- what survives a join

    /**
     * TA1: a codec change recorded before a join is still listed once the next song is heard, and a next song that is
     *   resampled reports the running filter mode. (Clearing per-song counts must not clear these.)
     * TA2: the readouts keep the session's history and name the filter that is running.
     * TA3: local contract: these belong to the session, not to a song.
     */
    @Test
    fun `codec history and the running filter mode survive a join`() {
        val r = track(JoinRig(listOf(song(0), song(1, rate = 24_000))))
        r.beforeRead = { read -> if (read == 0) r.session.appendCodecShift(HereticalCodecShift(1L, null, null)) }
        r.session.start()
        val shown = r.session.currentDiagSnapshot()
        assertEquals("song 1", shown.sourceFormatLabel)
        assertEquals(1, shown.codecShiftHistory.size)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, shown.resamplerFilterMode)
    }

    // ---------------------------------------------------------------------------------------- a pause during the wait

    /**
     * TA1: the first song's decoder stalls with the next staged; the listener pauses for longer than the wait's limit, and the
     *   decoder recovers shortly after resume. It does not end early: both songs play whole.
     * TA2: pausing while a file stalls does not restart the song on resume.
     * TA3: local contract: paused time is not waiting time.
     */
    @Test
    fun `a pause longer than the wait does not end a stalled song early`() {
        val r = track(JoinRig(listOf(song(0, 20_000), song(1))))
        var paused = false
        val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
        var zerosAfter = 20
        r.beforeRead = {
            if (!paused && r.swappable.hasPendingSwap) {
                paused = true
                r.decoders[0]!![0].stalled = { !resumed.get() || zerosAfter-- > 0 }
                r.session.pause()
                // The wait is measured in real time, so the pause is too.
                Thread {
                    CountDownLatch(1).await(3_500, TimeUnit.MILLISECONDS)
                    resumed.set(true)
                    r.session.resume()
                }.start()
            }
        }
        r.session.start()
        assertTrue(paused)
        assertNull("restarted after a pause", r.session.restartAtFrames)
        assertArrayEquals(expected(listOf(song(0, 20_000), song(1)), 48_000), r.left(), 0f)
    }



    // ---------------------------------------------------------------------------------------- a refusal at the commit

    /**
     * TA1: the next song needs a resampler; it was built, then in the read that would hand over the filter mode changed and the
     *   rebuild is refused. None of the next song's frames reaches the output and the queue is not handed on; the first song is
     *   either played whole, ring-out included, or restarted where it was heard.
     * TA2: no burst of the next song at the wrong pitch, and the current song still ends naturally.
     * TA3: local contract: a next song whose resampler is not ready is not swapped in.
     */
    @Test
    fun `a next song whose resampler is not ready is not swapped in`() {
        for (stage in listOf(false, true)) {
            val r = track(JoinRig(listOf(song(0), song(1, rate = 44_100)), tempered = if (stage) setOf(0) else emptySet()))
            editAtTheCommit(r) {
                refuseKernels = true
                resampler.offerFilterMode(ResamplerFilterMode.entries.first { it != ResamplerFilterMode.MATHEMATICAL })
            }
            val want = if (stage) rungOut(song(0)) else expected(listOf(song(0)), 48_000)
            val out = r.left()
            if (r.session.restartAtFrames == null) assertArrayEquals("stage=$stage: the first song whole", want, out, 0f)
            else {
                assertTrue("stage=$stage: all of the first song's input was written, ${out.size}", out.size >= 10_000)
                assertArrayEquals("stage=$stage: only the first song", want.copyOf(out.size), out, 0f)
                assertEquals("stage=$stage: restarted where it was heard", out.size.toLong(), r.session.restartAtFrames)
            }
            assertEquals(emptyList<Long>(), r.queue.handOvers)
        }
    }

    // ---------------------------------------------------------------------------------------- a source that gives nothing

    /**
     * TA1: with song 1 staged and not yet swapped in, song 0's decoder gives nothing and does not end. After the bounded wait the
     *   song ends as finished, as without a join: no restart is asked and nothing is handed on. A stall of 50 reads that then
     *   resumes joins as usual.
     * TA2: a file that stops giving audio near its end cannot restart over and over; a brief stall is not noticed.
     * TA3: local contract: before the hand-over a read of nothing waits, bounded, then ends the song.
     */
    @Test
    fun `a song stalled before the hand-over ends after the wait and a brief stall does not`() {
        val stuck = track(JoinRig(listOf(song(0, 20_000), song(1))))
        stuck.beforeRead = { if (stuck.swappable.hasPendingSwap) stuck.decoders[0]!![0].stalled = { true } }
        stuck.session.start() // the wait is real time, a few seconds
        assertEquals(SessionOutcome.COMPLETED, stuck.session.terminalOutcome())
        assertNull(stuck.session.restartAtFrames)
        assertTrue("part of the song was never read", stuck.frames < 20_000)
        assertEquals(emptyList<Long>(), stuck.queue.handOvers)
        assertEquals(listOf(1), stuck.closesOf(1))

        val brief = track(JoinRig(listOf(song(0, 20_000), song(1))))
        var zeros = 0
        brief.beforeRead = {
            if (brief.swappable.hasPendingSwap) brief.decoders[0]!![0].stalled = { zeros++ < 50 }
        }
        brief.session.start()
        assertNull(brief.session.restartAtFrames)
        assertArrayEquals(expected(listOf(song(0, 20_000), song(1)), 48_000), brief.left(), 0f)
    }

    /**
     * TA1: in the window song 1's decoder throws, or gives nothing until the wait expires: song 0 is restarted at its heard
     *   position and the queue has not moved.
     * TA2: a broken or stalling next file does not cut off the end of the song before it.
     * TA3: local contract: a next song that fails before it is heard costs the current one nothing.
     */
    @Test
    fun `a next song that fails or stalls after the hand-over restarts the heard one`() {
        assertRestartsFirst("throws") { decoders[1]!![0].stalled = { throw java.io.IOException("unreadable") } }
        assertRestartsFirst("stalls") { decoders[1]!![0].stalled = { true } } // the wait is real time, a few seconds
    }


    // ---------------------------------------------------------------------------------------- between the hand-over and the hearing

    /** Runs [act] once in the unheard window, the head 12,000 frames behind, so that the chunk being written does not carry it to the boundary; checks that song 0 is restarted where it was heard. */
    private fun assertRestartsFirst(label: String, float: Boolean = false, shuffleSeed: Int = 0, act: JoinRig.() -> Unit): JoinRig {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000), song(2)), lag = 12_000, shuffleRandom = Random(shuffleSeed), float = float))
        var head = -1L
        r.beforeRead = { if (head < 0 && r.inUnheardWindow) { head = (r.frames - r.lag).toLong(); r.act() } }
        r.session.start()
        assertTrue("$label: the window was reached", head >= 0)
        val at = r.session.restartAtFrames
        assertTrue("$label: restart at $at, heard up to $head of song 0", at != null && at in head until 10_000)
        assertEquals("$label: the queue stands on song 0", 0L, r.qm.currentEntryId())
        assertEquals("$label: nothing was handed on", emptyList<Long>(), r.queue.handOvers)
        assertEquals("$label: song 1 was never heard", 0, r.heardChanges.size)
        for (n in 0..1) assertEquals("$label: song $n closed once", listOf(1), r.closesOf(n))
        return r
    }

    /**
     * TA1: in the window: song 1 removed, another song put next, the later songs reordered, shuffle changing what is next,
     *   repeat-one. Each ends the session with song 0 to be restarted at its heard position; the queue, still on song 0, then
     *   names the listener's choice as next.
     * TA2: an edit in the last moment of a song restarts that last moment and is then obeyed.
     * TA3: local contract: the queue names the song that is heard; a changed next entry restarts it.
     */
    @Test
    fun `a change of the next song in the window restarts the heard song`() {
        assertEquals(2L, assertRestartsFirst("removed") { qm.removeTrack(1) }.qm.trueNextEntryId())
        assertEquals(3L, assertRestartsFirst("play next") { qm.insertAfterCurrent(listOf(request(2))) }.qm.trueNextEntryId())
        assertEquals(2L, assertRestartsFirst("reordered") { qm.moveDisplayEntry(2, 1) }.qm.trueNextEntryId())
        val seed = (0..200).first { s ->
            val q = com.voxmachinaaudio.player.engine.queue.QueueManager((0..2).map(::request), random = Random(s))
            q.setShuffleMode(ShuffleMode.ON)
            q.trueNextEntryId() != 1L
        }
        assertRestartsFirst("shuffled", shuffleSeed = seed) { qm.setShuffleMode(ShuffleMode.ON) }
        assertRestartsFirst("repeat-one") { qm.setRepeatMode(RepeatMode.ONE) }
    }

    /**
     * TA1: song 1 is removed during the very write that carries the head past the boundary, after the loop last looked at the
     *   queue: song 0 has been heard to its end. No restart is asked, the session ends as completed and nothing is handed on.
     * TA2: removing the next song just as it begins does not replay the end of the song that has finished.
     * TA3: local contract: a next song that cannot be advanced to at the boundary ends the heard song naturally.
     */
    @Test
    fun `an edit in the pass that reaches the boundary ends the first song as finished`() {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000), song(2)), lag = 8_000))
        var edited = false
        r.beforeRead = { if (!edited && r.inUnheardWindow) { edited = true; r.qm.removeTrack(1) } }
        r.session.start()
        assertTrue(edited)
        assertTrue("the head passed the boundary in that pass", r.frames - r.lag >= 10_000)
        assertNull("restart asked at a position past the end of the song", r.session.restartAtFrames)
        assertEquals(SessionOutcome.COMPLETED, r.session.terminalOutcome())
        assertEquals(emptyList<Long>(), r.queue.handOvers)
    }

    /**
     * TA1: in the unheard window the session is stopped and the output head then stands past the boundary: the next song is not
     *   heard and the queue stays on the first.
     * TA2: stopping as one song turns into the next does not move the queue on.
     * TA3: local contract: a stopped session moves nothing.
     */
    @Test
    fun `a stop as the head crosses the boundary leaves the queue on the heard song`() {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000)), lag = 12_000))
        var stopped = false
        r.beforeRead = {
            if (!stopped && r.inUnheardWindow) {
                stopped = true
                r.session.stop()
                ScriptedOutput.head = { 10_100L }
            }
        }
        r.session.start()
        assertTrue(stopped)
        assertEquals(0, r.heardChanges.size)
        assertEquals(emptyList<Long>(), r.queue.handOvers)
        assertEquals(0L, r.qm.currentEntryId())
    }

    /**
     * TA1: song 1, handed over, gives nothing from the read in which the head passes the boundary, once for 50 reads and once for
     *   good: it becomes the heard song, once, and no restart is asked. After the 50 reads it goes on and plays whole.
     * TA2: a next file that stalls just as it starts is neither cut off by a brief stall nor replays the song before it.
     * TA3: local contract: the head is looked at during a starved wait, and a wait under way outlasts the next song being heard.
     */
    @Test
    fun `a next song stalled as the head crosses the boundary is heard and goes on`() {
        for (resumes in listOf(true, false)) {
            val r = track(JoinRig(listOf(song(0), song(1, 30_000)), lag = 12_000))
            var stalled = false
            var zeros = 0
            r.beforeRead = {
                if (!stalled && r.inUnheardWindow) {
                    stalled = true
                    r.decoders[1]!![0].stalled = { !resumes || zeros++ < 50 }
                    ScriptedOutput.head = { 10_100L }
                }
            }
            r.session.start() // the lasting stall waits in real time, a few seconds
            assertTrue("resumes=$resumes", stalled)
            assertEquals("resumes=$resumes", listOf(1L), r.queue.handOvers)
            assertEquals("resumes=$resumes", 1, r.heardChanges.size)
            assertNull("resumes=$resumes: restart asked past the end of the first song", r.session.restartAtFrames)
            if (resumes) assertArrayEquals(expected(listOf(song(0), song(1, 30_000)), 48_000), r.left(), 0f)
        }
    }

    /**
     * TA1: in the window the song after next is removed: the join goes on, frame for frame, and advances once.
     * TA2: editing elsewhere in the queue at a join is not heard.
     * TA3: local contract: only a change of the next entry counts.
     */
    @Test
    fun `an edit that leaves the next song alone changes nothing`() {
        val r = track(JoinRig(listOf(song(0), song(1, 30_000), song(2)), lag = 8_000))
        var edited = false
        // The third song goes while the first is still heard: the second stays next, and is then the last.
        r.beforeRead = { if (!edited && r.inUnheardWindow) { edited = true; r.qm.removeTrack(2) } }
        r.session.start()
        assertTrue(edited)
        assertNull(r.session.restartAtFrames)
        assertArrayEquals(expected(listOf(song(0), song(1, 30_000)), 48_000), r.left(), 0f)
        assertEquals(listOf(1L), r.queue.handOvers)
    }

    /**
     * TA1: a queue of one song under repeat-all, stopped after it has been heard to begin again twice: the output is the song
     *   back to back and the queue stays on its one entry.
     * TA2: a one-song loop on repeat-all has no gap.
     * TA3: local contract: the next entry of such a queue is the song itself.
     */
    @Test
    fun `a repeat-all queue of one song runs into itself`() {
        val r = track(JoinRig(listOf(song(0)), repeatMode = RepeatMode.ALL))
        r.beforeRead = { read -> if (r.heardChanges.size >= 2 || read > 60) r.session.stop() }
        r.session.start()
        assertEquals("heard to begin again", listOf<Long?>(0L, 0L), r.heardChanges.take(2).map { it.second })
        val out = r.left()
        val looped = expected(List(out.size / 10_000 + 1) { song(0) }, 48_000)
        assertArrayEquals(looped.copyOf(out.size), out, 0f)
        assertEquals(0L, r.qm.currentEntryId())
    }

    /**
     * TA1: the next song's decoder gives nothing on its first three reads: it is still joined, with every frame.
     * TA2: a next file that is slow to give its first audio still joins without a gap.
     * TA3: local contract: a read of nothing that is not the end is not a refusal.
     */
    @Test
    fun `a next song whose first reads give nothing is joined whole`() {
        assertAllPlayed("slow start", listOf(song(0), SongSpec(10_000, leadingZeros = 3) { 0.2f + (it % 101) / 4096f }))
    }

    // ---------------------------------------------------------------------------------------- the 32-bit float path

    /**
     * TA1: the session's float path through the real quantizer and the real sink: two and three songs, of one rate and of two,
     *   back to back frame for frame; and a removal of the next song in the window restarts the heard one.
     * TA2: on a 32-bit output joins are as whole, and edits obeyed, as on a 16-bit one.
     * TA3: local contract: both write loops count, hand over and hear alike.
     */
    @Test
    fun `the float path joins and restarts as the byte path does`() {
        // A resampled song after a direct one is not here: handing those first frames back needs the native kernel.
        for ((label, specs) in listOf("two" to listOf(song(0), song(1)), "three" to listOf(song(0), song(1), song(2, rate = 96_000)))) {
            val outRate = specs.maxOf { it.rate }
            val r = track(JoinRig(specs, outRate, float = true))
            r.session.start()
            assertArrayEquals(label, expected(specs, outRate), r.left(), 0f)
            assertEquals(label, (1 until specs.size).map { it.toLong() }, r.queue.handOvers)
            assertEquals(label, specs.size - 1, r.heardChanges.size)
        }
        assertRestartsFirst("float, removed", float = true) { qm.removeTrack(1) }
    }


    // ---------------------------------------------------------------------------------------- the 32-bit head

    /**
     * TA1: with 2^32 + 500 frames written, a raw head of 200 reads as 2^32 + 200 and a raw head just under 2^32 as 2^32 - 16.
     * TA2: after about a day of unbroken playback the seek bar and the join points stay right.
     * TA3: local contract: the 32-bit track counter is unwrapped against the frames written.
     */
    @Test
    fun `the head is unwrapped past two to the thirty-two frames`() {
        val r = track(JoinRig(listOf(song(0))))
        r.session.join = null
        // The sink's head is only read from an open track, so the session is measured while it runs.
        val written = HereticalStreamingSession::class.java.getDeclaredField("writtenFrames").apply { isAccessible = true }
        val seen = ArrayList<Long>()
        r.beforeRead = { read ->
            if (read == 1) {
                written.setLong(r.session, (1L shl 32) + 500)
                ScriptedOutput.head = { 200L }
                seen += r.session.playbackHeadPositionFrames()
                ScriptedOutput.head = { 0xFFFFFFF0L }
                seen += r.session.playbackHeadPositionFrames()
                r.session.stop()
            }
        }
        r.session.start()
        assertEquals(listOf((1L shl 32) + 200, (1L shl 32) - 16), seen)
    }
}
