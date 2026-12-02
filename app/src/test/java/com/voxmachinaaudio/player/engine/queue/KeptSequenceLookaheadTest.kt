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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * The Rite of the Kept Sequence, G1: the prewarm's next track is `peekTrack(1)` from the committed pointer (§TR6(a) advances
 * the pointer at the commit, so no in-flight `pendingTransitionCount` offsets it). Pure JVM: the REAL [PlaybackQueueCoordinator]
 * over a REAL [QueueManager]; every tick is built in the commit-time order (`commitDrainSwap`, then a [QueueEvent.PacingUpdate]
 * carrying the live count). DECLARED fakes (TA3): the Ready's pipeline payload (an empty float source); the tick's frame figures
 * (a 1 s "short" incoming track against the 2 s local threshold, so it is in its tail at once). The bridge-level premise (the
 * count the commit callback leaves) is in `QueueEventBridgePassagePointerReturnTest`.
 * G2 (the latch clears with the pointer, campaign doc §13) adds the J1/J2 tests at the foot: the commit callback no longer
 * clears the prewarm latch before its first `queueLock` hold, so only [PlaybackQueueCoordinator.commitDrainSwap] clears it,
 * in the same hold as the pointer advance. Their DECLARED fakes (TA3) are the same as above, plus the termination outcome
 * the coordinator receives after a `StopSession` (the engine's terminal synthesis cannot run on the JVM, so every outcome it
 * may yield is fed in turn).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class KeptSequenceLookaheadTest {

    private fun request(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)
    private fun tracks(vararg names: String) = names.map { request(it) }

    private val regime = TransportRegime(
        alternateSetting = 2, sampleRateHz = 48000, channelCount = 2, bitResolution = 24, subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE, descriptorBitDepth = 24, realizedCase = AdmissionCase.NATIVE,
    )

    private fun payload(): SessionPayload.FloatPayload {
        val fake = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.FloatPayload(BufferedSourcePipeline.Pipeline(
            source = fake, producerThread = Thread {}, format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = fake,
            buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        ))
    }

    private fun coordinatorOver(manager: QueueManager) = PlaybackQueueCoordinator(manager)

    private fun started(vararg names: String): PlaybackQueueCoordinator =
        PlaybackQueueCoordinator(QueueManager(tracks(*names))).also { it.onEvent(QueueEvent.PlayQueue(tracks(*names))) }

    /** An in-tail tick of a SHORT incoming track (1 s remaining, below the 2 s local threshold) carrying the live [count]. */
    private fun shortTick(count: Int) = QueueEvent.PacingUpdate(
        framesEmitted = 0L, targetFrames = 48_000L, outputSampleRateHz = 48_000, pendingTransitionCount = count,
    )

    private fun PlaybackQueueCoordinator.prewarmNamed(count: Int): String? =
        onEvent(shortTick(count)).filterIsInstance<QueueCommand.BeginPrewarm>().firstOrNull()?.request?.displayName

    private fun PlaybackQueueCoordinator.commit(from: String, to: String) =
        commitDrainSwap(request(from), request(to), currentGeneration.get())

    private fun PlaybackQueueCoordinator.ready(
        name: String, feasibility: TransitionFeasibility,
    ) = onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(
        request(name), payload(),
        if (feasibility == TransitionFeasibility.REGIME_BREAK) regime.copy(sampleRateHz = 96_000) else regime,
        feasibility, currentGeneration.get(),
    )))

    /**
     * TA1 (what tested): Queue [A, B(short), C, D]. A's tail prewarms B and the Ready swap is staged; `commitDrainSwap(A, B)`
     *   puts the pointer on B; B's tick carries the live count 1. BeginPrewarm names C; its Ready stages a SwapSource whose
     *   request is C; the next `commitDrainSwap(B, C)` leaves the pointer on C, not D.
     *
     * TA2 (user-observable): A short track in the middle of an album plays and the track after it plays next; no song is
     *   skipped by the gapless advance.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence I1/I3 and queue.TR6(a): the prewarm targets `peekTrack(1)` from
     *   the committed pointer and a natural advance never passes over a queue item. Fails (on D) if the lookahead is
     *   offset by the pending count (revert-tested once at G1 with the `+1` restored; the in-test discrimination below
     *   stands in for a revert since).
     */
    @Test
    fun `a drain swap over a short B prewarms C and the next commit advances to C, not D`() {
        val manager = QueueManager(tracks("A", "B", "C", "D"))
        val c = PlaybackQueueCoordinator(manager)
        c.onEvent(QueueEvent.PlayQueue(tracks("A", "B", "C", "D")))
        assertEquals("B", c.prewarmNamed(0))
        c.ready("B", TransitionFeasibility.SAME_RENDER_REGIME)
        c.commit("A", "B")
        assertEquals("B", c.snapshot().currentTrack?.displayName)

        // DISCRIMINATION (in place of a revert of production): in this live state (pointer on B, live count 1) the retired
        // formula `peekTrack(count + 1)` would name D, the formula in force names C; the assertions below separate the two.
        assertEquals("the retired offset would name D", "D", manager.peekTrack(1 + 1)?.displayName)
        assertEquals("the in-force peek names C", "C", manager.peekTrack(1)?.displayName)

        val named = c.prewarmNamed(1)
        assertEquals("the live count is 1 and the pointer is on B: the prewarm names C", "C", named)
        val swap = c.ready("C", TransitionFeasibility.SAME_RENDER_REGIME)
            .filterIsInstance<QueueCommand.SwapSource>().single()
        assertEquals("C", swap.request.displayName)
        c.commitDrainSwap(swap.fromTrack, swap.request, swap.generation)
        assertEquals("the commit advances to C, not D", "C", c.snapshot().currentTrack?.displayName)
    }

    /**
     * TA1 (what tested): The transport cycle, both entries. After `commitDrainSwap(A, B)` the tick at count 1 prewarms C;
     *   its Ready arrives (a) as REGIME_BREAK, (b) as SAME_RENDER_REGIME with `structuralConfigStale` set, so no swap is
     *   staged; the session then ends (`SessionTerminated(COMPLETED)`). The StartTrack names C and the pointer reads C.
     *
     * TA2 (user-observable): When the next track needs the DAC reconfigured (another rate or format) or a setting changed
     *   mid-track, the track that starts is the one after the last, and the queue shows that same track as playing.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence I3 (the pointer and the audible track agree after every
     *   commit; session end consumes the Ready pointer-blind, `toTrack = prewarm.request` with `queueManager.advance()`).
     *   Fails if the prewarm targets D: D would sound while the pointer says C.
     */
    @Test
    fun `the transport cycle starts C and the pointer agrees`() {
        for (stale in listOf(false, true)) {
            val label = if (stale) "structuralConfigStale" else "REGIME_BREAK"
            val c = started("A", "B", "C", "D")
            assertEquals("$label: B", "B", c.prewarmNamed(0))
            c.commit("A", "B")
            assertEquals("$label: the prewarm names C", "C", c.prewarmNamed(1))
            c.structuralConfigStale = stale
            val feasibility = if (stale) TransitionFeasibility.SAME_RENDER_REGIME else TransitionFeasibility.REGIME_BREAK
            val staged = c.ready("C", feasibility)
            assertEquals("$label: no swap is staged", 0, staged.count { it is QueueCommand.SwapSource })
            val ended = c.onEvent(QueueEvent.SessionTerminated(SessionOutcome.COMPLETED, 100_000L))
            val start = ended.filterIsInstance<QueueCommand.StartTrack>().single()
            assertEquals("$label: the started track is C", "C", start.request.displayName)
            assertEquals("$label: the pointer agrees with the started track", "C", c.snapshot().currentTrack?.displayName)
        }
    }

    /**
     * TA1 (what tested): Four orderings, each on a fresh coordinator in the commit-time order. (1) [A, B(short), C(short), D, E]:
     *   commit A to B, tick at count 1 names C; commit B to C, tick at count 2 names D. (2) Repeat-all [A, B]: commit A to B, the
     *   tick names A (the wrap). (3) Shuffle on (seeded, [A..D]): with X, Y the first two entries after the pointer, commit to X,
     *   the tick names Y. (4) Repeat-one: the tick names A at count 0 and at count 1 alike.
     *
     * TA2 (user-observable): Runs of short tracks, a looping pair, a shuffled queue and a single repeated track all play in the
     *   order the queue promises, with nothing skipped or replayed out of turn.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence I1 (the target is `peekTrack(1)` from the pointer in play order:
     *   shuffle, repeat-all wrap, repeat-one) and queue.Q-laws on RepeatMode (QueueManager.peekTrack). The repeat-one leg is
     *   a guard, not a discriminator: peekTrack returns the current track under repeat-one whatever the offset.
     */
    @Test
    fun `the prewarm follows play order across short runs, repeat-all, shuffle and repeat-one`() {
        val run = started("A", "B", "C", "D", "E")
        run.commit("A", "B")
        assertEquals("short run: C", "C", run.prewarmNamed(1))
        run.commit("B", "C")
        assertEquals("short run: D", "D", run.prewarmNamed(2))

        val wrap = PlaybackQueueCoordinator(QueueManager(tracks("A", "B"), repeatMode = RepeatMode.ALL))
        wrap.onEvent(QueueEvent.PlayQueue(tracks("A", "B")))
        wrap.commit("A", "B")
        assertEquals("repeat-all: the wrap to A", "A", wrap.prewarmNamed(1))

        val shuffled = coordinatorOver(QueueManager(tracks("A", "B", "C", "D"), shuffleMode = ShuffleMode.ON, random = Random(42)))
        val manager = QueueManager(tracks("A", "B", "C", "D"), shuffleMode = ShuffleMode.ON, random = Random(42))
        val x = manager.peekTrack(1)!!
        val y = manager.peekTrack(2)!!
        shuffled.commitDrainSwap(null, x, shuffled.currentGeneration.get())
        assertEquals("shuffle: the entry after X in the shuffle order", y.displayName, shuffled.prewarmNamed(1))

        for (count in listOf(0, 1)) {
            val one = PlaybackQueueCoordinator(QueueManager(tracks("A", "B"), repeatMode = RepeatMode.ONE))
            one.onEvent(QueueEvent.PlayQueue(tracks("A", "B")))
            assertEquals("repeat-one at count $count: unchanged", "A", one.prewarmNamed(count))
        }
    }

    /**
     * TA1 (what tested): Two fresh coordinators on [A, B, C], pointer on A, one fed a tick at count 0, the other at count 1;
     *   both emit BeginPrewarm naming B. (After the cure the count does not move the peek; with the `+1` restored the
     *   count-1 coordinator names C.)
     *
     * TA2 (user-observable): Playback outside the commit-to-boundary window, and inside it, prepares the same next track:
     *   the one after the track the queue is on.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence I2 (with the count at zero the commands are today's) and I1
     *   (the count no longer offsets the lookahead; it serves only the stay-latch reset guard). The count-1 tick with the
     *   pointer still on A is a synthetic pin, unreachable under queue.TR6(a); it isolates the formula from the commit.
     */
    @Test
    fun `a count of 0 and a count of 1 give the same peek`() {
        val zero = started("A", "B", "C")
        val one = started("A", "B", "C")
        assertEquals("B", zero.prewarmNamed(0))
        assertEquals("B", one.prewarmNamed(1))
    }

    // ---- G2: the latch clears with the pointer (campaign doc section 13) ----

    /** [A, B(short), C, D], A's tail has prewarmed B and B's Ready has staged the SwapSource: latch true, context Idle, pointer on A. */
    private fun swapStaged(): PlaybackQueueCoordinator {
        val c = started("A", "B", "C", "D")
        assertEquals("B", c.prewarmNamed(0))
        assertEquals(1, c.ready("B", TransitionFeasibility.SAME_RENDER_REGIME).count { it is QueueCommand.SwapSource })
        assertEquals("A", c.snapshot().currentTrack?.displayName)
        return c
    }

    /** Code of [src] from [from] on, with whole-line and trailing `//` comments dropped (a comment may name any call). */
    private fun codeFrom(src: String, from: Int): String =
        src.substring(from).lines().filterNot { it.trim().startsWith("//") }.joinToString("\n") { it.replace(Regex("""\s//\s.*$"""), "") }

    /**
     * TA1 (what tested): Source pin on `QueueEventBridge.kt`, scoped to the drain-swap commit callback (from its header
     *   `val commitCallback: (Long) -> Unit = commitCallback@{`, found exactly once). Comments stripped, the first
     *   `synchronized(queueLock)` after the header exists, the text before it holds no `rearmPrewarm(` call, and
     *   `queueCoordinator.commitDrainSwap(` follows that hold within the same block. Other `rearmPrewarm()` sites (T14, cold
     *   start) are not read.
     *
     * TA2 (user-observable): After a gapless boundary the next track after the new one is prepared, and the boundary's own
     *   track never plays a second time with its successor skipped.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence J1 (no tick can see the latch cleared while the pointer is still on
     *   the outgoing track: the clear and the advance share one `queueLock` hold, `commitDrainSwap` carrying the clear).
     *   LIMITS (declared): a text pin, not a thread-ordering proof; the behavioural leg is the J1 test below. Fails if a
     *   pre-hold `rearmPrewarm()` returns to the callback.
     */
    @Test
    fun `the drain-swap commit callback clears no latch before its first queueLock hold`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player"), File(it, "src/main/java/com/voxmachinaaudio/player")) }
            .first { it.isDirectory }
        val bridge = File(root, "engine/queue/QueueEventBridge.kt").readText().replace("\r\n", "\n")
        val header = "val commitCallback: (Long) -> Unit = commitCallback@{"
        val at = bridge.indexOf(header)
        assertTrue("the drain-swap commit callback header is found", at >= 0)
        assertEquals("the header is unique", -1, bridge.indexOf(header, at + header.length))

        val code = codeFrom(bridge, at)
        val hold = code.indexOf("synchronized(queueLock)")
        assertTrue("the callback's first queueLock hold is found", hold > 0)
        val commit = code.indexOf("queueCoordinator.commitDrainSwap(")
        assertTrue("commitDrainSwap is called inside that first hold", commit > hold)
        val before = code.substring(0, hold)
        assertFalse("no rearmPrewarm() call precedes the first queueLock hold in the callback",
            Regex("""\brearmPrewarm\s*\(""").containsMatchIn(before))
    }

    /**
     * TA1 (what tested): [A, B(short), C, D] with B's SwapSource staged (latch true, context Idle, pointer on A). (1) A stale
     *   in-tail PacingUpdate at count 0 (the snapshot predates the extension) emits no BeginPrewarm. (2) `commitDrainSwap(A, B)`
     *   puts the pointer on B and clears the latch; the next tick (count 1) emits BeginPrewarm naming C. (3) DISCRIMINATION in
     *   place of a revert of production: on a second identical coordinator, `rearmPrewarm()` called before the commit (the
     *   retired callback order) makes the same stale tick emit BeginPrewarm naming B, the track already committed.
     *
     * TA2 (user-observable): At a gapless boundary a late, stale pacing reading cannot make the engine prepare the track that
     *   is already taking over; that track does not play twice and the one after it is not skipped.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence J1 (latch and pointer move together) and J3 (success path: pointer
     *   on B, latch false, the next tick prewarms C; G1's I1 intact). The retired-order leg reproduces the §9 micro-window by
     *   calling the public `rearmPrewarm()` ahead of the commit; no production code is touched.
     */
    @Test
    fun `a stale tick between the swap and the commit prewarms nothing, and after the commit prewarms C`() {
        val c = swapStaged()
        assertNull("the stale in-tail tick at count 0 finds the latch set", c.prewarmNamed(0))
        assertEquals("the pointer is still on A", "A", c.snapshot().currentTrack?.displayName)
        c.commit("A", "B")
        assertEquals("B", c.snapshot().currentTrack?.displayName)
        assertEquals("after the commit the tick prewarms C", "C", c.prewarmNamed(1))

        val retired = swapStaged()
        retired.rearmPrewarm()
        assertEquals("the retired order: the same stale tick prewarms the committed B", "B", retired.prewarmNamed(0))
    }

    /**
     * TA1 (what tested): J2, void path. B's SwapSource is staged; `commitDrainSwap(A, GHOST)` (a track not in the queue)
     *   returns StopSession and leaves the pointer on A with the latch still held (a tick emits nothing). The session then
     *   terminates with each outcome the coordinator may receive (CANCELLED, ERROR: non-natural; COMPLETED, SKIPPED: natural).
     *   Non-natural: no StartTrack, and a tail tick at once prewarms B (the true next from A); the next session start
     *   (`PlayQueue`) then prewarms B again. Natural: the cold start is B (Idle context), the pointer reads B, and the tick
     *   prewarms C.
     *
     * TA2 (user-observable): If the queue changed under a gapless hand-over so that the hand-over is voided, playback ends or
     *   restarts cleanly and the following track is still prepared gaplessly, never left unprepared.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence J2 (the latch is released by the session termination before the
     *   next session's first tick, so gapless is not lost). DECLARED: the outcome that follows StopSession is not decidable
     *   on the JVM (`SessionLifecycleManager` synthesizes it), so all four are fed. Fails if a termination branch leaves the
     *   latch held.
     */
    @Test
    fun `a voided commit leaves no stuck latch after the session terminates`() {
        for (outcome in listOf(SessionOutcome.CANCELLED, SessionOutcome.ERROR, SessionOutcome.COMPLETED, SessionOutcome.SKIPPED)) {
            val c = swapStaged()
            val voided = c.commitDrainSwap(request("A"), request("GHOST"), c.currentGeneration.get())
            assertTrue("$outcome: the void returns StopSession", voided.any { it is QueueCommand.StopSession })
            assertEquals("$outcome: the pointer stays on A", "A", c.snapshot().currentTrack?.displayName)
            assertNull("$outcome: until the termination the latch is held", c.prewarmNamed(0))

            val ended = c.onEvent(QueueEvent.SessionTerminated(outcome, 100_000L))
            if (outcome == SessionOutcome.COMPLETED || outcome == SessionOutcome.SKIPPED) {
                val start = ended.filterIsInstance<QueueCommand.StartTrack>().single()
                assertEquals("$outcome: the cold start is B", "B", start.request.displayName)
                assertEquals("$outcome: the pointer agrees", "B", c.snapshot().currentTrack?.displayName)
                assertEquals("$outcome: the tick prewarms C", "C", c.prewarmNamed(0))
            } else {
                assertEquals("$outcome: no auto-advance", 0, ended.count { it is QueueCommand.StartTrack })
                assertEquals("$outcome: the latch is released at the termination", "B", c.prewarmNamed(0))
                c.onEvent(QueueEvent.PlayQueue(tracks("A", "B", "C", "D")))
                assertEquals("$outcome: the next session start prewarms B", "B", c.prewarmNamed(0))
            }
        }
    }

    /**
     * TA1 (what tested): J2, abort path (the callback's reactive generation/epoch guard returns before any coordinator call,
     *   so the coordinator state is whatever the generation bump left). B's SwapSource is staged, then the generation is bumped
     *   by (a) `PlayQueue([X, Y, Z])` and (b) `RestartCurrentAtFrame` (a seek); the stale callback is a no-op. The latch is
     *   already released by the bump: a tail tick prewarms the true next (Y; B). The stale session's own termination
     *   (none, CANCELLED, ERROR) fed in between changes nothing. (c) `SkipNext` with a session active holds the latch for the
     *   T14 window; the stale callback is a no-op, so the tick stays silent until the lawful T14 clear (`commitImmediateCut`,
     *   `rearmPrewarm()`), after which it prewarms C. DISCRIMINATION: in (c) the retired callback's pre-guard
     *   `rearmPrewarm()` makes the tick fire BeginPrewarm(C) inside the T14 window.
     *
     * TA2 (user-observable): A skip, seek or new queue arriving while a gapless hand-over is being committed leaves gapless
     *   playback intact for the track that follows, and does not start a preparation the skip itself is making.
     *
     * TA3 (semantics): Preserves Rite of the Kept Sequence J2 (an aborted commit leaves the latch with the bump that made it
     *   stale) and the T14 suppression window of `handleSkipNext`. The stale callback is modelled as the absence of a
     *   coordinator call (DECLARED; the guard's early return is pinned by the source test above).
     */
    @Test
    fun `an aborted commit leaves the latch with the bump that made it stale`() {
        val bumps: List<Pair<String, (PlaybackQueueCoordinator) -> String>> = listOf(
            "PlayQueue" to { c ->
                c.onEvent(QueueEvent.PlayQueue(tracks("X", "Y", "Z")))
                "Y"
            },
            "seek restart" to { c ->
                c.onEvent(QueueEvent.RestartCurrentAtFrame(1_000L))
                "B"
            },
        )
        for ((label, bump) in bumps) {
            for (outcome in listOf<SessionOutcome?>(null, SessionOutcome.CANCELLED, SessionOutcome.ERROR)) {
                val c = swapStaged()
                val staleGen = c.currentGeneration.get()
                val expected = bump(c)
                assertNotEquals("$label: the generation moved", staleGen, c.currentGeneration.get())
                if (outcome != null) c.onEvent(QueueEvent.SessionTerminated(outcome, 100_000L))
                assertEquals("$label/$outcome: the tick prewarms the true next", expected, c.prewarmNamed(0))
            }
        }

        val skipped = swapStaged()
        skipped.onEvent(QueueEvent.SkipNext)
        assertEquals("B", skipped.snapshot().currentTrack?.displayName)
        assertNull("T14 window: the latch holds, the stale callback is a no-op", skipped.prewarmNamed(0))
        skipped.commitImmediateCut(request("A"), request("B"), skipped.currentGeneration.get())
        skipped.rearmPrewarm()
        assertEquals("after the lawful T14 clear the tick prewarms C", "C", skipped.prewarmNamed(0))

        val retired = swapStaged()
        retired.onEvent(QueueEvent.SkipNext)
        retired.rearmPrewarm()
        assertEquals("the retired pre-guard clear fires a prewarm inside the T14 window", "C", retired.prewarmNamed(0))
    }
}
