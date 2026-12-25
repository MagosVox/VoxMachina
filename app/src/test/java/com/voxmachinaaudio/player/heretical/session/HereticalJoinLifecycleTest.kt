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

import kotlinx.coroutines.joinAll
import kotlinx.coroutines.Job
import com.voxmachinaaudio.player.heretical.HereticalController
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter
import com.voxmachinaaudio.player.heretical.PenitentGrantState
import com.voxmachinaaudio.player.heretical.WaywardCredit
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A joined session under the real [HereticalLifecycleManager]: the listening rows of each song heard, and every act of the
 * listener that lands after the next song was handed over and before it is heard: the queue still stands on the heard song. See [JoinRig] for the seams. Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedAudioTrack::class])
class HereticalJoinLifecycleTest {

    private val scope = CoroutineScope(SupervisorJob())
    private val rigs = ArrayList<JoinRig>()

    @After
    fun tearDown() {
        scope.cancel()
        rigs.forEach { it.scope.cancel() }
        ScriptedOutput.reset()
    }

    private class Ledger : HereticalSanctumEmitter {
        val rows = CopyOnWriteArrayList<String>()
        /** Runs when a listening row is written: for a restart, after the pacing loop has ended and before the restart is made. */
        var onListening: () -> Unit = {}
        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) { rows += "start" }
        override fun recordHereticalListening(startTs: Long, endTs: Long, deviceKey: String?, sourceFormatLabel: String?) {
            rows += "listened $sourceFormatLabel"
            onListening()
        }
        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) { rows += "completed $songId" }
        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) { rows += "penitent" }
        override fun recordPenitentListening(
            startTs: Long, endTs: Long, deviceKey: String?, grantState: PenitentGrantState, sourceFormatLabel: String?,
        ) { rows += "penitent" }
        override fun recordPenitentCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?, grantState: PenitentGrantState) {
            rows += "penitent"
        }
    }

    private fun song(n: Int, frames: Int) = SongSpec(frames) { 0.1f * (n + 1) }

    private inner class Run(lag: Int, first: Int = 10_000, second: Int = 30_000) {
        val r = JoinRig(listOf(song(0, first), song(1, second)), lag = lag).also { rigs += it }
        val ledger = Ledger()
        val heard = CopyOnWriteArrayList<String?>()
        val events = CopyOnWriteArrayList<HereticalPipelineEvent>()
        val restarts = CopyOnWriteArrayList<Pair<Long, Long?>>()
        val done = CompletableDeferred<Unit>()
        val manager = HereticalLifecycleManager(
            scope = scope, controller = HereticalController(), mediaSyncProjection = HereticalMediaSyncProjection(r.queue),
            sanctumWriter = ledger, queueSource = r.queue, onSongHeard = { heard += it.sourceFormatLabel },
            // The restart seam: what position it is asked to resume at, and where the queue stands when it is asked.
            onSeekRestart = { frame -> restarts += frame to r.qm.currentEntryId(); done.complete(Unit) },
        )

        suspend fun launch() = manager.launchSession(r.session, WaywardCredit.HERETICAL) { events += it; done.complete(Unit) }
    }

    /**
     * Launch with the head [lag] behind, hold the writing right after the hand-over (song 0 still heard),
     * run [act], and let the writing go once the session has been told to stop.
     */
    private fun actInTheUnheardWindow(act: suspend Run.() -> Unit, then: Run.(headAtAct: Long) -> Unit) = runBlocking {
        withTimeout(20_000) {
            val run = Run(lag = 12_000)
            val held = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            var head = -1L
            run.r.beforeRead = {
                if (head < 0 && run.r.inUnheardWindow) {
                    head = (run.r.frames - run.r.lag).toLong()
                    held.complete(Unit)
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            run.launch()
            held.await()
            val acting = async(Dispatchers.IO) { run.act() }
            val stopRequested = HereticalStreamingSession::class.java.getDeclaredField("stopRequested").apply { isAccessible = true }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!stopRequested.getBoolean(run.r.session)) {
                check(System.nanoTime() < deadline) { "the act never asked the session to stop" }
                Thread.yield()
            }
            release.countDown()
            acting.await()
            run.then(head)
        }
    }

    private fun Run.assertStayedOnTheFirst() {
        assertEquals("the queue stands on the song that is heard", 0L, r.qm.currentEntryId())
        assertEquals("only the heard song has rows, and it did not finish", listOf("start", "listened song 0"), ledger.rows.toList())
        assertEquals(emptyList<String?>(), heard.toList())
    }

    /**
     * TA1: a joined session of two songs plays out: start, listened, completed for song 0, then the same for song 1, one
     *   completion event, one heard-song notice with song 1's diagnostics.
     * TA2: both songs appear once in the listening history under their own names, and the screen is told of the second once.
     * TA3: local contract: the song heard is the song recorded and credited.
     */
    @Test
    fun `each song heard has its own rows`() = runBlocking {
        withTimeout(20_000) {
            val run = Run(lag = 0, second = 10_000)
            run.launch()
            run.done.await()
            assertEquals(
                listOf("start", "listened song 0", "completed 100", "start", "listened song 1", "completed 101"),
                run.ledger.rows.toList(),
            )
            assertEquals(listOf<String?>("song 1"), run.heard.toList())
            assertEquals(1, run.events.size)
            assertTrue(run.events.single() is HereticalPipelineEvent.SessionCompleted)
            assertEquals(1L, run.r.qm.currentEntryId())
        }
    }

    /**
     * TA1: a stop for a restart in the unheard window, the path of a route change, seek or rebuild. The position
     *   handed on lies in song 0, and the queue stands on song 0 when the restart is asked.
     * TA2: seeking, changing route or a setting in the last instant of a song acts on that song, where the listener was.
     * TA3: local contract: the queue names the song that is heard, so each act is the ordinary one.
     */
    @Test
    fun `closing for a restart in the unheard window answers for the first song`() {
        var position = -1L
        actInTheUnheardWindow(
            act = { position = manager.closeActiveSessionAndMarkPaused() },
            then = { head ->
                assertTrue("position $position in song 0", position in head until 10_000)
                assertStayedOnTheFirst()
            },
        )
    }

    /**
     * TA1: a skip (stop, then advance) in the unheard window: the queue lands on song 1, not beyond it, and no restart is asked,
     *   so song 1 starts from its beginning.
     * TA2: skipping in the last instant of a song goes to the next one, from its start.
     * TA3: as above.
     */
    @Test
    fun `a skip in the unheard window lands on the next song`() = actInTheUnheardWindow(
        act = { manager.stop(); r.queue.advance() },
        then = {
            assertEquals(1L, r.qm.currentEntryId())
            assertEquals(emptyList<Pair<Long, Long?>>(), restarts.toList())
            assertEquals(listOf("start", "listened song 0"), ledger.rows.toList())
        },
    )

    /** The session and whatever restart it asks for are all children of the manager's scope. */
    private suspend fun awaitManager() {
        while (true) {
            val jobs = scope.coroutineContext[Job]!!.children.toList()
            if (jobs.isEmpty()) return
            jobs.joinAll()
        }
    }

    /**
     * TA1: in the unheard window a restart is forced, once by song 1 failing to read and once by the listener jumping to song 1.
     *   The first asks for a restart with the queue on song 0; the second asks for none, the jump being left to do its own.
     *   Neither counts song 0 as finished.
     * TA2: a broken next file resumes the current song; a listener's pick is not overridden by that resume.
     * TA3: local contract: a restart is made only while the queue still names the heard song.
     */
    @Test
    fun `a forced restart is made only while the queue names the heard song`() = runBlocking {
        for (moved in listOf(false, true)) {
            withTimeout(20_000) {
                val run = Run(lag = 12_000)
                var acted = false
                run.r.beforeRead = {
                    if (!acted && run.r.inUnheardWindow) {
                        acted = true
                        if (moved) run.r.qm.jumpTo(1)
                        else run.r.decoders[1]!![0].stalled = { throw java.io.IOException("unreadable") }
                    }
                }
                run.launch()
                awaitManager()
                assertTrue("moved=$moved: the window was reached", acted)
                assertTrue("moved=$moved: the session asked to be restarted", run.r.session.restartAtFrames != null)
                assertEquals("moved=$moved", if (moved) emptyList() else listOf<Long?>(0L), run.restarts.map { it.second })
                assertEquals("moved=$moved", listOf("start", "listened song 0"), run.ledger.rows.toList())
                assertEquals("moved=$moved", emptyList<HereticalPipelineEvent>(), run.events.toList())
            }
        }
    }

    /**
     * TA1: during the write that carries the head past the boundary, after the loop last looked at the queue, the listener picks
     *   song 1, or removes song 0: no completion event or row, no restart, and the queue stays where the act put it.
     * TA2: a tap or a removal just as a song ends is obeyed and not skipped past.
     * TA3: local contract: a queue pointer moved by the listener is not advanced by the song's end.
     */
    @Test
    fun `an act that moves the pointer as the head crosses the boundary is not advanced past`() = runBlocking {
        for (removal in listOf(false, true)) {
            withTimeout(20_000) {
                val run = Run(lag = 8_000)
                var acted = false
                run.r.beforeRead = {
                    if (!acted && run.r.inUnheardWindow) {
                        acted = true
                        if (removal) run.r.qm.removeTrack(0) else run.r.qm.jumpTo(1)
                    }
                }
                run.launch()
                awaitManager()
                assertTrue("removal=$removal: the window was reached", acted)
                assertTrue("removal=$removal: the head passed the boundary", run.r.frames - run.r.lag >= 10_000)
                assertEquals("removal=$removal", emptyList<HereticalPipelineEvent>(), run.events.toList())
                assertEquals("removal=$removal", emptyList<Pair<Long, Long?>>(), run.restarts.toList())
                assertEquals("removal=$removal", listOf("start", "listened song 0"), run.ledger.rows.toList())
                assertEquals("removal=$removal: the queue is where the act put it", 1L, run.r.qm.currentEntryId())
            }
        }
    }

    /**
     * TA1: song 1 throws on every read after the hand-over: one restart is asked, and the restarted session is told once to run
     *   without a join. A restart caused by removing song 1 is not told so.
     * TA2: a broken next file restarts the current song once, not over and over.
     * TA3: local contract: a next song that failed is not joined by the session that replays the current one.
     */
    @Test
    fun `a next song that failed is not joined again by the restart`() = runBlocking {
        for (broken in listOf(true, false)) {
            withTimeout(20_000) {
                val run = Run(lag = 12_000)
                var acted = false
                run.r.beforeRead = {
                    if (!acted && run.r.inUnheardWindow) {
                        acted = true
                        if (broken) run.r.decoders[1]!![0].stalled = { throw java.io.IOException("unreadable") }
                        else run.r.qm.removeTrack(1)
                    }
                }
                run.launch()
                awaitManager()
                assertEquals("broken=$broken", 1, run.restarts.size)
                assertEquals("broken=$broken", broken, run.manager.takeSkipJoin())
                assertEquals("broken=$broken: told once", false, run.manager.takeSkipJoin())
            }
        }
    }

    /**
     * TA1: the listener pauses after the pacing loop has ended for a restart and before the restart is made: the manager
     *   carries the pause to the next session. Without a pause it does not.
     * TA2: pausing at the moment a song restarts leaves it paused.
     * TA3: local contract: a pause is not lost to a restart.
     */
    @Test
    fun `a pause made as the session ends for a restart is carried over`() = runBlocking {
        val carried = HereticalLifecycleManager::class.java.getDeclaredField("pauseNextSession").apply { isAccessible = true }
        for (paused in listOf(true, false)) {
            withTimeout(20_000) {
                val run = Run(lag = 12_000)
                run.r.beforeRead = { if (run.r.inUnheardWindow) run.r.decoders[1]!![0].stalled = { throw java.io.IOException("unreadable") } }
                if (paused) run.ledger.onListening = { run.manager.pause() }
                run.launch()
                awaitManager()
                assertEquals("paused=$paused", 1, run.restarts.size)
                assertEquals("paused=$paused", paused, carried.getBoolean(run.manager))
            }
        }
    }
}
