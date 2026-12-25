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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.PlaybackController
import com.voxmachinaaudio.player.common.LatchedStretchPlan
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.common.PassageMix
import com.voxmachinaaudio.player.common.PassageState
import com.voxmachinaaudio.player.common.PassageStretchPlan
import com.voxmachinaaudio.player.common.TempoGrid
import com.voxmachinaaudio.player.common.TempoSource
import com.voxmachinaaudio.player.common.TempoStretch
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter
import com.voxmachinaaudio.player.heretical.PenitentGrantState
import com.voxmachinaaudio.player.heretical.WaywardCredit
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.service.PlaybackService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * A skip on the Android path with a skip length set: the chosen song is blended in from what is held ahead, or starts
 * from its beginning after a short gap. Real: the pipeline's skip, its own lifecycle manager, the session, join,
 * hold, stage, queue and sink of [JoinRig]. Fakes (TA3): the rig's, and a history ledger set on that manager. A start
 * after a gap is witnessed where the real factory reads the request (`readRequestIdentity`). NOT exercised: a skip onto
 * a beat, and the position such a start is asked for.
 * The position a start is asked for is witnessed at the manager's restart callback, which the pipeline wired; a start
 * the pipeline makes itself takes no position.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class HereticalSkipSessionTest {

    private companion object {
        const val RATE = 48_000
        const val CHUNK = 4096
        const val A = 960_000
        const val T = 336_000
        const val S = 3
        const val SPAN = S * RATE
        const val EPS = 1e-6f
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rigs = ArrayList<JoinRig>()

    @After
    fun tearDown() {
        scope.cancel()
        rigs.forEach { it.scope.cancel() }
        ScriptedOutput.reset()
    }

    private fun song(n: Int, frames: Int) = SongSpec(frames) { i ->
        (0.3 * sin(2 * PI * (110.0 * (n + 2)) * i / RATE) + 0.1 * sin(2 * PI * (977.0 + 131 * n) * i / RATE)).toFloat()
    }

    private fun samples(s: SongSpec) = FloatArray(s.frames) { s.value(it) }

    private class Ledger : HereticalSanctumEmitter {
        val rows = CopyOnWriteArrayList<String>()
        /** Runs as a listening row is written: the session it closes is ending. */
        var onListened: () -> Unit = {}
        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) { rows += "start" }
        override fun recordHereticalListening(startTs: Long, endTs: Long, deviceKey: String?, sourceFormatLabel: String?) {
            rows += "listened $sourceFormatLabel"
            onListened()
        }
        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) { rows += "completed $songId" }
        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) {}
        override fun recordPenitentListening(
            startTs: Long, endTs: Long, deviceKey: String?, grantState: PenitentGrantState, sourceFormatLabel: String?,
        ) {}
        override fun recordPenitentCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?, grantState: PenitentGrantState) {}
    }

    /** The pipeline over one [JoinRig] session. */
    private inner class Run(
        val songs: List<SongSpec>, skip: Int = S, fade: Int = 0, repeat: RepeatMode = RepeatMode.OFF,
        kernelHold: Int = 0, beats: HereticalSkipBeats? = null,
    ) {
        val r = JoinRig(
            songs, repeatMode = repeat, fadeSeconds = fade, skipSeconds = skip, kernelHold = kernelHold, skipBeats = beats,
        ).also { rigs += it }
        val ledger = Ledger()
        /** The session played out, or a start after a gap was made, or the test let it go. */
        val ended = CountDownLatch(1)
        val started = CountDownLatch(1)
        /** The position of each restart the manager asked for. */
        val seeks = CopyOnWriteArrayList<Long>()
        /** Runs as a start after a gap reads its request. */
        var onStart: () -> Unit = {}
        var pressed = false
        /** The queue's entry at each start after a gap. */
        val plays = CopyOnWriteArrayList<Long?>()
        val pipeline = HereticalPipeline(
            appContext = ApplicationProvider.getApplicationContext<Context>(),
            scope = scope,
            queueSource = r.queue,
            readRequestIdentity = {
                plays += r.qm.currentEntryId()
                onStart()
                started.countDown()
                ended.countDown()
                // The build ends at this witness: nothing past it can run without the native library.
                throw CancellationException("start witnessed")
            },
            getDisplayName = { null },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
        )
        val manager = pipeline.let { p ->
            fun field(o: Any, name: String) = o.javaClass.getDeclaredField(name).apply { isAccessible = true }
            (field(p, "lifecycleManager").get(p) as HereticalLifecycleManager).also { m ->
                field(m, "sanctumWriter").set(m, ledger)
                @Suppress("UNCHECKED_CAST")
                val restart = field(m, "onSeekRestart").get(m) as (Long) -> Unit
                field(m, "onSeekRestart").set(m, { frame: Long -> seeks += frame; restart(frame) })
            }
        }

        var heldAtPress = 0
        /** What the head had passed when the press was made. */
        var framesAtPress = 0

        private var thrown: Throwable? = null

        /** Run [act] once, on the pacing thread, at the first read where [due] holds. */
        fun at(due: () -> Boolean, act: () -> Unit) {
            val before = r.beforeRead
            var done = false
            r.beforeRead = { n ->
                before(n)
                if (!done && due()) {
                    done = true
                    // The session would swallow a failed assertion made on its own thread.
                    try { act() } catch (e: Throwable) { thrown = e; throw e }
                }
            }
        }

        fun held() = r.crossfade.heldFrames >= SPAN + CHUNK

        /** Press once with [move], the caller's own queue change; [then] follows in the same read. */
        fun pressWhen(due: () -> Boolean = ::held, then: Run.() -> Unit = {}, move: () -> Unit) =
            pressBy(due, then) { skip(move) }

        fun pressBy(due: () -> Boolean = ::held, then: Run.() -> Unit = {}, press: suspend HereticalPipeline.() -> Unit) =
            at(due) {
                pressed = true
                heldAtPress = r.crossfade.heldFrames
                framesAtPress = r.frames
                call(press)
                then()
            }

        /** On another thread, waited for briefly: an exit cannot end while the pacing thread waits here. */
        fun call(act: suspend HereticalPipeline.() -> Unit) {
            val done = CountDownLatch(1)
            scope.launch(Dispatchers.IO) { pipeline.act(); done.countDown() }
            done.await(1, TimeUnit.SECONDS)
        }

        fun onSessionEvent(event: HereticalPipelineEvent) {
            if (event is HereticalPipelineEvent.SessionCompleted || event is HereticalPipelineEvent.SessionError) ended.countDown()
        }

        fun play() = kotlinx.coroutines.runBlocking {
            manager.launchSession(r.session, WaywardCredit.HERETICAL) { onSessionEvent(it) }
            assertTrue("the session ended or restarted", ended.await(20, TimeUnit.SECONDS))
            thrown?.let { throw it }
        }
    }

    /** The output is [a] up to the cut, the passage mix of the next [span] frames of both, then [t] to its end. */
    private fun assertSkipped(label: String, a: FloatArray, t: FloatArray, run: Run, span: Int = SPAN) {
        assertTrue("$label: the press was made", run.pressed)
        val cut = run.r.join.mixStartFrame.toInt()
        assertEquals("$label: the mix's length", span.toLong(), run.r.join.mixEndFrame - cut)
        assertTrue("$label: the cut $cut follows the press at ${run.framesAtPress}", cut >= run.framesAtPress)
        assertTrue("$label: the cut lies within what was held", cut <= run.framesAtPress + run.heldAtPress + 2 * CHUNK)
        assertTrue("$label: newer frames were held to drop", cut + span < a.size)
        val law = PassageLaw.of(1f, 1f).withWireHeld()
        fun stereo(m: FloatArray) = FloatArray(m.size * 2) { if (it % 2 == 0) m[it / 2] else -m[it / 2] }
        val sum = FloatArray(span * 2)
        PassageMix.mix(stereo(a.copyOfRange(cut, cut + span)), 0, stereo(t.copyOfRange(0, span)), 0, sum, 0, span, 2, 0, span, law)
        val expected = a.copyOfRange(0, cut) + FloatArray(span) { sum[it * 2] * law.wire } + t.copyOfRange(span, t.size)
        assertEquals("$label: frames written", expected.size, run.r.frames)
        assertArrayEquals("$label: samples", expected, run.r.left(), EPS)
    }

    // ------------------------------------------------------------------------------------------------ the fade

    private fun assertFaded(label: String, run: Run, chosen: Int, entry: Long?) {
        assertEquals("$label: no start after a gap", emptyList<Long?>(), run.plays.toList())
        assertEquals("$label: the queue stands where the press put it", entry, run.r.qm.currentEntryId())
        assertEquals("$label: no second move", emptyList<Long>(), run.r.queue.handOvers)
        assertEquals(
            "$label: rows",
            listOf("start", "listened song 0", "start", "listened song $chosen", "completed ${100 + chosen}"),
            run.ledger.rows.toList(),
        )
        assertSkipped(label, samples(run.songs[0]), samples(run.songs[chosen]), run)
    }

    private fun three() = listOf(song(0, A), song(1, T), song(2, T))

    /** A choice made by the caller's own queue change [move]. */
    private fun fadesInto(label: String, chosen: Int, songs: List<SongSpec>, move: JoinRig.() -> Unit) {
        val run = Run(songs)
        var entry: Long? = null
        run.pressWhen { run.r.move(); entry = run.r.qm.currentEntryId() }
        run.play()
        assertFaded(label, run, chosen, entry)
    }

    /**
     * TA1: with a three-second skip length, Next blends into the next song from its first frame: the outgoing song up to
     *   a cut after the press, three seconds of the passage mix, the chosen song to its end, nothing held newer than the mix.
     * TA2: Next fades, with no gap and nothing of the old song after the blend.
     * TA3: local contract: the queue moves once, at the press; the song left has a listening row and no completion.
     * Breaks caught: a restart, a second advance at the boundary, newer held frames heard, a completion row.
     */
    @Test
    fun `next fades into the next song from its first frame`() {
        val run = Run(listOf(song(0, A), song(1, T)))
        run.pressBy { next() }
        run.play()
        assertFaded("next", run, 1, 1L)
    }

    /**
     * TA1: Previous, under repeat-all from the first entry, blends into the last.
     * TA2: Previous fades like Next.
     * TA3: as for Next.
     * Breaks caught: as for Next, on the Previous road.
     */
    @Test
    fun `previous fades into the previous song from its first frame`() {
        val run = Run(three(), repeat = RepeatMode.ALL)
        run.pressBy { previous() }
        // The repeated queue has no end: turned off once the mix is past.
        run.at({ run.r.join.mixEndFrame > 0 && run.r.frames > run.r.join.mixEndFrame }) { run.r.qm.setRepeatMode(RepeatMode.OFF) }
        run.play()
        assertFaded("previous", run, 2, 2L)
    }

    /**
     * TA1: a jump to a later entry, the queue change a tap makes, blends into that entry.
     * TA2: a tapped song fades in.
     * TA3: as for Next. That the service's tap reaches the skip is not exercised here.
     * Breaks caught: the entry between chosen or heard.
     */
    @Test
    fun `a jump in the queue fades into that entry`() = fadesInto("jump", 2, three()) { qm.jumpTo(2) }

    /**
     * TA1: a newly loaded queue blends into its start song.
     * TA2: starting a list while playing fades.
     * TA3: as for the jump.
     * Breaks caught: the new queue's fresh entry ids read as the old song gone, and a restart.
     */
    @Test
    fun `a new queue fades into its start song`() = fadesInto("new queue", 2, three()) { qm.loadTracks(listOf(request(2)), 0) }

    /**
     * TA1: removing the sounding entry blends into the one the queue moves to.
     * TA2: removing the playing song fades to the next.
     * TA3: as for the jump.
     * Breaks caught: a queue that has lost the heard entry read as a fault.
     */
    @Test
    fun `removing the sounding song fades into the next`() = fadesInto("removal", 1, listOf(song(0, A), song(1, T))) { qm.removeTrack(0) }

    /**
     * TA1: a move that leaves the queue on the sounding entry fades the song into its own opening.
     * TA2: restarting a song from the list blends it over itself.
     * TA3: local contract: the chosen song is told from the outgoing one by its record, not its entry.
     * Breaks caught: the same entry read as nothing to do, or as the outgoing song's end.
     */
    @Test
    fun `choosing the sounding song fades it into its own opening`() {
        val a = song(0, A)
        val run = Run(listOf(a, song(1, T)))
        run.pressWhen { run.r.qm.jumpTo(0) }
        run.at({ run.r.join.mixEndFrame > 0 }) { run.r.mayJoin = false }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertSkipped("itself", samples(a), samples(a), run)
    }

    /**
     * TA1: with a one-second crossfade and a three-second skip length, a song left to end blends over one second exactly,
     *   though three seconds and more were held on the way.
     * TA2: the two lengths stay their own: the longer skip length does not stretch a natural blend.
     * TA3: local contract: the held length falls to the crossfade's without a frame lost or repeated.
     * Breaks caught: the natural mix run at the skip's length, frames popped twice or dropped as the target falls.
     */
    @Test
    fun `a one second crossfade under a three second skip length loses nothing`() {
        val a = song(0, A)
        val b = song(1, T)
        val run = Run(listOf(a, b), fade = 1)
        var peak = 0
        run.r.beforeRead = { peak = maxOf(peak, run.r.crossfade.heldFrames) }
        run.play()
        assertTrue("three seconds were held, $peak", peak >= SPAN)
        assertEquals(RATE.toLong(), run.r.join.mixEndFrame - run.r.join.mixStartFrame)
        val x = samples(a)
        val y = samples(b)
        val law = PassageLaw.of(1f, 1f).withWireHeld()
        fun stereo(m: FloatArray) = FloatArray(m.size * 2) { if (it % 2 == 0) m[it / 2] else -m[it / 2] }
        val sum = FloatArray(RATE * 2)
        PassageMix.mix(stereo(x.copyOfRange(A - RATE, A)), 0, stereo(y.copyOfRange(0, RATE)), 0, sum, 0, RATE, 2, 0, RATE, law)
        val expected = x.copyOfRange(0, A - RATE) + FloatArray(RATE) { sum[it * 2] * law.wire } + y.copyOfRange(RATE, T)
        assertArrayEquals(expected, run.r.left(), EPS)
        assertEquals(listOf(1L), run.r.queue.handOvers)
    }

    // ------------------------------------------------------------------------------------------- without a press

    private fun joinsGapless(fade: Int, dst: Int = -1) {
        val songs = listOf(song(0, A), song(1, T))
        if (dst >= 0) {
            songs[dst].dsd = 2_822_400L to "DST"
            songs[dst].dst = true
        }
        val run = Run(songs, fade = fade)
        run.play()
        assertArrayEquals(samples(songs[0]) + samples(songs[1]), run.r.left(), 0f)
        assertEquals(listOf(1L), run.r.queue.handOvers)
    }

    /**
     * TA1: with a skip length and no crossfade, a song left to end joins the next bit for bit, the queue handed on once.
     * TA2: setting only a skip length leaves albums gapless.
     * TA3: local contract: the hold is emptied before the end.
     * Breaks caught: a held tail lost, repeated or blended at a natural join.
     */
    @Test
    fun `with only a skip length the join is gapless`() = joinsGapless(fade = 0)

    /**
     * TA1: the same with a crossfade set and a DST song going out.
     * TA2: DST songs join without a gap with a skip length set.
     * TA3: a pair that does not blend.
     * Breaks caught: as above.
     */
    @Test
    fun `a DST song going out is joined without a gap`() = joinsGapless(fade = 1, dst = 0)

    /**
     * TA1: the same with the DST song coming in.
     * TA2: as above.
     * TA3: as above.
     * Breaks caught: as above, where only the next song refuses the blend.
     */
    @Test
    fun `a DST song coming in is joined without a gap`() = joinsGapless(fade = 1, dst = 1)

    /**
     * TA1: with a skip length of zero nothing is held ahead, and a press is the stop, the move and the start of today.
     * TA2: a listener who never set a skip length hears what they heard before.
     * TA3: local contract: zero is off.
     * Breaks caught: a standing hold or a fade with the length at zero.
     */
    @Test
    fun `with no skip length a press is a stop and a start`() {
        val a = song(0, A)
        val run = Run(listOf(a, song(1, T)), skip = 0)
        var peak = 0
        run.r.beforeRead = { peak = maxOf(peak, run.r.crossfade.heldFrames) }
        run.pressWhen({ run.r.frames >= 100_000 }) { run.r.qm.advance() }
        run.play()
        assertEquals(0, peak)
        assertShortGap("off", a, run, 1L, restarts = 0)
    }

    // ---------------------------------------------------------------------------------------------- the one exit

    /** The chosen entry is started once after a gap, the old song is a plain prefix, and it did not finish. */
    private fun assertShortGap(label: String, a: SongSpec, run: Run, chosen: Long, unmixed: Boolean = true, restarts: Int = 1) {
        assertTrue("$label: the press was made", run.pressed)
        assertTrue("$label: the start was made", run.started.await(5, TimeUnit.SECONDS))
        Thread.sleep(200) // a second start would follow at once
        assertEquals("$label: one start, on the chosen entry", listOf<Long?>(chosen), run.plays.toList())
        assertEquals("$label: asked from frame 0", List(restarts) { 0L }, run.seeks.toList())
        assertEquals("$label: the queue moved once", chosen, run.r.qm.currentEntryId())
        assertEquals(emptyList<Long>(), run.r.queue.handOvers)
        val heard = run.r.left()
        if (unmixed) assertArrayEquals("$label: only the old song, unmixed", samples(a).copyOf(heard.size), heard, EPS)
        assertEquals("$label: no completion", false, run.ledger.rows.contains("completed 100"))
    }

    private val a = song(0, A)

    /**
     * TA1: a press before anything is held starts the chosen song after a gap.
     * TA2: a skip just after a start still arrives.
     * TA3: local contract: a press not admitted is the stop, move and start of before.
     * Breaks caught: a fade from nothing, silence, two starts.
     */
    @Test
    fun `a press with nothing held starts the chosen song`() {
        val run = Run(listOf(a, song(1, T)))
        run.pressWhen({ true }) { run.r.qm.advance() }
        run.play()
        assertShortGap("too soon", a, run, 1L, restarts = 0)
    }

    /**
     * TA1: the chosen song is refused at its build: one start of it after a gap.
     * TA2: a song that cannot be prepared is still the one that plays.
     * TA3: local contract: one exit for everything that is not the fade.
     * Breaks caught: the old song carrying on to its end, a second advance.
     */
    @Test
    fun `a refused choice starts after a gap`() {
        val run = Run(listOf(a, song(1, T)))
        run.r.beforeStage = { false }
        run.pressWhen { run.r.qm.advance() }
        run.play()
        assertShortGap("refused", a, run, 1L)
    }

    /**
     * TA1: a DST choice is started after a gap.
     * TA2: as above.
     * TA3: a pair that does not blend.
     * Breaks caught: a DST song faded in, or never started.
     */
    @Test
    fun `a DST choice starts after a gap`() {
        val run = Run(listOf(a, song(1, T).apply { dsd = 2_822_400L to "DST"; dst = true }))
        run.pressWhen { run.r.qm.advance() }
        run.play()
        assertShortGap("DST", a, run, 1L)
    }

    /**
     * TA1: the outgoing song ends before the chosen one is ready: it is heard to its end and the chosen one is started once.
     * TA2: a slow song is waited for under the old one, and never skipped past.
     * TA3: local contract: no timeout but the old song's end.
     * Breaks caught: the queue advanced again at the old song's end, a completion row, silence.
     */
    @Test
    fun `the old song ending first starts the choice`() {
        val run = Run(listOf(a, song(1, T)))
        val never = CountDownLatch(1)
        run.r.awaitStaging = false
        run.r.beforeStage = { never.await(8, TimeUnit.SECONDS); true }
        run.pressWhen { run.r.qm.advance() }
        run.play()
        assertShortGap("ended first", a, run, 1L)
        never.countDown()
        assertEquals("the old song was heard to its end", A, run.r.frames)
    }

    private fun exitsWhilePending(label: String, chosen: Long, unmixed: Boolean = true, act: Run.() -> Unit) {
        val run = Run(listOf(a, song(1, T), song(2, T)))
        run.pressWhen(then = act) { run.r.qm.advance() }
        run.play()
        assertShortGap(label, a, run, chosen, unmixed)
    }

    /**
     * TA1: a seek while the choice is pending starts the chosen song once.
     * TA2: seeking just after a skip does not leave the listener on the old song.
     * TA3: local contract: a seek takes the exit.
     * Breaks caught: a seek in the old song, the skip lost, two starts.
     */
    @Test
    fun `a seek while pending starts the choice`() = exitsWhilePending("seek", 1L) { call { seekTo(1_000L) } }

    /**
     * TA1: a settings rebuild while pending starts the chosen song once.
     * TA2: changing a setting just after a skip keeps the chosen song.
     * TA3: local contract: a rebuild takes the exit.
     * Breaks caught: the old song rebuilt, two starts.
     */
    @Test
    fun `a rebuild while pending starts the choice`() = exitsWhilePending("rebuild", 1L) { call { rebuildForConfigChange() } }

    /**
     * TA1: the chosen entry is removed while pending: the entry the queue then names is started once.
     * TA2: what the list shows as current is what plays.
     * TA3: local contract: a choice no longer current takes the exit.
     * Breaks caught: the removed song faded in, or silence.
     */
    @Test
    fun `removing the pending choice starts what the queue names`() =
        exitsWhilePending("removed", 2L, unmixed = false) { r.qm.removeTrack(1) }

    /**
     * TA1: a second press before the cut replaces the choice: the newer one is faded in from its first frame.
     * TA2: the last tap wins.
     * TA3: local contract: one pending skip.
     * Breaks caught: the first choice heard, the second press lost or turned into a gap.
     */
    @Test
    fun `a second press before the cut replaces the choice`() {
        val run = Run(three())
        val gate = CountDownLatch(1)
        run.r.beforeStage = { if (it.entryId == 1L) gate.await(3, TimeUnit.SECONDS); true }
        run.pressBy(then = { call { next() }; gate.countDown() }) { next() }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertSkipped("replaced", samples(run.songs[0]), samples(run.songs[2]), run)
    }

    /**
     * TA1: a press while the skip's own blend sounds starts the newer choice after a gap.
     * TA2: a tap during a blend is a short gap.
     * TA3: local contract: after the cut there is no second fade.
     * Breaks caught: a third song blended in, the press lost.
     */
    @Test
    fun `a press during the blend starts after a gap`() {
        val run = Run(three())
        run.pressBy { next() }
        run.at({ run.r.crossfade.state == PassageState.MIX }) { run.call { next() } }
        run.play()
        assertTrue(run.started.await(5, TimeUnit.SECONDS))
        assertEquals(listOf<Long?>(2L), run.plays.toList())
        assertEquals("no position is asked", emptyList<Long>(), run.seeks.toList())
        assertEquals(2L, run.r.qm.currentEntryId())
        assertEquals(emptyList<Long>(), run.r.queue.handOvers)
    }

    /**
     * TA1: a pause while the choice is pending keeps it: on resume it fades.
     * TA2: pause means pause, also just after a skip.
     * TA3: local contract: a pause only pauses. The pause goes through the pipeline.
     * Breaks caught: a pause that drops the choice or turns it into a restart.
     */
    @Test
    fun `a pause keeps the pending skip`() {
        val run = Run(listOf(a, song(1, T)))
        run.r.beforeStage = { Thread.sleep(300); true }
        run.pressWhen(then = {
            pipeline.pause()
            scope.launch { Thread.sleep(600); pipeline.resume() }
        }) { run.r.qm.advance() }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertSkipped("paused", samples(a), samples(run.songs[1]), run)
    }

    /**
     * TA1: a stop while the choice is pending is final: nothing is started afterwards.
     * TA2: stop means stop, also just after a skip.
     * TA3: local contract: the exit never runs over the listener's own stop.
     * Breaks caught: the chosen song starting by itself after a stop.
     */
    @Test
    fun `a stop ends the pending skip`() {
        val run = Run(listOf(a, song(1, T)))
        val gate = CountDownLatch(1)
        run.r.awaitStaging = false
        run.r.beforeStage = { gate.await(3, TimeUnit.SECONDS); true }
        run.pressWhen(then = {
            scope.launch(Dispatchers.IO) { pipeline.stop(); ended.countDown() }
            Thread.sleep(200) // the stop is asked for before the writing goes on
        }) { run.r.qm.advance() }
        run.play()
        gate.countDown()
        Thread.sleep(500)
        assertEquals("nothing is started after a stop", emptyList<Long?>(), run.plays.toList())
    }

    // ------------------------------------------------------------------------------------- the resampler and the beat

    /** A 24 kHz song into a 48 kHz session: heard as every frame twice. */
    private fun halfRate(n: Int, frames: Int) = SongSpec(frames, 24_000, value = song(n, frames).value)

    private fun doubled(s: SongSpec) = FloatArray(s.frames * 2) { s.value(it / 2) }

    /**
     * TA1: with a resampler that holds 10000 frames back, a skip loses none of the outgoing song up to the cut and the
     *   mix runs on from it.
     * TA2: a resampled song fades without a hole at the cut.
     * TA3: local contract: the frames the resampler still owes are held before the mix is armed.
     * Breaks caught: owed frames lost, written past the mix, or mixed out of order.
     */
    @Test
    fun `a skip under a resampler that owes frames loses none`() {
        val x = halfRate(0, A / 2)
        val y = halfRate(1, T / 2)
        val run = Run(listOf(x, y), kernelHold = 10_000)
        run.pressBy { next() }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertSkipped("owed", doubled(x), doubled(y), run)
    }

    /**
     * TA1: both songs carry a beat, 0.5 s at 0.1 s against 0.52 s at 0.2 s, the resampler owing frames. The old song
     *   plays on for the planned wait, then its frames, stretched by TempoStretch under the skip's plan, are mixed with the
     *   chosen song's opening.
     * TA2: a skip lands on the beat.
     * TA3: local contract: the other output path's wait, plan and stretch.
     * Breaks caught: no plan, the wait not served, the wrong position, the incoming song stretched.
     */
    @Test
    fun `a skip between songs with beats waits for the beat and stretches the old song`() {
        val out = BeatGrid(0.5, 0.1)
        val into = BeatGrid(0.52, 0.2)
        val beats = PassageBeats(out, into)
        val x = halfRate(0, A / 2)
        val y = halfRate(1, T / 2)
        val run = Run(
            listOf(x, y), kernelHold = 10_000,
            beats = HereticalSkipBeats(TempoGrid(out, out, 1e9, 1.0, emptyList()), into),
        )
        run.pressBy { next() }
        var planned = -1
        val before = run.r.beforeRead
        run.r.beforeRead = { n ->
            before(n)
            if (planned < 0 && run.r.crossfade.isCutting) planned = run.r.frames
        }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())

        val cut = run.r.join.mixStartFrame.toInt()
        val span = (run.r.join.mixEndFrame - cut).toInt()
        assertEquals("the mix's length", SPAN, span)
        assertTrue("the cut was planned", planned >= 0)
        val wait = cut - planned
        assertEquals(
            "the wait served is the one the beats ask for at $planned",
            PassageStretchPlan.skipWait(beats, RATE, 0, planned.toLong(), span.toLong(), 10L * SPAN, CHUNK), wait.toLong(),
        )
        val plan = LatchedStretchPlan().apply { latchSkip(span.toLong(), beats, RATE, 0, (cut - wait).toLong(), wait.toLong()) }
        val h = PassageStretchPlan.skipHeldFrames(span.toLong(), PassageStretchPlan.stretchOf(beats)).toInt()
        val a = doubled(x)
        val b = doubled(y)
        val tail = FloatArray(h * 2) { if (it % 2 == 0) a[cut + it / 2] else -a[cut + it / 2] }
        val stretched = FloatArray(span)
        TempoStretch(2, RATE).apply {
            begin(
                TempoSource { from, frames, buffer -> tail.copyInto(buffer, 0, from * 2, (from + frames) * 2) },
                h, span, plan.beatFrame, plan.beatPeriodFrames,
            )
            val block = FloatArray(CHUNK * 2)
            var at = 0
            while (at < span) {
                val n = minOf(CHUNK, span - at)
                render(block, n)
                for (i in 0 until n) stretched[at + i] = block[i * 2]
                at += n
            }
        }
        val law = PassageLaw.of(1f, 1f).withWireHeld()
        fun stereo(m: FloatArray) = FloatArray(m.size * 2) { if (it % 2 == 0) m[it / 2] else -m[it / 2] }
        val sum = FloatArray(span * 2)
        PassageMix.mix(stereo(stretched), 0, stereo(b.copyOfRange(0, span)), 0, sum, 0, span, 2, 0, span, law)
        val expected = a.copyOfRange(0, cut) + FloatArray(span) { sum[it * 2] * law.wire } + b.copyOfRange(span, b.size)
        assertEquals(expected.size, run.r.frames)
        assertArrayEquals(expected, run.r.left(), EPS)
    }

    // ------------------------------------------------------------------------------------------------- while pending

    /** Hold the chosen song's build back for [reads] reads after the press. */
    private fun Run.delayStaging(reads: Int) {
        val gate = CompletableDeferred<Unit>()
        r.awaitStaging = false
        r.beforeStage = { gate.await(); true }
        val before = r.beforeRead
        var left = reads
        r.beforeRead = { n ->
            before(n)
            if (pressed && left > 0 && --left == 0) {
                gate.complete(Unit)
                r.settle()
                r.awaitStaging = true
            }
        }
    }

    /**
     * TA1: a chosen song ready only ten reads after the press: the old song sounds on meanwhile, then they blend.
     * TA2: a slow song is waited for under the old one, then faded in.
     * TA3: local contract: no timeout.
     * Breaks caught: a gap, a give-up, the cut made before the song is ready.
     */
    @Test
    fun `a slow choice is waited for and then faded in`() {
        val run = Run(listOf(a, song(1, T)))
        run.delayStaging(10)
        run.pressBy { next() }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertTrue("the old song went on", run.r.join.mixStartFrame >= run.framesAtPress + 9 * CHUNK)
        assertSkipped("slow", samples(a), samples(run.songs[1]), run)
    }

    /**
     * TA1: a chosen song whose build throws is started once, from frame 0.
     * TA2: an unreadable song is still the one tried.
     * TA3: local contract: the one exit.
     * Breaks caught: the old song carrying on, the failure ending the session.
     */
    @Test
    fun `an unreadable choice starts after a gap`() {
        val run = Run(listOf(a, song(1, T)))
        run.r.beforeStage = { throw java.io.IOException("unreadable") }
        run.pressBy { next() }
        run.play()
        assertShortGap("unreadable", a, run, 1L)
    }

    /**
     * TA1: DSD above DSD128, chosen: started after a gap.
     * TA2: a DSD256 song is never faded in.
     * TA3: a pair that does not blend.
     * Breaks caught: the rate limit not applied to the chosen song.
     */
    @Test
    fun `a DSD256 choice starts after a gap`() {
        val run = Run(listOf(a, song(1, T).apply { dsd = 11_289_600L to "DSF" }))
        run.pressBy { next() }
        run.play()
        assertShortGap("DSD256", a, run, 1L)
    }

    /**
     * TA1: DSD above DSD128, sounding: a press is a stop and a start.
     * TA2: nothing is faded out of a DSD256 song.
     * TA3: as above.
     * Breaks caught: the rate limit not applied to the sounding song.
     */
    @Test
    fun `a press out of a DSD256 song starts the choice`() {
        val d = song(0, A).apply { dsd = 11_289_600L to "DSF" }
        val run = Run(listOf(d, song(1, T)))
        run.pressBy(due = { run.r.frames >= 200_000 }) { next() }
        run.play()
        assertShortGap("out of DSD256", d, run, 1L, restarts = 0)
    }

    /**
     * TA1: the level is halved while the choice is pending: the chosen song ends up at half level.
     * TA2: a loudness change just after a skip holds for the new song.
     * TA3: local contract: the change reaches the record being written. NOT exercised: the service's own level function
     *   by the stamp's song.
     * Breaks caught: the change dropped, or overwritten at the arm.
     */
    @Test
    fun `a level change while pending holds for the chosen song`() {
        val run = Run(listOf(a, song(1, T)))
        run.delayStaging(4)
        run.pressBy(then = {
            r.levelOverride = 0.5f
            r.session.updateGain(GainState(0.5f))
        }) { next() }
        run.play()
        assertEquals(emptyList<Long?>(), run.plays.toList())
        val cut = run.r.join.mixStartFrame.toInt()
        val heard = run.r.left()
        val old = samples(a)
        for (i in cut - CHUNK until cut) assertEquals("old at $i", old[i] * 0.5f, heard[i], EPS)
        val t = samples(run.songs[1])
        for (i in SPAN until T) assertEquals("chosen at $i", t[i] * 0.5f, heard[cut + i], EPS)
    }

    /**
     * TA1: a press while a natural blend is written and not yet heard starts the chosen song after a gap.
     * TA2: a tap in the last instant of a song goes to the tapped song.
     * TA3: local contract: a committed song closes the session to a skip.
     * Breaks caught: a second blend over an unheard one, the queue moved twice.
     */
    @Test
    fun `a press after a natural commit not yet heard starts the choice`() {
        val x = song(0, A)
        val run = Run(listOf(x, song(1, T)), fade = 1)
        run.r.lag = 12_000
        run.pressBy(due = { run.r.join.isUnheard }) { next() }
        run.play()
        assertShortGap("unheard", x, run, 1L, unmixed = false, restarts = 0)
    }

    /** The output fails at the first write after the press: the session ends in error and nothing is started. */
    private fun outputFailsWhilePending(error: Int, deviceGone: Boolean) {
        val run = Run(listOf(a, song(1, T)))
        if (deviceGone) {
            HereticalStreamingSession::class.java.getDeclaredField("deviceStillPresentFn")
                .apply { isAccessible = true }.set(run.r.session, { false })
        }
        run.r.awaitStaging = false
        val never = CompletableDeferred<Unit>()
        run.r.beforeStage = { never.await(); true }
        run.pressWhen(then = { ScriptedOutput.writeError = error }) { run.r.qm.advance() }
        run.play()
        Thread.sleep(300)
        assertTrue("the press was made", run.pressed)
        assertEquals(SessionOutcome.ERROR, run.r.session.terminalOutcome())
        assertEquals("nothing is started", emptyList<Long?>(), run.plays.toList())
        assertEquals(emptyList<Long>(), run.seeks.toList())
        assertEquals("the queue names the choice", 1L, run.r.qm.currentEntryId())
    }

    /**
     * TA1: a write fails while the choice is pending: the session ends in error, nothing is started, and the queue names
     *   the chosen song.
     * TA2: a broken output is reported, not played into again.
     * TA3: local contract: a lost output takes no exit.
     * Breaks caught: the chosen song started on a dead output.
     */
    @Test
    fun `a write failure while pending starts nothing`() =
        outputFailsWhilePending(android.media.AudioTrack.ERROR, deviceGone = false)

    /**
     * TA1: the same for a dead output whose device is gone, so it is not recovered.
     * TA2: unplugging during a skip does not start a song elsewhere.
     * TA3: as above.
     * Breaks caught: as above.
     */
    @Test
    fun `an output lost for good while pending starts nothing`() =
        outputFailsWhilePending(android.media.AudioTrack.ERROR_DEAD_OBJECT, deviceGone = true)

    /**
     * TA1: the output route is lost while the choice is pending: nothing starts, and the next play is of the chosen song
     *   from frame 0.
     * TA2: unplugging just after a skip resumes on the chosen song, from its start.
     * TA3: local contract: the position kept for the next play is 0, not the old song's.
     * Breaks caught: the old song's position applied to the chosen song.
     */
    @Test
    fun `route loss while pending keeps frame 0 for the choice`() {
        val run = Run(listOf(a, song(1, T)))
        run.r.awaitStaging = false
        val never = CompletableDeferred<Unit>()
        run.r.beforeStage = { never.await(); true }
        run.pressWhen(then = {
            scope.launch(Dispatchers.IO) { pipeline.pauseForRouteDisconnectToSpeaker(); ended.countDown() }
            Thread.sleep(200)
        }) { run.r.qm.advance() }
        run.play()
        Thread.sleep(300)
        assertEquals("nothing starts by itself", emptyList<Long?>(), run.plays.toList())
        val kept = HereticalPipeline::class.java.getDeclaredField("pendingRouteDisconnectSeekFrame")
            .apply { isAccessible = true }.get(run.pipeline)
        assertEquals("the position kept", 0L, kept)
        assertEquals(1L, run.r.qm.currentEntryId())
    }

    /**
     * TA1: a new queue is chosen as the finished session closes its decoder: it is not taken as a blend, and the chosen
     *   song is started once.
     * TA2: a tap in the last instant is never swallowed.
     * TA3: local contract: admission closes when the writing ends.
     * Breaks caught: a skip claimed by a session that will never serve it.
     */
    @Test
    fun `a press as the session closes starts the choice`() {
        val x = song(0, A)
        val run = Run(listOf(x))
        x.onClose = {
            if (!run.pressed) {
                run.pressed = true
                run.call { skip { run.r.qm.loadTracks(listOf(request(1)), 0) } }
            }
        }
        run.play()
        assertTrue(run.started.await(5, TimeUnit.SECONDS))
        assertEquals(1, run.plays.size)
        assertEquals(run.r.qm.currentEntryId(), run.plays.single())
        assertEquals(101L, run.r.qm.currentTrack()?.id)
        assertEquals(A, run.r.frames)
    }

    // ------------------------------------------------------------------------------------------------- what is shown

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
        .let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun <X> allocate(type: Class<X>): X = type.cast(unsafe.allocateInstance(type))!!

    private fun set(owner: Class<*>, instance: Any, name: String, value: Any?) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(instance, value)

    /** The queue view the service would publish now. */
    private fun viewOf(service: PlaybackService): QueueSnapshot =
        PlaybackService::class.java.getDeclaredMethod("heldWhileSkipping", QueueSnapshot::class.java)
            .apply { isAccessible = true }
            .invoke(service, service.currentSharedQueueSnapshot()!!) as QueueSnapshot

    /** The queue view as list, marked row and marked song. */
    private fun QueueSnapshot.face() = Triple(displayOrder.map { it.entryId }, currentDisplayIndex, currentTrack?.displayName)

    /** Press with [move], a change that takes the heard song out of the list, and follow the view until it is heard. */
    private fun holdsTheOldList(move: PlaybackService.() -> Unit) {
        val run = Run(three())
        val service = service(run)
        var old: Any? = null
        var held: Any? = null
        var after: Any? = null
        var real: Any? = null
        run.delayStaging(4)
        run.at(run::held) {
            old = viewOf(service).face()
            run.pressed = true
            service.move()
            held = viewOf(service).face()
        }
        run.at({ run.r.join.mixEndFrame > 0 && run.r.frames > run.r.join.mixEndFrame }) {
            after = viewOf(service).face()
            real = service.currentSharedQueueSnapshot()!!.face()
            run.r.mayJoin = false
        }
        run.play()
        assertTrue("pressed", run.pressed)
        assertEquals("kept whole until heard", old, held)
        assertTrue("the chosen song was heard", real != null)
        assertEquals("then the real list", real, after)
    }

    /**
     * TA1: the sounding entry removed: the view published during the pending skip is the old one whole, list, marked row
     *   and song; once the chosen song is heard it is the real queue.
     * TA2: the player never goes blank while the old song is still heard.
     * TA3: local contract: the service's own view function. A marked row of -1 would differ from the old view.
     * Breaks caught: no row marked, or the new list shown early.
     */
    @Test
    fun `removing the heard song holds the old list until the chosen one is heard`() =
        holdsTheOldList { requestRemoveFromQueueByEntryId(0L) }

    /**
     * TA1: the same for a new queue.
     * TA2: as above.
     * TA3: as above.
     * Breaks caught: as above.
     */
    @Test
    fun `a new queue holds the old list until its start song is heard`() =
        holdsTheOldList { requestStartQueuePlayback(listOf(request(2)), 0) }

    /**
     * TA1: with the old list held after the sounding entry's removal, acts addressed by the rows of that list reach the
     *   same entry in the real queue: index removal and tap on the gone entry do nothing; index removal and tap on
     *   others act on them, though their real positions differ.
     * TA2: what the finger touches is what changes.
     * TA3: local contract: rows resolved by entry id through the list shown.
     * Breaks caught: the row number applied to the real queue, or a gone row acting on its neighbour.
     */
    @Test
    fun `acts on the held list reach the same entry`() {
        val run = Run(listOf(song(0, A), song(1, T), song(2, T), song(3, T), song(4, T)))
        val service = service(run)
        val seen = ArrayList<Pair<List<Long>, Long?>>()
        var old: Any? = null
        var held: Any? = null
        fun note() {
            seen += service.currentSharedQueueSnapshot()!!.displayOrder.map { it.entryId } to run.r.qm.currentEntryId()
        }
        run.delayStaging(4)
        run.at(run::held) {
            old = viewOf(service).face()
            run.pressed = true
            service.requestRemoveFromQueueByEntryId(0L)
            viewOf(service)
            service.requestRemoveFromQueue(0) // the gone entry's row
            note()
            service.requestJumpToQueueIndex(0)
            note()
            service.requestRemoveFromQueue(2) // the third song's row
            viewOf(service)
            note()
            service.requestJumpToQueueIndex(3) // the fourth song's row
            note()
            held = viewOf(service).face()
        }
        run.at({ run.r.join.mixEndFrame > 0 }) { run.r.mayJoin = false }
        run.play()
        assertTrue("pressed", run.pressed)
        assertEquals(
            listOf(
                listOf(1L, 2L, 3L, 4L) to 1L,
                listOf(1L, 2L, 3L, 4L) to 1L,
                listOf(1L, 3L, 4L) to 1L,
                listOf(1L, 3L, 4L) to 3L,
            ),
            seen,
        )
        assertEquals("the list stays as it was", old, held)
        assertEquals("the tapped song is the one faded to", "song 3", run.r.session.heard.record.diagnostics.sourceFormatLabel)
    }

    /**
     * TA1: with the old list held after the sounding entry's removal, dragging its rows moves nothing in the real queue,
     *   whether one move or several.
     * TA2: a drag on a list that cannot change does not scramble the queue behind it.
     * TA3: local contract: a held list takes no drag.
     * Breaks caught: the moves applied to a queue the listener cannot see.
     */
    @Test
    fun `a drag on the held list does nothing`() {
        val run = Run(listOf(song(0, A), song(1, T), song(2, T), song(3, T), song(4, T)))
        val service = service(run)
        var real: List<Long> = emptyList()
        run.delayStaging(4)
        run.at(run::held) {
            viewOf(service)
            run.pressed = true
            service.requestRemoveFromQueueByEntryId(0L)
            viewOf(service)
            service.requestMoveQueueEntry(4, 3)
            service.requestMoveQueueEntry(3, 2)
            service.requestMoveQueueEntry(2, 4)
            real = service.currentSharedQueueSnapshot()!!.displayOrder.map { it.entryId }
        }
        run.at({ run.r.join.mixEndFrame > 0 }) { run.r.mayJoin = false }
        run.play()
        assertTrue("pressed", run.pressed)
        assertEquals(listOf(1L, 2L, 3L, 4L), real)
    }

    /**
     * TA1: during a pending skip the heard entry is dragged from the first row to the last: the view shows the new order
     *   at once, with that entry still marked and named.
     * TA2: the list follows the finger; the now-playing song follows the ear.
     * TA3: local contract: a list still holding the heard song is published as built, marked at its new row.
     * Breaks caught: the old order left up, or the mark left on the old row.
     */
    @Test
    fun `a change that keeps the heard song shows at once with it marked`() {
        val run = Run(three())
        val service = service(run)
        var shown: Any? = null
        run.delayStaging(4)
        run.at(run::held) {
            viewOf(service)
            run.pressed = true
            run.call { next() }
            viewOf(service)
            service.requestMoveQueueEntry(0, 2)
            shown = viewOf(service).face()
        }
        run.play()
        assertTrue("pressed", run.pressed)
        assertEquals(Triple(listOf(1L, 2L, 0L), 2, "song 0"), shown)
    }

    /** The service over [run]'s pipeline and queue, allocated without its constructor, a skip length set. */
    private fun service(run: Run): PlaybackService {
        val bridge = allocate(QueueEventBridge::class.java)
        set(QueueEventBridge::class.java, bridge, "queueManager", run.r.qm)
        set(QueueEventBridge::class.java, bridge, "queueLock", Any())
        set(QueueEventBridge::class.java, bridge, "getLaneShuffle", { null })
        val engine = allocate(PlaybackEngine::class.java)
        set(PlaybackEngine::class.java, engine, "queueEventBridge", bridge)
        set(PlaybackEngine::class.java, engine, "skipSecondsLive", S)
        val service = allocate(PlaybackService::class.java)
        set(PlaybackService::class.java, service, "engine", engine)
        set(PlaybackService::class.java, service, "hereticalPipeline", run.pipeline)
        set(PlaybackService::class.java, service, "serviceScope", CoroutineScope(Dispatchers.Unconfined))
        set(PlaybackService::class.java, service, "_activePipeline", MutableStateFlow<PlaybackController>(run.pipeline))
        set(PlaybackService::class.java, service, "queueViewSignals", MutableSharedFlow<Unit>(extraBufferCapacity = 16))
        val heretical = Class.forName("com.voxmachinaaudio.player.service.PlaybackService\$OutputOwner\$Heretical")
            .getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        set(PlaybackService::class.java, service, "outputOwner", heretical)
        set(PlaybackService::class.java, service, "queueViewRevision", java.util.concurrent.atomic.AtomicLong())
        return service
    }

    private fun serviceFades(label: String, chosen: Int, songs: List<SongSpec>, act: PlaybackService.() -> Unit) {
        val run = Run(songs)
        val service = service(run)
        var entry: Long? = null
        run.at(run::held) {
            run.pressed = true
            run.heldAtPress = run.r.crossfade.heldFrames
            run.framesAtPress = run.r.frames
            service.act()
            entry = run.r.qm.currentEntryId()
        }
        run.play()
        assertFaded(label, run, chosen, entry)
    }

    /**
     * TA1: the service's tap on a later row fades into that song.
     * TA2: a tapped song fades in.
     * TA3: local contract: the tap reaches the skip.
     * Breaks caught: the tap still stopping and starting.
     */
    @Test
    fun `the service's tap fades`() = serviceFades("tap", 2, three()) { requestJumpToQueueIndex(2) }

    /**
     * TA1: the service's start of a new queue fades into its start song.
     * TA2: starting a list while playing fades.
     * TA3: local contract: the new queue reaches the skip.
     * Breaks caught: as above.
     */
    @Test
    fun `the service's new queue fades`() = serviceFades("new queue", 2, three()) { requestStartQueuePlayback(listOf(request(2)), 0) }

    /**
     * TA1: the service's removal of the sounding entry fades into the next.
     * TA2: removing the playing song fades.
     * TA3: local contract: the removal reaches the skip.
     * Breaks caught: the removal still stopping and starting.
     */
    @Test
    fun `the service's removal of the sounding entry fades`() =
        serviceFades("remove entry", 1, listOf(song(0, A), song(1, T))) { requestRemoveFromQueueByEntryId(0L) }

    /**
     * TA1: between the press and the cut the published queue view keeps the old song current; a queue edit then shows the
     *   new list with the old song still current; the media state keeps the old title. Once heard, both show the new song.
     * TA2: the screen and the lock screen change when the ear does.
     * TA3: local contract: the service's own view function and the projection the manager polls.
     * Breaks caught: title or current row moving at the press, an edit hidden, the view never following.
     */
    @Test
    fun `what is shown stays on the old song until the chosen one is heard`() {
        val run = Run(three())
        val service = service(run)
        val view = PlaybackService::class.java.getDeclaredMethod("heldWhileSkipping", QueueSnapshot::class.java)
            .apply { isAccessible = true }
        fun shown() = view.invoke(service, service.currentSharedQueueSnapshot()!!) as QueueSnapshot
        fun QueueSnapshot.current() = displayOrder[currentDisplayIndex].entryId
        val projection = HereticalLifecycleManager::class.java.getDeclaredField("mediaSyncProjection")
            .apply { isAccessible = true }.get(run.manager) as HereticalMediaSyncProjection
        run.delayStaging(6)
        run.at(run::held) {
            Thread.sleep(400)
            assertEquals(0L, shown().current())
            assertEquals("song 0", projection.state.value.title)
            run.pressed = true
            run.r.qm.let { qm -> run.call { skip { qm.advance() } } }
            Thread.sleep(400)
            val pending = shown()
            assertEquals("current at the press", 0L, pending.current())
            assertEquals("song 0", pending.currentTrack?.displayName)
            assertEquals("title at the press", "song 0", projection.state.value.title)
            run.r.qm.removeTrack(2)
            val edited = shown()
            assertEquals("the edit is shown", listOf(0L, 1L), edited.displayOrder.map { it.entryId })
            assertEquals(0L, edited.current())
        }
        run.at({ run.r.join.mixEndFrame > 0 && run.r.frames > run.r.join.mixEndFrame }) {
            Thread.sleep(400)
            assertEquals("current once heard", 1L, shown().current())
            assertEquals("song 1", projection.state.value.title)
        }
        run.play()
        assertTrue("the press was made", run.pressed)
        assertEquals(emptyList<Long?>(), run.plays.toList())
    }

    /**
     * TA1: with only a skip length set, the next entry removed one second before the end: nothing restarts, and the first
     *   song joins the third bit for bit.
     * TA2: editing the queue in a song's last seconds does not restart it.
     * TA3: local contract: the held tail is let go before the end, so nothing is committed early.
     * Breaks caught: the next song committed while seconds are still held, and a restart at the edit.
     */
    @Test
    fun `an edit in the last second with only a skip length restarts nothing`() {
        val run = Run(three(), fade = 0)
        var removed = false
        run.at({ run.r.frames >= A - RATE }) { run.r.qm.removeTrack(1); removed = true }
        run.play()
        assertTrue("removed", removed)
        assertEquals(emptyList<Long>(), run.seeks.toList())
        assertArrayEquals(samples(run.songs[0]) + samples(run.songs[2]), run.r.left(), 0f)
    }

    // ------------------------------------------------------------------------------------------- presses not blended

    /**
     * TA1: Next, a pause while the chosen song is being built, Next again: the third song is started once from frame 0,
     *   playing, no skip is pending, and the queue view shows it at once.
     * TA2: skipping twice, the second time from pause, arrives at the second choice and plays it.
     * TA3: local contract: a paused session takes no skip, a pending one included.
     * Breaks caught: the second press taken as a new target under the pause, the start left paused, the old song still shown.
     */
    @Test
    fun `a second press while paused starts its song and shows it`() {
        val run = Run(three())
        val service = service(run)
        val never = CompletableDeferred<Unit>()
        run.r.awaitStaging = false
        run.r.beforeStage = { never.await(); true }
        var paused: Any? = null
        var pending: Boolean? = null
        var shownEntry: Long? = null
        run.onStart = {
            paused = HereticalLifecycleManager::class.java.getDeclaredField("pauseNextSession")
                .apply { isAccessible = true }.get(run.manager)
            pending = run.pipeline.isSkipPending
            val shown = viewOf(service)
            shownEntry = shown.displayOrder[shown.currentDisplayIndex].entryId
        }
        run.at(run::held) {
            viewOf(service)
            run.pressed = true
            run.call { next() }
            run.pipeline.pause()
            run.call { next() }
        }
        run.play()
        assertTrue(run.started.await(5, TimeUnit.SECONDS))
        assertEquals("one start, of the third song", listOf<Long?>(2L), run.plays.toList())
        assertEquals("the queue moved twice in all", 2L, run.r.qm.currentEntryId())
        assertEquals("no position asked", emptyList<Long>(), run.seeks.toList())
        assertEquals("starts playing", false, paused)
        assertEquals("nothing pending", false, pending)
        assertEquals("shown", 2L, shownEntry)
    }

    /** A press with nothing yet held, and the queue's entry as the old session ends. */
    private fun unadmitted(chosen: Long, atClose: Long, press: Run.(PlaybackService) -> Unit) {
        val run = Run(three())
        val service = service(run)
        var named: Long? = null
        run.ledger.onListened = { if (named == null) named = run.r.qm.currentEntryId() }
        run.at({ true }) {
            run.pressed = true
            run.press(service)
        }
        run.play()
        assertTrue(run.started.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals("the entry named as the old session ends", atClose, named)
        assertEquals("one start", listOf<Long?>(chosen), run.plays.toList())
        assertEquals("never moved twice", chosen, run.r.qm.currentEntryId())
    }

    /**
     * TA1: a tap on a later row that is not blended moves the queue before the old session is stopped.
     * TA2: a tap lands on the tapped row.
     * TA3: local contract: the caller's order at HEAD, move then stop then play.
     * Breaks caught: the move made after the stop, or made twice.
     */
    @Test
    fun `an unblended tap moves the queue before the stop`() = unadmitted(2L, 2L) { it.requestJumpToQueueIndex(2) }

    /**
     * TA1: the same for a new queue: its start entry is named as the old session ends.
     * TA2: starting a list lands on its start song.
     * TA3: as above.
     * Breaks caught: as above.
     */
    @Test
    fun `an unblended new queue is loaded before the stop`() =
        unadmitted(3L, 3L) { it.requestStartQueuePlayback(listOf(request(2)), 0) }

    /**
     * TA1: the same for the removal of the sounding entry.
     * TA2: removing the playing song lands on the next, not the one after.
     * TA3: as above.
     * Breaks caught: as above.
     */
    @Test
    fun `an unblended removal is made before the stop`() = unadmitted(1L, 1L) { it.requestRemoveFromQueueByEntryId(0L) }

    /**
     * TA1: Next that is not blended stops first: the old entry is still named as its session ends, then the queue moves once.
     * TA2: Next at a song's end never passes over a song.
     * TA3: local contract: Next's order at HEAD, stop then move then play.
     * Breaks caught: the queue moved while the old session can still advance it.
     */
    @Test
    fun `an unblended next stops before it moves`() = unadmitted(1L, 0L) { call { next() } }

    // ------------------------------------------------------------------------------------- lengths, and a failed cut

    /**
     * TA1: crossfade 1 s, skip 3 s: a press after the held length has fallen to the crossfade's, the chosen song ready
     *   sixteen reads later, blends over more than one second.
     * TA2: a skip just before a natural blend still gets its own length, as far as it can be refilled.
     * TA3: local contract: the hold refills while the choice is built.
     * Breaks caught: the skip's fade left at the crossfade's length.
     */
    @Test
    fun `a press on a shrunk hold refills it and fades longer than the crossfade`() {
        val run = Run(listOf(a, song(1, T)), fade = 1)
        var peak = 0
        val before = run.r.beforeRead
        run.r.beforeRead = { n -> before(n); peak = maxOf(peak, run.r.crossfade.heldFrames) }
        // Builds are waited for up to the press, so the natural blend is engaged; the press's own build is held back.
        val gate = CompletableDeferred<Unit>()
        run.r.beforeStage = { if (run.pressed) gate.await(); true }
        var left = 16
        val counted = run.r.beforeRead
        run.r.beforeRead = { n ->
            counted(n)
            if (run.pressed && left > 0 && --left == 0) {
                gate.complete(Unit)
                run.r.settle()
                run.r.awaitStaging = true
            }
        }
        run.pressBy(
            due = { peak > SPAN && run.r.crossfade.heldFrames <= RATE + CHUNK },
            then = { r.awaitStaging = false },
        ) { next() }
        run.play()
        assertTrue("the press was made", run.pressed)
        assertTrue("held ${run.heldAtPress} at the press", run.heldAtPress <= RATE + CHUNK)
        assertEquals(emptyList<Long?>(), run.plays.toList())
        val span = run.r.join.mixEndFrame - run.r.join.mixStartFrame
        assertTrue("faded over $span", span > RATE + CHUNK && span <= SPAN)
    }

    /**
     * TA1: a skip length of 0 raised to 3 s during the first song: that song joins the next bit for bit, and a press
     *   during the second blends over three seconds.
     * TA2: the slider works from the next song.
     * TA3: local contract: the standing ring is made at the next song's build.
     * Breaks caught: no ring until a new session.
     */
    @Test
    fun `a skip length raised mid-song works from the next song`() {
        val songs = listOf(song(0, A / 2), song(1, A), song(2, T))
        val run = Run(songs, skip = 0)
        run.at({ run.r.frames >= 40_000 }) { run.r.skipSeconds = S }
        run.pressBy(due = { run.r.join.heardEntryId == 1L && run.held() }) { next() }
        run.play()
        assertTrue("the press was made", run.pressed)
        assertEquals(emptyList<Long?>(), run.plays.toList())
        assertEquals(SPAN.toLong(), run.r.join.mixEndFrame - run.r.join.mixStartFrame)
        assertArrayEquals("the first join", samples(songs[0]), run.r.left().copyOf(A / 2), EPS)
    }

    /**
     * TA1: a skip length raised while a one-second natural blend's tail is held: the blend comes out sample for sample.
     * TA2: moving the slider during a song's end costs no audio.
     * TA3: local contract: a ring holding audio is never replaced.
     * Breaks caught: held frames lost or replaced by silence.
     */
    @Test
    fun `raising the skip length replaces no ring that holds audio`() {
        val x = song(0, A / 2)
        val y = song(1, T)
        val run = Run(listOf(x, y), skip = 0, fade = 1)
        var raised = false
        run.at({ run.r.crossfade.heldFrames > CHUNK }) { run.r.skipSeconds = S; raised = true }
        run.play()
        assertTrue("raised while held", raised)
        val xs = samples(x)
        val ys = samples(y)
        val law = PassageLaw.of(1f, 1f).withWireHeld()
        fun stereo(m: FloatArray) = FloatArray(m.size * 2) { if (it % 2 == 0) m[it / 2] else -m[it / 2] }
        val sum = FloatArray(RATE * 2)
        PassageMix.mix(stereo(xs.copyOfRange(xs.size - RATE, xs.size)), 0, stereo(ys.copyOfRange(0, RATE)), 0, sum, 0, RATE, 2, 0, RATE, law)
        val expected = xs.copyOfRange(0, xs.size - RATE) + FloatArray(RATE) { sum[it * 2] * law.wire } + ys.copyOfRange(RATE, T)
        assertArrayEquals(expected, run.r.left(), EPS)
    }

    /**
     * TA1: the chosen song is refused at the commit: the writing ends that turn and the chosen song is started once.
     * TA2: a skip that fails at the last instant arrives after a gap, and Stop is never kept waiting.
     * TA3: local contract: a refused commit leaves the cut's read loop.
     * Breaks caught: the pacing thread spinning on a chain that has been ended.
     */
    @Test
    fun `a refused commit ends the turn and starts the choice`() {
        val run = Run(listOf(a, song(1, T)))
        run.pressBy { next() }
        run.at({ run.r.crossfade.isCutting }) { run.r.mayJoin = false }
        run.play()
        assertShortGap("refused at the commit", a, run, 1L)
    }

    /**
     * TA1: the chosen song gives nothing after its first chunk, before it is heard: it is started once from frame 0.
     * TA2: a chosen song that stalls is tried again, never silence.
     * TA3: local contract: a starved choice takes the exit. The stall is at the decoder edge.
     * Breaks caught: silence, the old song counted as finished, the queue advanced again.
     */
    @Test
    fun `a choice that starves after the cut is started again`() {
        val run = Run(listOf(a, song(1, T)))
        run.r.lag = 100_000
        run.pressBy { next() }
        run.at({ run.r.crossfade.isCutting }) { run.r.decoders.getValue(1).last().stalled = { true } }
        run.play()
        assertShortGap("starved", a, run, 1L, unmixed = false)
    }
    // -------------------------------------------------------------------------------------- a decoder that fails

    /** Song 0 whose decoder throws on the first read after [failing] answers true; [decoded] counts what it gave. */
    private inner class Faulty(private val run: () -> Run) {
        var decoded = 0
        @Volatile var failing: () -> Boolean = { decoded >= 400_000 }
        private val tone = song(0, A).value
        val spec = SongSpec(A) { i -> decoded = maxOf(decoded, i + 1); tone(i) }
        fun arm() {
            run().r.decoders.getValue(0).first().stalled = { if (failing()) throw java.io.IOException("decode") else false }
        }
        fun frames() = FloatArray(decoded) { tone(it) }
    }

    /**
     * TA1: the sounding song's decoder throws with seconds held ahead: every frame decoded before it is written, then the
     *   session ends in error.
     * TA2: a damaged file plays to the damage, as with no skip length set.
     * TA3: local contract: the fault waits for the held frames. The fault is at the decoder edge.
     * Breaks caught: the held seconds lost with the exception, or the error swallowed.
     */
    @Test
    fun `a decoder fault loses none of what was decoded`() {
        lateinit var run: Run
        val faulty = Faulty { run }
        run = Run(listOf(faulty.spec, song(1, T)))
        faulty.arm()
        var peak = 0
        run.r.beforeRead = { peak = maxOf(peak, run.r.crossfade.heldFrames) }
        run.play()
        assertTrue("seconds were held, $peak", peak >= SPAN)
        assertEquals(SessionOutcome.ERROR, run.r.session.terminalOutcome())
        assertArrayEquals(faulty.frames(), run.r.left(), EPS)
    }

    /**
     * TA1: the same fault while a choice is pending: the chosen song is started once from frame 0.
     * TA2: a skip away from a damaged song arrives.
     * TA3: local contract: a pending skip takes the exit.
     * Breaks caught: the session ending in error with the choice never started.
     */
    @Test
    fun `a decoder fault while pending starts the choice`() {
        lateinit var run: Run
        val faulty = Faulty { run }
        faulty.failing = { false }
        run = Run(listOf(faulty.spec, song(1, T)))
        faulty.arm()
        val never = CompletableDeferred<Unit>()
        run.r.awaitStaging = false
        run.r.beforeStage = { never.await(); true }
        run.pressWhen(then = { faulty.failing = { true } }) { run.r.qm.advance() }
        run.play()
        assertShortGap("decoder fault", faulty.spec, run, 1L)
    }

    // ---------------------------------------------------------------------------------------- a stream that is cut

    private val cutAt = 400_000

    /**
     * A two-song run with no skip length whose first song's stream is cut after [cutAt] frames: the decoder gives them and
     * then the typed failure. The declared length ends shortly after, so the next song is staged before the cut and, with
     * a transition, the fade has not yet begun.
     */
    private fun cutRun(fade: Int): Pair<Run, SongSpec> {
        val cut = song(0, cutAt).also { it.declaredFrames = cutAt + if (fade == 0) RATE * 3 / 2 else RATE * 3; it.cut = ::cutFailure }
        return Run(listOf(cut, song(1, T)), skip = 0, fade = fade) to cut
    }

    private fun assertEndedCut(label: String, run: Run, cut: SongSpec) {
        assertTrue("$label: the next song was staged", run.r.decoders[1].orEmpty().isNotEmpty())
        assertEquals("$label: outcome", SessionOutcome.ERROR, run.r.session.terminalOutcome())
        assertEquals("$label: the notice", CUT_SENTENCE, run.r.session.lastError())
        assertArrayEquals("$label: every frame before the cut, once, and nothing after", samples(cut), run.r.left(), EPS)
        assertEquals("$label: the queue stays", 0L, run.r.qm.currentEntryId())
        assertTrue("$label: no hand-over", run.r.queue.handOvers.isEmpty())
        assertTrue("$label: no completion row, ${run.ledger.rows}", run.ledger.rows.none { it.startsWith("completed") })
    }

    /**
     * TA1: the stream is cut with the next song staged for a gapless join: every frame before the cut is written, the
     *   session ends ERROR with the sentence, and the next song neither sounds nor becomes the queue's.
     * TA2: a lost connection says so and stays on the song, rather than moving on as if it had finished.
     * TA3: local contract: a cut is a fault of the sounding song, never its end. The fault is at the decoder edge.
     * Breaks caught: the cut read as completion, an advance, or a join into the next song.
     */
    @Test
    fun `a cut stream ends in error and does not advance`() {
        val (run, cut) = cutRun(fade = 0)
        run.play()
        assertEndedCut("gapless", run, cut)
    }

    /**
     * TA1: the same cut with a two second transition: nothing of the next song is blended into what was held.
     * TA2: no fade into the next song out of a dropped connection.
     * TA3: local contract: no blend follows a cut.
     * Breaks caught: the held tail mixed with the next song.
     */
    @Test
    fun `a cut stream is not blended into the next song`() {
        val (run, cut) = cutRun(fade = 2)
        run.play()
        assertEndedCut("crossfade", run, cut)
    }

    /**
     * TA1: the stream is cut while a skip is waiting for its song: the chosen song is started once from frame 0.
     * TA2: a skip away from a stream that just dropped arrives.
     * TA3: local contract: a pending skip takes the exit.
     * Breaks caught: the session ending in error with the choice never started.
     */
    @Test
    fun `a cut while a skip is pending starts the choice`() {
        val a = song(0, A)
        val run = Run(listOf(a, song(1, T)))
        var failing = false
        run.r.decoders.getValue(0).first().stalled = { if (failing) throw cutFailure() else false }
        val never = CompletableDeferred<Unit>()
        run.r.awaitStaging = false
        run.r.beforeStage = { never.await(); true }
        run.pressWhen(then = { failing = true }) { run.r.qm.advance() }
        run.play()
        assertShortGap("cut", a, run, 1L)
    }

    // ------------------------------------------------------------------------------------------ the filter readout

    /**
     * Change the filter at the first read where [due] holds. Returns the frame the change took effect at (written plus
     * held) and the frames written when the readout first named it.
     */
    private fun filterChange(skip: Int, due: Run.() -> Boolean): Pair<Int, Int> {
        val x = halfRate(0, A / 2)
        val run = Run(listOf(x), skip = skip)
        fun field(o: Any, name: String) = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)!!
        // The factory's own hook, which the pipeline wired, on the rig's resampler.
        @Suppress("UNCHECKED_CAST")
        val hook = field(field(run.pipeline, "sessionFactory"), "onFilterModeApplied") as (ResamplerFilterMode, Int) -> Unit
        var tookEffect = -1
        var named = -1
        // As the factory builds a session: it holds its resampler.
        HereticalStreamingSession::class.java.getDeclaredField("resampler")
            .apply { isAccessible = true }.set(run.r.session, run.r.resampler)
        run.r.resampler.onFilterModeApplied = hook
        // The session wraps the hook as it starts; the frame the change takes effect at is read outside that wrapper.
        run.at({ true }) {
            val inner = run.r.resampler.onFilterModeApplied!!
            run.r.resampler.onFilterModeApplied = { mode, rate ->
                tookEffect = run.r.frames + run.r.crossfade.heldUnmixed
                inner(mode, rate)
            }
        }
        @Suppress("UNCHECKED_CAST")
        val readout = field(run.pipeline, "_diagnostics") as MutableStateFlow<HereticalDiagnostics?>
        run.at({ run.due() }) { run.r.resampler.offerFilterMode(ResamplerFilterMode.BRICKWALL) }
        val before = run.r.beforeRead
        run.r.beforeRead = { n ->
            before(n)
            if (named < 0 && readout.value?.snapshot?.resamplerFilterMode == ResamplerFilterMode.BRICKWALL) named = run.r.frames
        }
        run.play()
        assertTrue("the change took effect", tookEffect >= 0)
        assertTrue("the readout named it", named >= 0)
        return tookEffect to named
    }

    /**
     * TA1: with seconds held between the resampler and the output, a filter change is named only when the play head reaches
     *   the first frame made with it.
     * TA2: the card names the filter being heard.
     * TA3: local contract: the pipeline's own callback and readout; the head is the output's.
     * Breaks caught: the new filter named seconds before it sounds.
     */
    @Test
    fun `the filter readout changes when the change is heard`() {
        val (tookEffect, named) = filterChange(S) { held() }
        assertTrue("named at $named, heard from $tookEffect", named >= tookEffect - CHUNK && named <= tookEffect + 2 * CHUNK)
    }

    /**
     * TA1: with no skip length, nothing held, the readout names the new filter by the next read.
     * TA2: as before for a listener who never set a skip length.
     * TA3: as above.
     * Breaks caught: the readout delayed, or never changed, with nothing held.
     */
    @Test
    fun `with nothing held the filter readout changes at once`() {
        val (tookEffect, named) = filterChange(0) { r.frames >= 100_000 }
        assertTrue("named at $named, applied at $tookEffect", named - tookEffect in 0..CHUNK)
    }
}
