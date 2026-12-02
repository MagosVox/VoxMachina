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

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Shaped Bit, Gate 2-A - the IMMEDIATE-CUT door (`QueueEventBridge.enqueueImmediateCutUnderGuard`)
 * and the modulated family: a modulated payload joins only a modulated session, a DoP / Native payload
 * can never join one, and a stalled first fill leaves the old stream untouched.
 *
 * Same technique as [ImmediateCutDsdPipelineTeardownTest] (Unsafe allocation of the bridge and the
 * session, reflection-injected recording lambdas, the private method invoked reflectively): the real
 * door code runs. The modulated payload comes from the real shared builder (`ModulatedBuilderHarness`,
 * the one builder the cut lane and the prewarm lane return), its reader real over the shared scripted
 * decoder and unit - declared fakes, the Unsafe shells. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ImmediateCutModulatedDoorTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeField(name: String): Field =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun sessionField(name: String): Field =
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private val doorMethod: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod(
            "enqueueImmediateCutUnderGuard",
            PacedStreamingSession::class.java,
            PrewarmController.PipelineBuildResult::class.java,
            Long::class.javaPrimitiveType,
            String::class.java,
            // Basshead's Benediction G2b: B's tempered resolution at the cut (none in these rigs).
            com.voxmachinaaudio.player.data.loudness.TemperedResolution::class.java,
            // Gliding Level G3: the rite's seed closure and the skip's level callback (both absent in these rigs).
            Function0::class.java,
            Function3::class.java,
        ).also { it.isAccessible = true }
    }

    private class StubReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted = false
        override val isSeekable = false
        @Volatile var closed = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closed = true }
    }

    private fun streamInfo() = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L, dsdRate = DsdRate.DSD64,
        durationMs = 1_000L, blockSizePerChannel = 4_096, dataOffset = 0L, dataSize = 2_822_400L / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.MSB_FIRST,
    )

    /** An unstarted-then-joined pipeline whose stop flag records `stopAndJoin`. */
    private fun oldPipeline(): BufferedDsdByteSourcePipeline.Pipeline {
        val reader = StubReader()
        val thread = Thread { }.also { it.start(); it.join(200) }
        return BufferedDsdByteSourcePipeline.Pipeline(
            source = reader, producerThread = thread, readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false),
            upstream = reader,
            buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(bytesPerFrame = 2, capacityFrames = 64),
            pendingSeekTarget = AtomicLong(-1L), seekResultHolder = AtomicLong(0L), seekLatch = AtomicReference(null),
        )
    }

    private fun stopFlagOf(pipeline: BufferedDsdByteSourcePipeline.Pipeline): Boolean =
        (BufferedDsdByteSourcePipeline.Pipeline::class.java.getDeclaredField("stopFlag").also { it.isAccessible = true }
            .get(pipeline) as AtomicBoolean).get()

    private fun session(domain: PipelineDomain): PacedStreamingSession {
        val s = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionField("_targetFrames").set(s, AtomicLong(0L))
        sessionField("_t14Request").set(s, AtomicReference<Any?>(null))
        sessionField("pipelineDomain").set(s, domain)
        return s
    }

    private fun t14Slot(s: PacedStreamingSession) = sessionField("_t14Request").get(s) as AtomicReference<*>

    private class Wired(val bridge: QueueEventBridge, val events: MutableList<String>, val installed: MutableList<BufferedDsdByteSourcePipeline.Pipeline?>)

    private fun bridge(active: BufferedDsdByteSourcePipeline.Pipeline?): Wired {
        val events = mutableListOf<String>()
        val installed = mutableListOf<BufferedDsdByteSourcePipeline.Pipeline?>()
        val swappable = SwappableDsdByteSource(StubReader())
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        bridgeField("tappedSkip").set(b, java.util.concurrent.atomic.AtomicReference<Any?>(null))   // the shell skips field initialisers; the T14 enqueue consumes the stamp
        bridgeField("passagePublishLock").set(b, Any())   // the shell skips field initialisers; publishPassageConfig synchronizes on it
        bridgeField("getActiveSwappableDsdByteSource").set(b, { swappable })
        bridgeField("getActiveDsdPipeline").set(b, { active })
        bridgeField("setActiveDsdPipeline").set(b, { p: BufferedDsdByteSourcePipeline.Pipeline? ->
            events += "setActiveDsdPipeline(${if (p == null) "null" else "non-null"})"
            installed += p
        })
        bridgeField("setActiveDsdStreamInfo").set(b, { _: DsdStreamInfo? -> events += "setActiveDsdStreamInfo" })
        bridgeField("getActiveDsdStreamInfo").set(b, { -> null as DsdStreamInfo? })
        return Wired(b, events, installed)
    }

    /**
     * The modulated payload as the immediate-cut lane gets it: from the REAL shared builder
     * (`buildModulatedPrewarmResult`, classify-first, claim the prepared pipeline, factory-built
     * reader), run over an orchestrator holding a never-started pipeline over [decoder]. Not
     * hand-assembled: the door below receives what the lane would hand it.
     */
    private fun modulatedPayload(decoder: ScriptedPcmSource): SessionPayload.ModulatedPayload {
        val orch = ModulatedBuilderHarness.orchestratorHolding(
            ModulatedBuilderHarness.pipelineOver(decoder), ModulatedBuilderHarness.meta(), 50_000_000L,
        )
        return ModulatedBuilderHarness.runBuilder(ModulatedBuilderHarness.bridge(), orch).payload as SessionPayload.ModulatedPayload
    }

    private fun invoke(w: Wired, s: PacedStreamingSession, payload: SessionPayload, uri: String? = null): Any? =
        doorMethod.invoke(w.bridge, s, PrewarmController.PipelineBuildResult(payload = payload, regime = null), 100L, uri, null, null, null)

    /**
     * TA1 (what tested): With a MODULATED session, a DoP payload and a Native payload each make the door
     *   return null (cold-start), fire NO teardown (the old pipeline's stop flag stays clear), write NO
     *   pipeline and NO stream info (event log empty), and enqueue no T14 request.
     * TA2 (user-observable): Moving from a modulated track to a native-DSD or DoP file restarts the
     *   transport cleanly instead of splicing a file stream into a modulated session's truth.
     * TA3 (semantics): The fail-closed cross-family rule (`PacedStreamingSession.admitsPayload`, the one family decision)
     *   and the order law of the Native arm (no teardown before the decision).
     */
    @Test
    fun `a file-DSD payload can never join a modulated session`() {
        for (payload in listOf<SessionPayload>(
            SessionPayload.DopPayload(StubReader(), streamInfo(), DsdRate.DSD64),
            SessionPayload.NativePayload(StubReader(), streamInfo(), DsdRate.DSD64),
        )) {
            val old = oldPipeline()
            val w = bridge(old)
            val s = session(PipelineDomain.DSD_MODULATED)
            assertNull("${payload::class.simpleName}", invoke(w, s, payload))
            assertFalse("old pipeline must not be torn down", stopFlagOf(old))
            assertTrue("no writes: ${w.events}", w.events.isEmpty())
            assertNull(t14Slot(s).get())
        }
    }

    /**
     * TA1 (what tested): A [SessionPayload.ModulatedPayload] offered to a FILE-DSD session (domain
     *   DSD_NATIVE) and to a DoP session makes the door return null, tears nothing down, writes nothing,
     *   enqueues nothing, and does not close the payload's reader (the caller's finally releases it).
     * TA2 (user-observable): Moving from a native-DSD file to a modulated PCM track restarts the
     *   transport rather than splicing a modulated stream into a file session that holds file facts.
     * TA3 (semantics): The fail-closed cross-family rule, other direction; the door's contract that
     *   payload release is the caller's responsibility.
     */
    @Test
    fun `a modulated payload can never join a file-DSD session, and is left to its caller`() {
        for (domain in listOf(PipelineDomain.DSD_NATIVE, PipelineDomain.DOP)) {
            val old = oldPipeline()
            val w = bridge(old)
            val s = session(domain)
            val decoder = ScriptedPcmSource(totalFrames = 100_000L)
            val payload = modulatedPayload(decoder)
            assertNull("$domain", invoke(w, s, payload))
            assertFalse(stopFlagOf(old))
            assertTrue("no writes: ${w.events}", w.events.isEmpty())
            assertNull(t14Slot(s).get())
            assertEquals("the door must not release the payload", 0, decoder.closes)
            payload.release()
            assertEquals(1, decoder.closes)
        }
    }

    /**
     * TA1 (what tested): A modulated payload offered to a MODULATED session, with a reader that fills,
     *   makes the door tear the old pipeline down (its stop flag set), install exactly one new pipeline
     *   (event `setActiveDsdPipeline(non-null)` after nothing else), write NO stream info, return a
     *   non-null acknowledgement, and leave a T14 request in the session's slot; the installed pipeline's
     *   first fill was timed (`fillElapsedNanos >= 0`).
     * TA2 (user-observable): Two modulated tracks in a row cross without rebuilding the transport, and
     *   the old track's producer does not leak.
     * TA3 (semantics): The immediate-cut door's contract (swap on the byte side; the unit's wire is
     *   MSB-first native DSD with no file stream info - none fabricated).
     */
    @Test
    fun `a modulated payload crosses onto a modulated session without stream info`() {
        val old = oldPipeline()
        val w = bridge(old)
        val s = session(PipelineDomain.DSD_MODULATED)
        val decoder = ScriptedPcmSource(totalFrames = 50_000_000L)
        val payload = modulatedPayload(decoder)
        try {
            val ack = invoke(w, s, payload)
            assertNotNull(ack)
            assertTrue("old pipeline torn down", stopFlagOf(old))
            assertEquals(listOf("setActiveDsdPipeline(non-null)"), w.events)
            assertNotNull(t14Slot(s).get())
            val installed = w.installed.single()!!
            assertTrue(installed.fillElapsedNanos >= 0L)
        } finally {
            w.installed.filterNotNull().forEach { it.stopAndJoin() }
            payload.release()
        }
    }

    /**
     * TA1 (what tested): A modulated payload whose decoder never delivers a frame (the first fill cannot
     *   complete within the door's 2 s bound) makes the door return null, leaves the OLD pipeline
     *   untouched (stop flag clear, no `setActiveDsdPipeline`), enqueues nothing, and stops the new
     *   pipeline it had wrapped (the reader's decoder is closed).
     * TA2 (user-observable): A source that stalls on its first read never interrupts the track that is
     *   playing: the crossing falls back to a cold start with the old stream intact until then.
     * TA3 (semantics): The door's "first fill BEFORE anything is torn down" rule.
     */
    @Test
    fun `a stalled first fill leaves the old stream intact`() {
        val old = oldPipeline()
        val w = bridge(old)
        val s = session(PipelineDomain.DSD_MODULATED)
        val decoder = ScriptedPcmSource(totalFrames = 50_000_000L).apply { zeroReadsToServe = Int.MAX_VALUE }
        val payload = modulatedPayload(decoder)
        assertNull(invoke(w, s, payload))
        assertFalse("old pipeline must be intact", stopFlagOf(old))
        assertTrue("no writes: ${w.events}", w.events.isEmpty())
        assertNull(t14Slot(s).get())
        assertEquals("the wrapped new pipeline was stopped, closing the decoder", 1, decoder.closes)
    }

    /**
     * TA1 (what tested): The REAL door starts and installs a modulated cut's producer; a commit that then does not
     *   hand the cut over releases the payload through `releaseUnownedPayload` (the helper the commit's finally
     *   calls) with the installed pipeline active: the producer thread ENDS (joined within 5 s), the decoder is
     *   closed, and an UNRELATED active pipeline is not stopped. The control: releasing the payload ALONE (the
     *   behaviour before the cure) leaves the producer thread alive, looping over a closed reader. Source pin:
     *   the commit's finally calls the helper with the bridge's active DSD pipeline.
     * TA2 (user-observable): A skip whose cut fails (wedged transport, a newer skip, an exception) does not leave a
     *   priority -18 producer spinning for the rest of the session, costing battery and a core.
     * TA3 (semantics): `queue_charter` section TR8 (Phase B owns the payload's release on every terminal path through
     *   its `ownershipTransferred` finally gate, and no outer payload tracker exists) and section T14 (the transport-
     *   continuous cut: a cut that is not handed over leaves the session's own pipeline intact); Augment P2-2 (stop the
     *   new pipeline BEFORE `payload.release()` when ownership was not transferred); sole-release-site (Lexicanium
     *   P2-A) is kept - the helper is the one release. DECLARED fakes:
     *   the Unsafe shells and the scripted decoder and unit.
     */
    @Test
    fun `a commit that does not hand the cut over stops the started producer before it releases the payload`() {
        val old = oldPipeline()
        val w = bridge(old)
        val s = session(PipelineDomain.DSD_MODULATED)
        val decoder = ScriptedPcmSource(totalFrames = 50_000_000L)
        val payload = modulatedPayload(decoder)
        var installed: BufferedDsdByteSourcePipeline.Pipeline? = null
        try {
            assertNotNull(invoke(w, s, payload))
            installed = w.installed.single()!!
            assertTrue("the door started the producer", installed.producerThread.isAlive)

            val unrelated = oldPipeline()
            releaseUnownedPayload(SessionPayload.NativePayload(StubReader(), streamInfo(), DsdRate.DSD64), unrelated)
            assertFalse("a non-modulated payload stops no pipeline", stopFlagOf(unrelated))
            assertTrue("an unrelated pipeline is not the one this commit started", installed.producerThread.isAlive)

            releaseUnownedPayload(payload, installed)
            installed.producerThread.join(5_000)
            assertFalse("the started producer must end with the failed commit", installed.producerThread.isAlive)
            assertTrue("the decoder is closed", decoder.closes >= 1)
            assertFalse("the active pipeline of another track is untouched", stopFlagOf(unrelated))
        } finally {
            installed?.stopAndJoin()
            payload.release()
        }

        val control = ScriptedPcmSource(totalFrames = 50_000_000L)
        val controlPayload = modulatedPayload(control)
        val w2 = bridge(oldPipeline())
        var spinning: BufferedDsdByteSourcePipeline.Pipeline? = null
        try {
            assertNotNull(invoke(w2, session(PipelineDomain.DSD_MODULATED), controlPayload))
            spinning = w2.installed.single()!!
            controlPayload.release()
            spinning.producerThread.join(300)
            assertTrue("control: a bare release leaves the producer looping over the closed reader", spinning.producerThread.isAlive)
        } finally {
            spinning?.stopAndJoin()
            spinning?.producerThread?.join(5_000)
        }

        val bridgeCode = com.voxmachinaaudio.player.doctrine.ShapedBitSources.code(
            com.voxmachinaaudio.player.doctrine.ShapedBitSources.source("engine/queue/QueueEventBridge.kt"),
        )
        assertTrue(
            "the commit's finally must release through the helper with the active DSD pipeline",
            bridgeCode.contains("if (!ownershipTransferred) releaseUnownedPayload(payload, getActiveDsdPipeline())"),
        )
        assertFalse(
            "no bare release behind the ownership flag",
            bridgeCode.contains("if (!ownershipTransferred) payload.release()"),
        )
    }
}
