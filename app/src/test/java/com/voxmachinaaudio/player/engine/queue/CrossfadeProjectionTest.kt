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

import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Woven Passage, G1b-ii (rebuilt as derived): the crossfade label is a read-only projection in
 * `PlaybackQueueCoordinator.snapshot()`, recomputed on every pacing tick from the session's live fact
 * `passageMixEndFrames` (gate invariants G1b2-1..G1b2-4), the shape of the Quenched Cog's `_inPrewarmWindow`.
 *
 * RIG. A REAL [PlaybackQueueCoordinator] over a REAL [QueueManager], driven by `onEvent(PacingUpdate)`; the thing
 * observed is `snapshot().transitionPolicy` (what the screens and the diagnostics export read) and the
 * `PublishSnapshot` commands each tick returns. Ticks carry `targetFrames = Long.MAX_VALUE`, so no prewarm
 * machinery fires and only the projection is under test.
 *
 * DECLARED LIMITS (TA3): the session's own writes of `passageMixEndFrames` (the arm, the four dispose resets) are
 * pinned structurally in [com.voxmachinaaudio.player.engine.session.PassageWiringPinTest]; here the tick that
 * reports -1 stands for the session's dispose. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class CrossfadeProjectionTest {

    private fun req(n: String) = OneFilePlaybackRequest(uriString = "content://test/$n", displayName = n)

    private fun coordinator(): PlaybackQueueCoordinator {
        val c = PlaybackQueueCoordinator(QueueManager(listOf(req("a"), req("b"), req("c"))))
        c.onEvent(QueueEvent.PlayQueue(listOf(req("a"), req("b"), req("c"))))
        return c
    }

    private fun tick(c: PlaybackQueueCoordinator, framesEmitted: Long, depth: Long, end: Long, start: Long = -1): List<QueueCommand> =
        c.onEvent(
            QueueEvent.PacingUpdate(
                framesEmitted = framesEmitted, targetFrames = Long.MAX_VALUE, outputSampleRateHz = 48_000,
                pipelineDepthFrames = depth, isReservoirStrategy = true, passageMixStartFrames = start, passageMixEndFrames = end,
            ),
        )

    private fun shown(c: PlaybackQueueCoordinator) = c.snapshot().transitionPolicy
    private fun published(cmds: List<QueueCommand>) = cmds.filterIsInstance<QueueCommand.PublishSnapshot>()

    /**
     * TA1 (what tested): PacingUpdates with passageMixEndFrames = -1 (no Passage mix: SM, BP, DSD, Wide with no
     *   fade) at frames 0, 1, 1_000_000, Long.MAX_VALUE - 1, with depths 0 and 5000, leave snapshot().transitionPolicy
     *   PREWARMED_HARD_CUT, and no tick publishes a snapshot.
     *
     * TA2 (user-observable): A Source-Matching, Bit-Perfect or DSD listener, or a Wide listener with the crossfade
     *   at zero, never sees the "crossfade" label, at any playback position, and the per-refresh tick adds no
     *   screen update.
     *
     * TA3 (semantics): Preserves G1b2-1 (off Wide nothing changes: the projection is the coordinator's own value
     *   while the end is -1, whatever the frames) and queue.TP4. No fakes beyond the tick's synthetic frames.
     */
    @Test
    fun `no mix end leaves the label at the gapless cut under any frames`() {
        val c = coordinator()
        for (depth in listOf(0L, 5000L)) {
            for (frames in listOf(0L, 1L, 1_000_000L, Long.MAX_VALUE - 1)) {
                val cmds = tick(c, frames, depth, end = -1)
                assertEquals("frames=$frames depth=$depth", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
                assertTrue("no flip, no publish (frames=$frames)", published(cmds).isEmpty())
            }
        }
    }

    /**
     * TA1 (what tested): With end E = 1000 and depth 300: ticks at framesEmitted 300 (deployed 0), 500, 1299 (deployed 999)
     *   all name CROSSFADE; framesEmitted 1300 (deployed exactly E) reverts to PREWARMED_HARD_CUT, as does 5000;
     *   a deep reservoir (framesEmitted 1500, depth 600, deployed 900) names CROSSFADE again.
     *
     * TA2 (user-observable): The "crossfade" label is on the screens while the blend still has audio ahead of the
     *   DAC's output position and goes away on the first refresh after the blend has been heard in full; the audio
     *   queued ahead of the DAC (the reservoir) is not mistaken for audio already heard, so the label neither
     *   drops early nor lingers.
     *
     * TA3 (semantics): Preserves G1b2-2 (CROSSFADE only while the mix sounds, derived every tick from
     *   framesEmitted - pipelineDepth against the mix end) and the one deployed-frames truth.
     */
    @Test
    fun `the label names CROSSFADE while deployed is below the mix end and reverts on the first tick at or after it`() {
        val c = coordinator()
        for (f in listOf(300L, 500L, 1299L)) {
            tick(c, f, 300, end = 1000)
            assertEquals("framesEmitted=$f", TransitionPolicy.CROSSFADE, shown(c))
        }
        tick(c, 1300, 300, end = 1000)
        assertEquals("deployed exactly E", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
        tick(c, 5000, 300, end = 1000)
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
        tick(c, 1500, 600, end = 1000)
        assertEquals("depth is subtracted: deployed 900", TransitionPolicy.CROSSFADE, shown(c))
    }

    /**
     * TA1 (what tested): With a mix end armed and CROSSFADE showing, a tick whose end has gone back to -1 (the
     *   session's seek dispose) at a framesEmitted still far below the old end reverts the snapshot to
     *   PREWARMED_HARD_CUT within that tick, with a PublishSnapshot carrying the reverted policy; later ticks at
     *   any frames stay reverted.
     *
     * TA2 (user-observable): Seeking inside a sounding blend ends the "crossfade" label within one refresh, though
     *   the track and queue are unchanged; the label is never stranded on a blend the seek cut short.
     *
     * TA3 (semantics): Preserves G1b2-2 (a seek withdraws the label within one tick, with no void site outside the
     *   session's own dispose) and queue.TP4; the cure of the defect "a seek inside a sounding crossfade left the
     *   snapshot naming CROSSFADE". DECLARED: the -1 tick stands for the session's dispose reset.
     */
    @Test
    fun `a tick whose end went back to -1 withdraws the label within that tick`() {
        val c = coordinator()
        tick(c, 40_000, 0, end = 48_000)
        assertEquals(TransitionPolicy.CROSSFADE, shown(c))
        val cmds = tick(c, 10_000, 0, end = -1)
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
        assertEquals("the withdrawal is published in that tick", TransitionPolicy.PREWARMED_HARD_CUT, published(cmds).last().snapshot.transitionPolicy)
        for (f in listOf(10_001L, 40_000L, 100_000L)) {
            tick(c, f, 0, end = -1)
            assertEquals("frames=$f", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
        }
    }

    /**
     * TA1 (what tested): With the mix span [1000, 2000) (cut 1000, h 1000) and depth 300: ticks at framesEmitted
     *   1000 (deployed 700) and 1299 (deployed 999) keep PREWARMED_HARD_CUT; 1300 (deployed exactly the cut) names
     *   CROSSFADE; 2299 (deployed 1999) still does; 2300 (deployed exactly the end) reverts.
     *
     * TA2 (user-observable): The "crossfade" label does not appear while the outgoing track is still playing
     *   alone, ahead of the cut the listener can hear; it appears as the blend begins to sound and goes when it
     *   ends.
     *
     * TA3 (semantics): Preserves G1b2-2 (never shown before the cut's audible boundary or after the mix's audible
     *   end), the half-open span [cut, cut + h) in the deployed-frames domain.
     */
    @Test
    fun `the label is not shown before the cut's audible boundary`() {
        val c = coordinator()
        for (f in listOf(1000L, 1299L)) {
            tick(c, f, 300, end = 2000, start = 1000)
            assertEquals("framesEmitted=$f", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
        }
        tick(c, 1300, 300, end = 2000, start = 1000)
        assertEquals("deployed exactly the cut", TransitionPolicy.CROSSFADE, shown(c))
        tick(c, 2299, 300, end = 2000, start = 1000)
        assertEquals(TransitionPolicy.CROSSFADE, shown(c))
        tick(c, 2300, 300, end = 2000, start = 1000)
        assertEquals("deployed exactly the end", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
    }

    /**
     * TA1 (what tested): With CROSSFADE showing, the coordinator's generation is moved (a skip or stop, written
     *   to the public AtomicLong, no tick in between): snapshot() no longer names CROSSFADE at once, before any
     *   tick; the stored policy is untouched.
     *
     * TA2 (user-observable): Skipping or stopping during a blend never leaves the "crossfade" label on the next
     *   track or on a stopped player, even for the instant before the next refresh.
     *
     * TA3 (semantics): Preserves G1b2-2 and the generation guard of queue.C1-C3. DECLARED fake: the direct
     *   generation write stands for a skip's effect without its StartTrack machinery.
     */
    @Test
    fun `a generation change withdraws the label before the next tick`() {
        val c = coordinator()
        tick(c, 100, 0, end = 1000)
        assertEquals(TransitionPolicy.CROSSFADE, shown(c))
        c.currentGeneration.incrementAndGet()
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
    }

    /**
     * TA1 (what tested): Across ticks: the first tick naming a live end publishes exactly one snapshot with
     *   CROSSFADE; further ticks inside the span publish none; the tick at the end publishes exactly one with
     *   PREWARMED_HARD_CUT; ticks after publish none; a second flip pair (end re-armed, then -1) publishes one
     *   each. Every published snapshot equals the coordinator's snapshot() at that moment.
     *
     * TA2 (user-observable): The screens learn of the blend's start and end at once, without waiting for an
     *   unrelated queue edit, and the per-refresh tick does not redraw them in between.
     *
     * TA3 (semantics): Preserves G1b2-2 (stale by at most one tick) and the cog's publish-on-change discipline
     *   (never every tick); G1b2-4 (a single volatile fact, no latch to babysit).
     */
    @Test
    fun `a snapshot is published on each flip and on no other tick`() {
        val c = coordinator()
        assertEquals("before: no end", 0, published(tick(c, 100, 0, end = -1)).size)
        val up = published(tick(c, 100, 0, end = 1000))
        assertEquals(1, up.size)
        assertEquals(TransitionPolicy.CROSSFADE, up[0].snapshot.transitionPolicy)
        assertEquals(c.snapshot(), up[0].snapshot)
        for (f in listOf(200L, 500L, 999L)) assertEquals("inside the span, frames=$f", 0, published(tick(c, f, 0, end = 1000)).size)
        val down = published(tick(c, 1000, 0, end = 1000))
        assertEquals(1, down.size)
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, down[0].snapshot.transitionPolicy)
        assertEquals(c.snapshot(), down[0].snapshot)
        for (f in listOf(1001L, 2000L)) assertEquals("after the span, frames=$f", 0, published(tick(c, f, 0, end = 1000)).size)
        assertEquals(1, published(tick(c, 3000, 0, end = 9000)).size)
        assertEquals(1, published(tick(c, 3001, 0, end = -1)).size)
        assertEquals(0, published(tick(c, 3002, 0, end = -1)).size)
    }

    /**
     * TA1 (what tested): After a full armed span (flip up, flip down, flip up, seek-withdrawal), reflection
     *   reads the coordinator's private `_transitionPolicy` and finds PREWARMED_HARD_CUT; the queue package's
     *   non-comment source assigns `_transitionPolicy` exactly once (its declaration, to PREWARMED_HARD_CUT) and
     *   names `TransitionPolicy.CROSSFADE` exactly twice: once in the coordinator's snapshot() projection and once
     *   in the bridge's event restatement `reportedAsCrossfade`.
     *
     * TA2 (user-observable): Whatever the screens were told during a blend, the queue's own record of the
     *   transition stays the gapless cut it is, so a later rebuilt snapshot, a skip or a stop cannot inherit a
     *   stale "crossfade" from stored state.
     *
     * TA3 (semantics; the source half is STRUCTURE ONLY, a text pin proves presence, not behaviour): Preserves
     *   G1b2-3 (the coordinator's `_transitionPolicy` is never assigned; the label is a projection in snapshot()
     *   only) and queue.C1-C3.
     */
    @Test
    fun `the coordinator's own transition policy field is never assigned`() {
        val c = coordinator()
        tick(c, 0, 0, end = 1000)
        tick(c, 1000, 0, end = 1000)
        tick(c, 0, 0, end = 1000)
        tick(c, 0, 0, end = -1)
        val f = PlaybackQueueCoordinator::class.java.getDeclaredField("_transitionPolicy").also { it.isAccessible = true }
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, f.get(c))

        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/engine/queue"), File(it, "src/main/java/com/voxmachinaaudio/player/engine/queue")) }
            .first { it.isDirectory }
        fun code(name: String) = File(root, name).readLines().map { it.substringBefore("//") }
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
        val assigns = code("PlaybackQueueCoordinator.kt").filter { Regex("""_transitionPolicy[ ]*(:[^=]*)?=[^=]""").containsMatchIn(it) }
        assertTrue("one declaration, no reassignment: $assigns", assigns.size == 1 && assigns[0].contains("PREWARMED_HARD_CUT"))
        val uses = root.listFiles { x -> x.extension == "kt" }!!.flatMap { x ->
            code(x.name).mapIndexedNotNull { i, l -> if (l.contains("TransitionPolicy.CROSSFADE")) "${x.name}:${i + 1}" else null }
        }
        assertEquals("the projection and the event restatement only: $uses", 2, uses.size)
        assertEquals(1, uses.count { it.startsWith("PlaybackQueueCoordinator.kt:") })
        assertEquals(1, uses.count { it.startsWith("QueueEventBridge.kt:") })
        assertFalse(code("PlaybackQueueCoordinator.kt").any { Regex("""_transitionPolicy\s*=\s*if""").containsMatchIn(it) })
    }

    /**
     * TA1 (what tested): With CROSSFADE showing at generation g (a sounding tick), a real
     *   SessionTerminated(ERROR) through the coordinator's onEvent, and likewise SessionTerminated(CANCELLED) on a
     *   fresh coordinator, leaves both the PublishSnapshot it returns and snapshot() naming PREWARMED_HARD_CUT, at the
     *   UNCHANGED generation g (the terminal does not bump it); a later tick with end -1 publishes nothing.
     *
     * TA2 (user-observable): When playback ends in an error or is cancelled in the middle of a blend, the
     *   "crossfade" label goes at once, in the very screen update that announces the stop; it is never left on a
     *   dead player, even though the generation is unchanged.
     *
     * TA3 (semantics): Preserves G1b2-2 (the label is withdrawn on every terminal branch, before the publish) and
     *   the generation guard of queue.C1-C3 (the guard alone cannot withdraw it here, the generation not moving).
     *   Real coordinator, real QueueManager, no fakes.
     */
    @Test
    fun `a terminated session withdraws the label in its own publish at the unchanged generation`() {
        for (outcome in listOf(SessionOutcome.ERROR, SessionOutcome.CANCELLED)) {
            val c = coordinator()
            tick(c, 100, 0, end = 1000)
            assertEquals(outcome.name, TransitionPolicy.CROSSFADE, shown(c))
            val gen = c.currentGeneration.get()
            val cmds = c.onEvent(QueueEvent.SessionTerminated(outcome, framesEmitted = 100))
            val pub = published(cmds)
            assertTrue("$outcome publishes", pub.isNotEmpty())
            assertEquals("$outcome: published", TransitionPolicy.PREWARMED_HARD_CUT, pub.last().snapshot.transitionPolicy)
            assertEquals("$outcome: snapshot()", TransitionPolicy.PREWARMED_HARD_CUT, shown(c))
            assertEquals("$outcome: generation unchanged", gen, c.currentGeneration.get())
            assertTrue("$outcome: no flip left for the next tick", published(tick(c, 101, 0, end = -1)).isEmpty())
        }
    }
}
