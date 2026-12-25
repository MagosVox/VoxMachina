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

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The real taps that skip (next, previous, a queue pick, a new list, removing the current track) against a running
 * session, and the real post-acknowledgement half of the cut.
 *
 * RIG: [RunningLoopRig]. Declared fake: the cut's own build job ends at its first read, so the incoming track is not
 * decoded from a file; the test hands the built payload to the bridge's commit, or to its enqueue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, RingTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeSkipEntryTest {

    private val rate = 44_100
    private val total = 8 * rate
    private val scopeJob = Job()
    private val parked = Job()
    private val loop = RunningLoopRig(scopeJob)

    @After
    fun tearDown() = runBlocking {
        parked.cancel()
        scopeJob.cancelAndJoin()
    }

    private fun grid(beat: BeatGrid) =
        TempoGrid(head = beat, tail = beat, firstBlockEndSec = 1_000.0, blockStepSec = 1.0, blocks = emptyList())

    private fun clicks(channel: Int) = QueueEventBridgeSkipLoopTest.Clicks(total, channel, 0.0, 0.5 * rate)

    /** The loop rig in queue mode, with what a real tap reaches stubbed. */
    private fun rig(grids: Boolean = true): RunningLoopRig.Rig {
        val rig = loop.rig(
            clicks(0), total.toLong(), 8_000L, transitionSeconds = 0, skipSeconds = 2,
            resolver = { id -> if (grids) grid(BeatGrid(if (id == 1L) 0.5 else 0.525, 0.1)) else null },
        )
        val spec = rig.session.javaClass.getDeclaredField("spec").also { it.isAccessible = true }.get(rig.session)
        fun f(name: String, value: Any?) = loop.set(rig.bridge, name, value)
        f("queueMode", true)
        f("pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        f("activePrewarmedPayload", AtomicReference<SessionPayload?>(null))
        f("_isPrewarmActive", MutableStateFlow(false))
        f("getActiveSessionSpec", { spec })
        f("getActiveSwappableByteSource", { null })
        f("getActiveSwappableDsdByteSource", { null })
        f("getActiveTransportRegime", { null })
        f("getCurrentSpec", { throw CancellationException("test: the cut's build ends") })
        f("getTrialJob", { parked })
        for (name in listOf(
            "setRecoveryBookmark", "setPendingRecoverySeekMs", "setPendingStartSeekFrame",
            "setPendingStartSeekPositionMs", "dispatchCoordinatorEvent",
        )) f(name, { _: Any? -> })
        for (name in listOf(
            "onDrainSwapSourcePrepared", "onTemperedSwapPrepared", "onT14ResamplerCommitted",
            "onNormalizationBoundaryCleared", "onHardwareRgBoundary", "onTemperedBoundaryReached", "onTemperedJoin",
        )) f(name, null)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }
            .set(rig.coordinator, true)
        return rig
    }

    private fun queue(rig: RunningLoopRig.Rig) = loop.field(rig.bridge, "queueManager") as QueueManager

    private fun build(rig: RunningLoopRig.Rig) = PrewarmController.PipelineBuildResult(
        payload = SessionPayload.FloatPayload(loop.pipeline(clicks(1))), regime = null,
        sourceMetadata = rig.meta, targetFrames = total.toLong(),
    )

    private fun request(rig: RunningLoopRig.Rig): Any? =
        (rig.session.javaClass.getDeclaredField("_t14Request").also { it.isAccessible = true }.get(rig.session)
            as AtomicReference<*>).get()

    private fun matchOf(owner: Any): Any? {
        val name = if (owner.javaClass.simpleName == "TappedSkip") "beats" else "skipMatch"
        return owner.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(owner)
    }

    private fun stamp(rig: RunningLoopRig.Rig) = (loop.field(rig.bridge, "tappedSkip") as AtomicReference<*>).get()

    private fun awaitRead(rig: RunningLoopRig.Rig) {
        val read = matchOf(stamp(rig)!!)!!
        val match = read.javaClass.getDeclaredField("match").also { it.isAccessible = true }
        val deadline = System.nanoTime() + 5_000_000_000L
        while (match.get(read) == null && System.nanoTime() < deadline) Thread.sleep(2)
        assertNotNull("both grids are read", match.get(read))
    }

    /** The bridge's commit of a built cut, post-acknowledgement half and all, on the calling thread. */
    private fun commit(rig: RunningLoopRig.Rig, command: QueueCommand.ImmediateCutSwap) {
        val method = loop.method("commitPipelinePayload")
        val built = build(rig)
        runBlocking {
            suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                method.invoke(rig.bridge, built, command, command.generation, continuation)
            }
        }
    }

    /** Next on a held session, the commit on its own thread while the loop runs on; returns the figure left showing. */
    private fun nextAndCommit(rig: RunningLoopRig.Rig, matched: Boolean, stale: CrossfadeStretch?): CrossfadeStretch? {
        ShadowLog.clear()
        val ring = RingTransportSinkShadow.Ring
        // The post-acknowledgement half runs only after the mix has begun: the order that would wipe a fresh figure.
        loop.set(rig.bridge, "setScrobbleEndedViaTransition", { _: Boolean ->
            val deadline = System.nanoTime() + 3_000_000_000L
            while (matched && rig.publisher.diagnostics.value.passageStretch == null && System.nanoTime() < deadline) {
                Thread.sleep(2)
            }
        })
        val running = loop.startHeld(rig, 3.0, 3_500)
        try {
            val from = queue(rig).currentTrack()
            rig.bridge.skipNext()
            // Planted after the tap, whose own clear has run: what a boundary could publish before the cut.
            rig.publisher.updatePassageStretch(stale)
            assertEquals(stale, rig.publisher.diagnostics.value.passageStretch)
            val command = QueueCommand.ImmediateCutSwap(
                from, queue(rig).currentTrack()!!, rig.coordinator.currentGeneration.get(),
            )
            if (matched) awaitRead(rig)
            val failure = AtomicReference<Throwable?>(null)
            val committer = Thread { runCatching { commit(rig, command) }.onFailure { failure.set(it) } }
            committer.start()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (request(rig) == null && System.nanoTime() < deadline) Thread.sleep(1)
            assertNotNull("the commit enqueued the cut", request(rig))
            ring.release()
            committer.join(8_000)
            failure.get()?.let { throw it }
            running.finish()
        } finally {
            running.abort()
        }
        val log = ShadowLog.getLogs().map { it.msg }
        assertTrue("the post-acknowledgement half ran to its end: $log", log.any { "cut complete" in it })
        return rig.publisher.diagnostics.value.passageStretch
    }

    /**
     * TA1: the real `skipNext` and the real commit, with grids placed for whatever wait falls out, the post-ack half held
     *   until the mix has published; asserts the figure still shows at the end.
     * TA2: a matched skip is reported as matched for as long as the song plays.
     * TA3: regression guard: the post-acknowledgement clear spares a cut that carried a skip fade.
     */
    @Test
    fun `the figure of a matched skip survives the post-acknowledgement half`() {
        val shown = nextAndCommit(rig(), matched = true, stale = null)
        assertNotNull("the matched skip's figure", shown)
        assertEquals(0.525 / 0.5, shown!!.stretch, 1e-6)
    }

    /**
     * TA1: a figure published after the `skipNext` tap and before its cut, between songs with no grids; asserts no figure afterwards.
     * TA2: an ordinary skip never shows the last song's match.
     * TA3: regression guard: every skip fade clears the figure before its mix.
     */
    @Test
    fun `an unmatched skip wipes a figure left showing`() {
        assertNull(nextAndCommit(rig(grids = false), matched = false, stale = CrossfadeStretch(1.02, 40_000)))
    }

    /**
     * TA1: previous, a queue pick, removing the current track and starting a new list, each through the real entry on a
     *   running session, then the cut's enqueue; asserts the session's request holds both songs' grids.
     * TA2: every way of skipping can land on the beat, not only Next.
     * TA3: regression guard over the tap's decision, its stamp and its read, in each entry.
     */
    @Test
    fun `every other skipping tap carries the grids into the cut's request`() {
        val entries: List<Pair<String, (RunningLoopRig.Rig) -> Unit>> = listOf(
            "previous" to { rig ->
                assertTrue(queue(rig).advanceTo(rig.b))
                rig.bridge.skipPrevious(0L)
            },
            "queue pick" to { rig -> rig.bridge.jumpToQueueIndex(2) },
            "remove the current track" to { rig -> rig.bridge.removeFromQueue(0) },
            "new list" to { rig -> rig.bridge.startQueuePlayback(listOf(rig.b, loop.track(9L, 8_000L)), 0) },
        )
        for ((name, tap) in entries) {
            val rig = rig()
            val running = loop.startHeld(rig, 3.0, 3_500)
            try {
                tap(rig)
                assertNotNull("$name: the tap stamped its decision", stamp(rig))
                awaitRead(rig)
                val target = queue(rig).currentTrack()!!
                val built = build(rig)
                loop.method("enqueueImmediateCutUnderGuard").invoke(
                    rig.bridge, rig.session, built, total.toLong(), target.uriString, null, null, null,
                )
                val queued = request(rig)
                assertNotNull("$name: the cut is enqueued", queued)
                assertNotNull("$name: the request carries the grids", matchOf(queued!!))
            } finally {
                running.abort()
            }
        }
    }

    /**
     * TA1: `skipNext` twice with the first cut not yet landed; asserts the first stamp carries a beat read and the second
     *   carries a fade with none.
     * TA2: tapping twice quickly never matches against the wrong song.
     * TA3: regression guard: with a cut pending the queue no longer names what is in the ring.
     */
    @Test
    fun `a second tap before the first cut lands asks for no match`() {
        val rig = rig()
        val running = loop.startHeld(rig, 3.0, 3_500)
        try {
            rig.bridge.skipNext()
            assertNotNull("the first tap reads the beats", matchOf(stamp(rig)!!))
            assertTrue(rig.coordinator.isImmediateCutPending)
            rig.bridge.skipNext()
            assertNotNull("the second tap still fades", stamp(rig))
            assertNull("and reads no beats", matchOf(stamp(rig)!!))
        } finally {
            running.abort()
        }
    }
}
