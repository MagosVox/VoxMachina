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
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Withheld Cut, Gate 1 - the Modulated skip stopgap in
 * `QueueEventBridge.executeQueueImmediateCutSwap`.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_withheld_cut.md` (section 2). Attestation standard:
 * `Doctrine/test_attestation_charter.md` - each test below carries TA1/TA2/TA3.
 *
 * **Harness (declared limits).** Same technique as [ImmediateCutModulatedDoorTest]: the bridge and the
 * session are `Unsafe`-allocated shells (neither is constructible in a JVM test), the bridge's private
 * lambdas are reflection-injected, and the private `executeQueueImmediateCutSwap` is invoked
 * reflectively - the real guard code runs. The cold start is witnessed at the two doors the real
 * `fallThroughToColdStart` opens first: `StopRequested` (the StopSession command) and the entry of
 * `executeQueueStartTrack` (its first act reads `setPendingStartSeekFrame`, rigged here to throw a
 * sentinel, so the StartTrack body itself - USB, probing - is never run). The T14 arm is witnessed
 * by its synchronous effects (the targetFrames pin, the swappable's in-flight generation flag, the
 * launched build job); the build coroutine is held at its first read (`getCurrentSpec`) so the arm
 * is observable before the coroutine's own disarm.
 *
 * **Removal marker.** Test 1 (`a modulated session's skip ...`) is deleted TOGETHER with the
 * `QueueEventBridge` STOPGAP block it witnesses (removal condition: Defect B has a diagnosis and a
 * cure). Test 2 (the untouched-path regression pin) STAYS: it keeps proving that every non-Modulated
 * session still takes the T14 arm.
 *
 * **Declared harness limits (PCM).** Test 2 covers all four non-Modulated domains: native DSD and DoP
 * (the DSD swappable), FLOAT32 (a `SwappablePcmSource` over a stub float source) and INTEGER_PASSTHROUGH
 * (a `SwappableByteSource` over a stub byte source). What it cannot witness is the pacing-thread side
 * of the cut (the T14 request ack, the commit): the bridge's async phase is held at its first read, so
 * only the synchronous phase (pin, arm, launch, no cold start) is proven for PCM, exactly as for DSD.
 */
class ImmediateCutWithheldCutTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeField(name: String): Field =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun sessionField(name: String): Field =
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private val cutMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "executeQueueImmediateCutSwap",
            QueueCommand.ImmediateCutSwap::class.java,
        ).also { it.isAccessible = true }
    }

    private class ColdStartReached : RuntimeException("StartTrack entered")

    private class StubReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted = false
        override val isSeekable = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    private val spec = StreamSpec(
        sampleRateHz = 88_200, channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.S32_LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private val fromTrack = OneFilePlaybackRequest(uriString = "file:///music/a.dsf", displayName = "a", mimeType = null)
    private val toTrack = OneFilePlaybackRequest(uriString = "file:///music/b.dsf", displayName = "b", mimeType = null)
    private val generation = 7L

    private fun session(domain: PipelineDomain): PacedStreamingSession {
        val s = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionField("_targetFrames").set(s, AtomicLong(0L))
        sessionField("_t14Request").set(s, AtomicReference<Any?>(null))
        sessionField("pipelineDomain").set(s, domain)
        return s
    }

    private fun targetFrames(s: PacedStreamingSession): Long = (sessionField("_targetFrames").get(s) as AtomicLong).get()

    private class StubFloatSource : PcmFloatSource {
        override val sampleRateHz = 88_200
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    private class StubByteSource : PcmByteSource {
        override val sampleRateHz = 88_200
        override val channelCount = 2
        override val bitDepth = 24
        override val bytesPerSample = 3
        override val isExhausted = false
        override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    /** The in-flight T14 generation of whichever swappable class [sw] is (all three expose the same private field). */
    private fun armedGeneration(sw: Any): Long =
        sw::class.java.getDeclaredField("t14InFlightGeneration").also { it.isAccessible = true }.getLong(sw)

    private class Wired(
        val bridge: QueueEventBridge,
        val coordinator: PlaybackQueueCoordinator,
        val swappable: Any,
        val scope: CoroutineScope,
        val events: MutableList<String>,
        val buildEntered: CountDownLatch,
        val buildRelease: CountDownLatch,
    )

    /** Which swappable the session holds: the one the bridge's three accessors report (exactly one is non-null). */
    private enum class Transport { DSD, FLOAT, INTEGER }

    private fun wire(session: PacedStreamingSession, transport: Transport = Transport.DSD): Wired {
        val events = CopyOnWriteArrayList<String>()
        val floatSwappable = if (transport == Transport.FLOAT) SwappablePcmSource(StubFloatSource()) else null
        val byteSwappable = if (transport == Transport.INTEGER) SwappableByteSource(StubByteSource()) else null
        val dsdSwappable = if (transport == Transport.DSD) SwappableDsdByteSource(StubReader()) else null
        val swappable: Any = floatSwappable ?: byteSwappable ?: dsdSwappable!!
        val scope = CoroutineScope(SupervisorJob())
        val buildEntered = CountDownLatch(1)
        val buildRelease = CountDownLatch(1)
        val queueManager = QueueManager(listOf(fromTrack, toTrack))
        // The shell factory that sets the bridge's one constructor-default Wide field (`getWideOutputTargetLive`), which the
        // immediate-cut build reads as its first act (before `getCurrentSpec`); an allocated shell never receives it.
        val b = ModulatedBuilderHarness.wideAutoShell()
        bridgeField("scope").set(b, scope)
        bridgeField("diagnosticsPublisher").set(b, EngineDiagnosticsPublisher())
        bridgeField("queueManager").set(b, queueManager)
        val coordinator = PlaybackQueueCoordinator(queueManager)
        bridgeField("queueCoordinator").set(b, coordinator)
        bridgeField("queueLock").set(b, Any())
        bridgeField("getActiveSession").set(b, { session })
        bridgeField("getActiveSessionSpec").set(b, { spec })
        bridgeField("getActiveSwappableSource").set(b, { floatSwappable })
        bridgeField("getActiveSwappableByteSource").set(b, { byteSwappable })
        bridgeField("getActiveSwappableDsdByteSource").set(b, { dsdSwappable })
        bridgeField("dispatchCoordinatorEvent").set(b, { e: CoordinatorEvent ->
            if (e == CoordinatorEvent.StopRequested) events += "StopRequested"
        })
        // First act of executeQueueStartTrack: the sentinel proves the cold start reached StartTrack.
        bridgeField("setPendingStartSeekFrame").set(b, { _: Long? ->
            events += "StartTrack"
            throw ColdStartReached()
        })
        // First read of the T14 build coroutine: hold it so the arm is observable, then end it as cancelled.
        bridgeField("getCurrentSpec").set(b, { ->
            buildEntered.countDown()
            buildRelease.await(10, TimeUnit.SECONDS)
            throw kotlinx.coroutines.CancellationException("test release")
        })
        return Wired(b, coordinator, swappable, scope, events, buildEntered, buildRelease)
    }

    private fun coordinatorFlag(w: Wired, name: String): Boolean =
        PlaybackQueueCoordinator::class.java.getDeclaredField(name).also { it.isAccessible = true }.getBoolean(w.coordinator)

    private fun setCoordinatorFlag(w: Wired, name: String, value: Boolean) {
        PlaybackQueueCoordinator::class.java.getDeclaredField(name).also { it.isAccessible = true }.setBoolean(w.coordinator, value)
    }

    private fun activeBuildJob(b: QueueEventBridge): Job? = bridgeField("activeBuildJob").get(b) as Job?

    private fun skip(w: Wired) {
        cutMethod.invoke(w.bridge, QueueCommand.ImmediateCutSwap(fromTrack, toTrack, generation))
    }

    /**
     * TA1 (what tested): Drives the real `executeQueueImmediateCutSwap` with an active MODULATED
     *   session (domain DSD_MODULATED) and a live DSD swappable; asserts the cold-start door is
     *   reached (StopRequested, then StartTrack entry, in that order), the targetFrames pin is NOT
     *   applied (stays 0), the swappable's T14 in-flight flag is NOT armed (-1), no build job is
     *   launched, and the build coroutine's first read is never made. It also proves the DOOR, not a
     *   bare fall-through: the coordinator's `_immediateCutPending` and prewarm-suppression
     *   `_prewarmTriggered` flags, both pre-set true (as `handleSkipNext` leaves them), are both cleared
     *   after the skip - the clear and the rearm that only `issueImmediateCutColdStart` performs.
     * TA2 (user-observable): Tapping next or previous while a modulated DSD track plays takes a full
     *   cold start (a fresh interface claim, clock and dwell) instead of an in-place cut; the next
     *   track's own end-of-track advance and prewarm remain armed rather than silently suppressed.
     * TA3 (semantics): The Rite of the Withheld Cut stopgap (`campaign_rite_of_the_withheld_cut.md`
     *   section 2, item 1 and section 4): a Modulated session withdraws T14 and routes through the
     *   existing `issueImmediateCutColdStart` door; `Doctrine/charter.md` section I.1 (build for truth:
     *   no "probably fine" behaviour crosses a seam uninspected).
     */
    @Test
    fun `a modulated session's skip takes the cold-start door and never arms T14`() {
        val s = session(PipelineDomain.DSD_MODULATED)
        val w = wire(s)
        // As handleSkipNext leaves them on emitting the T14 command (PlaybackQueueCoordinator:295-296).
        setCoordinatorFlag(w, "_immediateCutPending", true)
        setCoordinatorFlag(w, "_prewarmTriggered", true)
        try {
            try {
                skip(w)
                fail("the cold start must reach the rigged StartTrack sentinel")
            } catch (e: InvocationTargetException) {
                assertTrue("unexpected: ${e.targetException}", e.targetException is ColdStartReached)
            }
            assertEquals("cold start: stop, then start", listOf("StopRequested", "StartTrack"), w.events.toList())
            assertEquals("no targetFrames pin", 0L, targetFrames(s))
            assertEquals("T14 never armed", -1L, armedGeneration(w.swappable))
            assertEquals("the door clears the immediate-cut pending flag", false, coordinatorFlag(w, "_immediateCutPending"))
            assertEquals("the door rearms the prewarm suppression", false, coordinatorFlag(w, "_prewarmTriggered"))
            assertNull("no build job launched", activeBuildJob(w.bridge))
            assertEquals("the build coroutine never started", 1L, w.buildEntered.count)
        } finally {
            w.buildRelease.countDown()
            w.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Drives the real `executeQueueImmediateCutSwap` with an active native-DSD
     *   session, a DoP session (each with a live DSD swappable), a FLOAT32 session (a live
     *   `SwappablePcmSource`) and an INTEGER_PASSTHROUGH session (a live `SwappableByteSource`); asserts
     *   the T14 path proceeds in each - targetFrames pinned to Long.MAX_VALUE, the swappable armed with
     *   the command's generation, a build job launched and its first read reached - and that NO cold
     *   start is issued (no StopRequested, no StartTrack).
     * TA2 (user-observable): Skipping within native DSD, DoP or PCM playback stays the gapless
     *   transport-continuous cut it was; the stopgap costs those listeners nothing.
     * TA3 (semantics): The campaign's scope fence (`campaign_rite_of_the_withheld_cut.md` section 3:
     *   native DSD, DoP and PCM T14 are untouched) and `Doctrine/queue_charter.md` section TR7 (arm T14
     *   ownership for the new generation, then launch the build). Declared fake: the stub sources and
     *   the Unsafe-allocated bridge and session shells (see the class KDoc).
     */
    @Test
    fun `every non-modulated session's skip still arms T14 and issues no cold start`() {
        val cases = listOf(
            PipelineDomain.DSD_NATIVE to Transport.DSD,
            PipelineDomain.DOP to Transport.DSD,
            PipelineDomain.FLOAT32 to Transport.FLOAT,
            PipelineDomain.INTEGER_PASSTHROUGH to Transport.INTEGER,
        )
        for ((domain, transport) in cases) {
            val s = session(domain)
            val w = wire(s, transport)
            try {
                skip(w)
                assertTrue("$domain: the build coroutine must start", w.buildEntered.await(10, TimeUnit.SECONDS))
                assertEquals("$domain: targetFrames pinned", Long.MAX_VALUE, targetFrames(s))
                assertEquals("$domain: T14 armed with the command generation", generation, armedGeneration(w.swappable))
                assertNotNull("$domain: build job launched", activeBuildJob(w.bridge))
                assertTrue("$domain: no cold start: ${w.events}", w.events.isEmpty())
            } finally {
                w.buildRelease.countDown()
                w.scope.cancel()
            }
        }
    }
}
