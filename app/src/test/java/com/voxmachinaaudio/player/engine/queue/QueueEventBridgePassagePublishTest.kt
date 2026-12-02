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

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.session.ModulatedSessionRig
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.PassageEligibility
import com.voxmachinaaudio.player.engine.session.PassageNextFacts
import com.voxmachinaaudio.player.engine.session.PassageSessionFacts
import com.voxmachinaaudio.player.engine.session.PassageSourceKind
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Passage config's publish at the bridge (Rite of the Woven Passage, G1a). RIG: an Unsafe-allocated
 * [QueueEventBridge] (the [ModulatedBuilderHarness.wideShell] shell, every unstubbed seam throwing by
 * name) and an Unsafe-allocated [PacedStreamingSession] carrying only the fields the publish reads.
 * DECLARED fakes (TA3): the allocated bridge and session; the seam lambdas.
 *
 * DISCRIMINATION. A NONE that comes from the fence proves nothing. So the "off Wide" and "ineligible"
 * tests use NON-throwing counting seams (sliders, the duration seam, the live and scan policy seams) and
 * a null [QueueEventBridge.queueManager] (a queue touch would be a NullPointerException), and assert
 * that the fence never logged ("publishPassageConfig(...) threw") and that every count is zero. Only the
 * dedicated throwing tests expect the fence.
 *
 * LIMIT (declared): the RESERVOIR fact is `(sink as? NativeUsbByteSink)?.transportStrategy() == 1`, a JNI
 * read with no JVM seam, so no JVM rig reaches "Wide + RESERVOIR -> eligible published" through the
 * bridge. That leg is covered at the pure function (PassageEligibilityTest) plus the bridge's own fact
 * readers below; the assembled leg is a device proof.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgePassagePublishTest {

    private val sentinel = PassageConfig(6, 0, 7L, 1L, 1L, 44_100, naturalEligible = true, skipEligible = false)

    private class Counts {
        val l = AtomicInteger()
        val s = AtomicInteger()
        val duration = AtomicInteger()
        val livePolicy = AtomicInteger()
        val total get() = l.get() + s.get() + duration.get() + livePolicy.get()
    }

    private class Rig(val bridge: QueueEventBridge, val session: PacedStreamingSession, val counts: Counts)

    private fun set(target: Any, clazz: Class<*>, name: String, value: Any?) {
        clazz.getDeclaredField(name).also { it.isAccessible = true }.set(target, value)
    }

    private fun unsafe(): sun.misc.Unsafe {
        val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        return f.get(null) as sun.misc.Unsafe
    }

    private fun trackA() = OneFilePlaybackRequest(id = 1, uriString = "file:///a.flac", displayName = "A", durationMs = 100_000L)
    private fun trackB() = OneFilePlaybackRequest(id = 2, uriString = "file:///b.flac", displayName = "B", durationMs = 200_000L)

    /** [queue] null leaves the queue manager null: any touch of it is a NullPointerException the fence would log. */
    private fun rig(
        policy: FidelityPolicy?,
        l: Int = 6,
        s: Int = 0,
        domain: PipelineDomain = PipelineDomain.FLOAT32,
        queue: List<OneFilePlaybackRequest>? = null,
        lSeam: ((Counts) -> Int)? = null,
    ): Rig {
        ShadowLog.clear()
        val counts = Counts()
        val session = unsafe().allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        set(session, PacedStreamingSession::class.java, "pipelineDomain", domain)
        set(session, PacedStreamingSession::class.java, "spec", ModulatedSessionRig.dsdSpec().copy(sampleRateHz = 44_100))
        session.policyClassifiedUnder = policy
        session.passageConfig = sentinel
        val bridge = ModulatedBuilderHarness.wideShell()
        fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
        val b = QueueEventBridge::class.java
        set(bridge, b, "getActiveSession", { session as StreamingSession? })
        set(bridge, b, "diagnosticsPublisher", EngineDiagnosticsPublisher())
        set(bridge, b, "queueManager", queue?.let { QueueManager(it) })
        set(bridge, b, "queueLock", Any())
        set(bridge, b, "passagePublishLock", Any())
        set(bridge, b, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        val duration: () -> Long = { counts.duration.incrementAndGet(); 10_000_000L }
        set(bridge, b, "getCurrentTrackDurationFrames", duration)
        val live: () -> FidelityPolicy = { counts.livePolicy.incrementAndGet(); FidelityPolicy.WIDE }
        set(bridge, b, "getActiveFidelityPolicy", live)
        val lg: () -> Int = { counts.l.incrementAndGet(); lSeam?.invoke(counts) ?: l }
        val sg: () -> Int = { counts.s.incrementAndGet(); s }
        set(bridge, b, "getTransitionSecondsLive", lg)
        set(bridge, b, "getSkipSecondsLive", sg)
        return Rig(bridge, session, counts)
    }

    private fun fenceLogged(): Boolean =
        ShadowLog.getLogs().any { it.tag == "QueueEventBridge" && (it.msg ?: "").contains("publishPassageConfig(") && (it.msg ?: "").contains("threw") }

    private val sites = listOf("start", "boundary", "t14", "queue", "transport", "policy", "slider")

    /**
     * TA1 (what tested): For each non-Wide classification (SOURCE_MATCHING, BIT_PERFECT, null) builds a
     *   session whose passageConfig is preset to an eligible-looking sentinel; the slider, duration and
     *   live-policy seams are NON-throwing counters and the queue manager is null (a touch would throw);
     *   calls publishPassageConfig at every site label; asserts passageConfig becomes the NONE instance,
     *   every counter is zero, and the fence never logged (so NONE came from the logic, not a catch).
     *
     * TA2 (user-observable): Under Source-Matching or Bit-Perfect, after session start, every track
     *   boundary, a skip, a queue edit or a slider move, the engine holds no crossfade and does no
     *   crossfade work: playback is exactly today's, and a stale eligible config cannot survive.
     *
     * TA3 (semantics): Preserves CII-0 "publishes NONE off Wide" and "reads the policy FIRST, before any
     *   queue peek, lock or duration read" (Juris P2-1), proven by absence of touches rather than by a
     *   throw (Logis P1-1).
     */
    @Test
    fun `under non-Wide policy every publish site stores NONE with zero touches and no fence`() {
        for (p in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, null)) {
            val r = rig(p)
            for (site in sites) {
                r.session.passageConfig = sentinel
                r.bridge.publishPassageConfig(site)
                assertSame("policy=$p site=$site", PassageConfig.NONE, r.session.passageConfig)
            }
            assertEquals("policy=$p touches", 0, r.counts.total)
            assertFalse("policy=$p NONE must not come from the fence", fenceLogged())
        }
        val declared = PacedStreamingSession::class.java.getDeclaredField("passageConfig").also { it.isAccessible = true }
        assertTrue("field is @Volatile", java.lang.reflect.Modifier.isVolatile(declared.modifiers))
    }

    /**
     * TA1 (what tested): Builds a session classified SOURCE_MATCHING while the engine's live fidelity-policy
     *   seam (getActiveFidelityPolicy) reports WIDE (the scan-time or live preference flipped to Wide
     *   after the session was built); calls publishPassageConfig; asserts NONE, zero slider, duration and
     *   live-policy touches, and no fence log.
     *
     * TA2 (user-observable): Flipping the preference to Wide mid-track never makes the running
     *   Source-Matching session crossfade; the change takes effect at the next track.
     *
     * TA3 (semantics): Preserves CII-0 "Wide as the session's own policy (H7's policyClassifiedUnder)",
     *   not the live or scan-time selection (the F-M posture: a policy change takes effect at the next track).
     */
    @Test
    fun `live and scan policy reporting Wide beside an SM session gives NONE with zero touches`() {
        val r = rig(FidelityPolicy.SOURCE_MATCHING)
        r.bridge.publishPassageConfig("policy")
        assertSame(PassageConfig.NONE, r.session.passageConfig)
        assertEquals(0, r.counts.total)
        assertFalse(fenceLogged())
    }

    /**
     * TA1 (what tested): Under WIDE with L=6 and a real two-track queue, on a session with no RESERVOIR
     *   transport (no native sink on the JVM), calls publishPassageConfig; asserts the sentinel is replaced
     *   by NONE, both sliders were read, and the fence never logged (so the logic, not a catch, refused).
     *   Under WIDE with each non-float payload domain (DOP, DSD_NATIVE, DSD_MODULATED,
     *   INTEGER_PASSTHROUGH) likewise NONE with no fence log.
     *
     * TA2 (user-observable): A Wide listener on INLINE transport or an integer or DSD payload hears no
     *   crossfade and today's gapless playback after any publish.
     *
     * TA3 (semantics): Preserves CII-0 float-domain and RESERVOIR terms and "an eligible config is never
     *   stale": every publish recomputes. The NONE is the eligibility logic's, not the fence's.
     */
    @Test
    fun `under Wide a non-RESERVOIR or non-float session republishes NONE from the logic`() {
        val wide = rig(FidelityPolicy.WIDE, queue = listOf(trackA(), trackB()))
        wide.bridge.publishPassageConfig("start")
        assertSame(PassageConfig.NONE, wide.session.passageConfig)
        assertEquals(1, wide.counts.l.get())
        assertEquals(1, wide.counts.s.get())
        assertFalse(fenceLogged())
        for (d in listOf(PipelineDomain.DOP, PipelineDomain.DSD_NATIVE, PipelineDomain.DSD_MODULATED, PipelineDomain.INTEGER_PASSTHROUGH)) {
            val r = rig(FidelityPolicy.WIDE, domain = d, queue = listOf(trackA(), trackB()))
            r.bridge.publishPassageConfig("boundary")
            assertSame("domain=$d", PassageConfig.NONE, r.session.passageConfig)
            assertFalse("domain=$d", fenceLogged())
        }
    }

    /**
     * TA1 (what tested): Under WIDE with L=0 and S=0 (the default Wide listener), a null queue manager (a
     *   touch would throw) and a counting duration seam, calls publishPassageConfig at every site; asserts
     *   NONE, both slider reads happened, the duration seam and live-policy seam were never touched, and
     *   the fence never logged.
     *
     * TA2 (user-observable): A Wide listener with the sliders at Seamless pays no queue lock, duration or
     *   diagnostics read at any boundary, skip or queue edit; the feature costs them nothing.
     *
     * TA3 (semantics): Preserves CII-0 "zero regression" and the Fabricator's ordering (policy, sliders
     *   both <= 0, only then session facts), proven by absence of touches.
     */
    @Test
    fun `under Wide with both sliders zero nothing past the sliders is touched`() {
        val r = rig(FidelityPolicy.WIDE, l = 0, s = 0)
        for (site in sites) {
            r.session.passageConfig = sentinel
            r.bridge.publishPassageConfig(site)
            assertSame(site, PassageConfig.NONE, r.session.passageConfig)
        }
        assertEquals(sites.size, r.counts.l.get())
        assertEquals(sites.size, r.counts.s.get())
        assertEquals(0, r.counts.duration.get())
        assertEquals(0, r.counts.livePolicy.get())
        assertFalse(fenceLogged())
    }

    /**
     * TA1 (what tested): Under WIDE with L=6, (a) a slider seam that throws IllegalStateException; (b) a
     *   null queue manager, so the session-facts read throws NullPointerException; (c) a slider seam that
     *   throws UnsatisfiedLinkError (a non-fatal Error). Each presets a sentinel and calls
     *   publishPassageConfig; asserts no exception escapes, the config is NONE, and the fence logged. A
     *   slider seam throwing OutOfMemoryError (a VirtualMachineError) is NOT swallowed and propagates.
     *
     * TA2 (user-observable): A fault while the engine gathers crossfade facts never interrupts or stops
     *   playback and leaves no crossfade armed; a genuinely fatal VM error is not hidden.
     *
     * TA3 (semantics): Preserves "each publish site is exception-fenced, and publishes NONE" (CII-0, the
     *   config's publish sites) and that the publish never propagates onto the pacing thread or queue
     *   path; fatal errors are not swallowed (the repo's BufferedDsdByteSourcePipeline pattern).
     */
    @Test
    fun `a genuinely throwing input publishes NONE through the fence and does not propagate`() {
        val a = rig(FidelityPolicy.WIDE, lSeam = { throw IllegalStateException("slider fault") })
        a.bridge.publishPassageConfig("slider")
        assertSame(PassageConfig.NONE, a.session.passageConfig)
        assertTrue(fenceLogged())

        val b = rig(FidelityPolicy.WIDE, queue = null)
        b.bridge.publishPassageConfig("boundary")
        assertSame(PassageConfig.NONE, b.session.passageConfig)
        assertTrue("queue touch must be fenced", fenceLogged())

        val c = rig(FidelityPolicy.WIDE, lSeam = { throw UnsatisfiedLinkError("native fault") })
        c.bridge.publishPassageConfig("t14")
        assertSame(PassageConfig.NONE, c.session.passageConfig)
        assertTrue(fenceLogged())

        val d = rig(FidelityPolicy.WIDE, lSeam = { throw OutOfMemoryError("vm fault") })
        try {
            d.bridge.publishPassageConfig("queue")
            fail("a VirtualMachineError must propagate")
        } catch (_: OutOfMemoryError) {
        }
    }

    /**
     * TA1 (what tested): A getActiveSession seam that itself throws (the session lookup moved inside the
     *   try); asserts publishPassageConfig returns normally. A seam returning null (no session) returns
     *   without touching sliders.
     *
     * TA2 (user-observable): Between sessions (no live session) or on a fault in the session lookup, a
     *   queue edit or slider move cannot crash the service.
     *
     * TA3 (semantics): Preserves the fence covering the whole publish (Logis fold: getActiveSession inside
     *   the try).
     */
    @Test
    fun `a throwing or absent session lookup is fenced`() {
        val r = rig(FidelityPolicy.WIDE)
        val throwing: () -> StreamingSession? = { throw IllegalStateException("lookup fault") }
        set(r.bridge, QueueEventBridge::class.java, "getActiveSession", throwing)
        r.bridge.publishPassageConfig("queue")
        val none: () -> StreamingSession? = { null }
        set(r.bridge, QueueEventBridge::class.java, "getActiveSession", none)
        r.bridge.publishPassageConfig("queue")
        assertEquals(0, r.counts.l.get())
    }

    private fun pending(request: OneFilePlaybackRequest) = QueueEventBridge.PendingTransition(
        generation = 1L, newTrackOffsetFrames = 0L, newDurationFrames = 123L, trackName = request.displayName,
        request = request, sourceMetadata = null, fileDurationMs = null, fromTrack = null, epoch = 0,
        displayCommands = emptyList(),
    )

    private fun meta(path: DecoderPath, rate: Int) = SourceMetadata(
        codec = "X", codecClass = CodecClass.LOSSLESS, sampleRateHz = rate, bitDepth = 24, channelCount = 2,
        durationMs = 1L, decoderPath = path, bitrateKbps = null,
    )

    private fun nextFacts(r: Rig): PassageNextFacts? =
        QueueEventBridge::class.java.getDeclaredMethod("passageNextFacts", PacedStreamingSession::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, r.session) as PassageNextFacts?

    private fun sessionFacts(r: Rig): PassageSessionFacts =
        QueueEventBridge::class.java.getDeclaredMethod("passageSessionFacts", PacedStreamingSession::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, r.session) as PassageSessionFacts

    /**
     * TA1 (what tested): Calls the bridge's private passageNextFacts over a real three-track queue
     *   (A current, B next, C after) with zero, one and two stacked PendingTransition entries in
     *   pendingTransitions (the §TR6(a)-committed-not-yet-audible window); asserts each time that the
     *   entry id is the queue's next after the queue's current (B), and the duration is B's declared
     *   200 000 ms at 44.1 kHz, unaffected by the pending entries (their request, duration 123 frames
     *   and metadata are ignored). Feeds the facts through PassageEligibility.evaluate and asserts the
     *   config carries that id. A one-track queue returns null.
     *
     * TA2 (user-observable): The crossfade is aimed at the very track that will be written next after the
     *   one now being written, even while earlier boundaries are queued but not yet audible.
     *
     * TA3 (semantics): Preserves the writer-side pair ruling (G1a audit): the pair is the queue's current
     *   and next entries (§TR6(a) advances the pointer at commit), per "The config" and "Validation at the
     *   arm". Seam: bridge next-facts reader -> eligibility function.
     */
    @Test
    fun `the next-entry pair is writer-side with zero, one or two stacked pending transitions`() {
        val c = OneFilePlaybackRequest(id = 3, uriString = "file:///c.flac", displayName = "C", durationMs = 300_000L)
        val r = rig(FidelityPolicy.WIDE, queue = listOf(trackA(), trackB(), c))
        val pendings = ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>()
        set(r.bridge, QueueEventBridge::class.java, "pendingTransitions", pendings)
        val manager = QueueEventBridge::class.java.getDeclaredField("queueManager").also { it.isAccessible = true }.get(r.bridge) as QueueManager
        val expectedNext = manager.nextEntryId()
        assertNotNull(expectedNext)
        for (n in 0..2) {
            pendings.clear()
            repeat(n) { pendings.add(pending(if (it == 0) c else trackA())) }
            val facts = nextFacts(r)
            assertNotNull("pending=$n", facts)
            assertEquals("pending=$n", expectedNext, facts!!.entryId)
            assertEquals("pending=$n", 200_000L * 44_100L / 1000L, facts.durationFrames)
            val cfg = PassageEligibility.evaluate(
                FidelityPolicy.WIDE, { 6 }, { 0 },
                { PassageSessionFacts(true, true, 44_100, PassageSourceKind.PCM, 44_100, 4_410_000L) },
                { facts },
            )
            assertTrue(cfg.naturalEligible)
            assertEquals(expectedNext, cfg.nextEntryId)
        }
        val single = rig(FidelityPolicy.WIDE, queue = listOf(trackA()))
        assertNull(nextFacts(single))
    }

    /**
     * TA1 (what tested): Calls the bridge's private passageSessionFacts with a distinguishing set: session
     *   FLOAT32 at 44 100 Hz and a sink that is not a native RESERVOIR sink (floatPayloadDomain true,
     *   reservoirTransport false: asymmetric, so swapped booleans fail), queue current A declaring 100 000
     *   ms, a getCurrentTrackDurationFrames seam returning a different number (the audible-side value),
     *   prewarmSourceMetadata a DSF 11 289 600 Hz source; asserts floatPayloadDomain, outputRateHz, the
     *   outgoing duration equal to A's declared frames (writer-side, never the audible seam's), the DSD kind
     *   and the source rate. With prewarmSourceMetadata null it falls back to the diagnostics source (PCM
     *   kind, rate 0). A DOP-domain session reports floatPayloadDomain false.
     *
     * TA2 (user-observable): The crossfade decision is made against the track actually being written and
     *   its true format and length, so a DSD256 or high-rate pair is admitted or refused on the right
     *   facts.
     *
     * TA3 (semantics): Preserves the writer-side pair ruling and the admission table's inputs (campaign
     *   "Cap at admission"; the lock's "Close loop, open G1a" delegation).
     */
    @Test
    fun `passageSessionFacts reads the writer-side track and the session's own facts`() {
        val r = rig(FidelityPolicy.WIDE, queue = listOf(trackA(), trackB()))
        r.bridge.prewarmSourceMetadata = meta(DecoderPath.DSD_DSF_PARSER, 11_289_600)
        val f = sessionFacts(r)
        assertTrue(f.floatPayloadDomain)
        assertFalse(f.reservoirTransport)
        assertEquals(44_100, f.outputRateHz)
        assertEquals(100_000L * 44_100L / 1000L, f.outgoingDurationFrames)
        assertEquals(PassageSourceKind.DSD, f.sourceKind)
        assertEquals(11_289_600, f.sourceRateHz)
        assertEquals("the audible-side duration seam must not be read", 0, r.counts.duration.get())

        r.bridge.prewarmSourceMetadata = null
        val g = sessionFacts(r)
        assertEquals(PassageSourceKind.PCM, g.sourceKind)
        assertEquals(0, g.sourceRateHz)

        r.bridge.prewarmSourceMetadata = meta(DecoderPath.SOFTWARE_FLAC, 96_000)
        assertEquals(PassageSourceKind.PCM, sessionFacts(r).sourceKind)

        val dop = rig(FidelityPolicy.WIDE, domain = PipelineDomain.DOP, queue = listOf(trackA(), trackB()))
        assertFalse(sessionFacts(dop).floatPayloadDomain)
    }

    /**
     * TA1 (what tested): Allocates a PlaybackEngine bare, points its queueEventBridge field at the rigged
     *   bridge, and calls setPassageSliders(99, 99), (-5, -1), (7, 2); asserts the engine's live values
     *   clamp to 12/3, then 0/0, then 7/2, and that each call republished (the session's sentinel
     *   was replaced).
     *
     * TA2 (user-observable): A slider value outside its range can never give a crossfade longer than the
     *   mixer was built for (12 s natural, 3 s skip) nor a negative one.
     *
     * TA3 (semantics): Preserves F-II-6 (L 0-12, S 0-3) at the engine seam the settings surface and the
     *   process-start seed call, and "A slider change republishes the config". DECLARED fake: the
     *   Unsafe-allocated engine.
     */
    @Test
    fun `setPassageSliders clamps at the engine and republishes`() {
        val r = rig(FidelityPolicy.SOURCE_MATCHING)
        val engine = unsafe().allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val bridgeField = PlaybackEngine::class.java.declaredFields.single { it.name.startsWith("queueEventBridge") }
        bridgeField.isAccessible = true
        bridgeField.set(engine, r.bridge)
        fun live(name: String) = PlaybackEngine::class.java.getDeclaredField(name).also { it.isAccessible = true }.getInt(engine)
        engine.setPassageSliders(99, 99)
        assertEquals(12, live("transitionSecondsLive"))
        assertEquals(3, live("skipSecondsLive"))
        assertSame(PassageConfig.NONE, r.session.passageConfig)
        r.session.passageConfig = sentinel
        engine.setPassageSliders(-5, -1)
        assertEquals(0, live("transitionSecondsLive"))
        assertEquals(0, live("skipSecondsLive"))
        assertSame(PassageConfig.NONE, r.session.passageConfig)
        engine.setPassageSliders(7, 2)
        assertEquals(7, live("transitionSecondsLive"))
        assertEquals(2, live("skipSecondsLive"))
    }

    /**
     * TA1 (what tested): Under WIDE (the rigged bridge, test-owned slider seams) a writer thread runs 2000 times
     *   `underPassagePublishLock { set (L,S) = (-i,-i); publishPassageConfig("slider") }` while a second thread
     *   hammers `publishPassageConfig("boundary")`, both released by one CountDownLatch. The negative pair keeps
     *   `PassageEligibility.evaluate` on its early NONE return (no session-facts read, no fence log, no JNI), and the
     *   seams are read inside the publish. Asserts: (a) every seam read, on both threads, happens while the thread holds
     *   the bridge's `passagePublishLock` monitor (Thread.holdsLock; deterministic, fails at once if the publish is
     *   unlocked); (b) no read pair is torn (the L read and the S read of one publish always see the same writer
     *   step); (c) the pairs read by successive publishes never regress (a publisher holding a stale pair cannot
     *   read after a fresher one); (d) one last publish after the writer's final step reads the writer's last pair;
     *   (e) the second thread really ran (publishes exceed the writer's own) and the writer finished inside the timeout.
     * TA2 (user-observable): A slider moved in Settings while the queue advances (a boundary, a skip, a queue edit)
     *   is never overwritten by a publisher that read the old lengths, and the Engine never acts on one slider's new
     *   value paired with the other's old one.
     * TA3 (semantics): the Regent's 2026-11-05 "Cure it" (A4): the leaf monitor `passagePublishLock` wraps the whole
     *   publish; precedent `GainController.pushNormalizationLocked`/`normLock`. DECLARED LIMIT: the JVM cannot see the
     *   STORED config's order, since the only config reachable here is the shared NONE (the RESERVOIR fact is a JNI
     *   read; see the class KDoc) and `PacedStreamingSession` is final. So (a)-(c) prove the read side (reads are
     *   serialised, ordered and untorn); that the store sits inside the same monitor is the structural pin below. No
     *   claim is made that an unlocked build fails (b) or (c) on every run (the scheduler decides); it fails (a) on every
     *   run. Bounded: one run of 2000 steps, no stability loop. DECLARED fakes: the Unsafe-allocated bridge and
     *   session; the seam lambdas.
     */
    @Test
    fun `racing publishers read every pair under the publish monitor, untorn and in order`() {
        val r = rig(FidelityPolicy.WIDE, queue = null)
        val b = QueueEventBridge::class.java
        val monitor = b.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.get(r.bridge)
        val curL = java.util.concurrent.atomic.AtomicInteger(-1)
        val curS = java.util.concurrent.atomic.AtomicInteger(-1)
        val seenL = ThreadLocal<Int>()
        val unlocked = AtomicInteger()
        val torn = AtomicInteger()
        val regressed = AtomicInteger()
        val publishes = AtomicInteger()
        var lastStep = 0 // read and written only under the monitor
        val lSeam: () -> Int = {
            if (!Thread.holdsLock(monitor)) unlocked.incrementAndGet()
            val l = curL.get()
            seenL.set(l)
            l
        }
        val sSeam: () -> Int = {
            if (!Thread.holdsLock(monitor)) unlocked.incrementAndGet()
            val s = curS.get()
            if (s != seenL.get()) torn.incrementAndGet()
            if (-s < lastStep) regressed.incrementAndGet()
            lastStep = -s
            publishes.incrementAndGet()
            s
        }
        set(r.bridge, b, "getTransitionSecondsLive", lSeam)
        set(r.bridge, b, "getSkipSecondsLive", sSeam)

        val steps = 2000
        val start = CountDownLatch(1)
        val stop = AtomicBoolean(false)
        val hammer = Thread {
            start.await()
            while (!stop.get()) r.bridge.publishPassageConfig("boundary")
        }
        val writer = Thread {
            start.await()
            for (i in 1..steps) {
                r.bridge.underPassagePublishLock {
                    curL.set(-i)
                    curS.set(-i)
                    r.bridge.publishPassageConfig("slider")
                }
            }
        }
        hammer.start(); writer.start()
        start.countDown()
        writer.join(60_000)
        stop.set(true)
        hammer.join(10_000)
        assertFalse("the writer finished inside the timeout", writer.isAlive)
        assertFalse("the hammer stopped", hammer.isAlive)

        val before = lastStepAfter(r.bridge) { lastStep }
        assertEquals("the final publish reads the writer's last pair", steps, before)
        assertEquals("every read held the publish monitor", 0, unlocked.get())
        assertEquals("no torn (L,S) pair", 0, torn.get())
        assertEquals("pairs never regress across publishers", 0, regressed.get())
        assertTrue("the hammer published besides the writer", publishes.get() > steps)
        assertFalse("no fence log: the early NONE return, not a catch", fenceLogged())
        assertSame(PassageConfig.NONE, r.session.passageConfig)
    }

    /** One more publish from this thread, then [read] (the last pair any publish read). */
    private fun lastStepAfter(bridge: QueueEventBridge, read: () -> Int): Int {
        bridge.publishPassageConfig("boundary")
        return read()
    }

    /**
     * TA1 (what tested): Reads QueueEventBridge.kt and PlaybackEngine.kt as code (comment lines blanked) and asserts
     *   (a) `publishPassageConfig`'s whole body is ONE `synchronized(passagePublishLock) {` block (brace-matched, nothing
     *   outside it): `getActiveSession()`, `PassageEligibility.evaluate(`, the `catch (t: Throwable)` and the catch's
     *   `session?.passageConfig = PassageConfig.NONE` store are all inside it; (b) `underPassagePublishLock` is
     *   declared `internal fun <T> underPassagePublishLock(block: () -> T): T` and takes `synchronized(passagePublishLock`;
     *   (c) `passagePublishLock` is declared once; (d) `setPassageSliders`'s body is one `underPassagePublishLock {`
     *   block holding both @Volatile stores (`transitionSecondsLive =`, `skipSecondsLive =`) and `publishPassageConfig("slider")`.
     * TA2 (user-observable): Guards the cure against a later edit that moves the store or the catch's NONE out of the
     *   monitor, which would bring back the lost-slider-write race (a slider move overwritten by a boundary publish).
     * TA3 (semantics): A4 "Cure it" (2026-11-05); a source pin: proves where the monitor sits, not that it is held
     *   (the behavioural test above proves the read side). It does not prove the lock is a leaf: lock order is
     *   reviewed by reading, as for `normLock`.
     */
    @Test
    fun `the publish body and the setter's stores and publish sit inside the publish monitor`() {
        val bridge = ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt")).replace("\r\n", "\n")
        val engine = ShapedBitSources.code(ShapedBitSources.source("engine/PlaybackEngine.kt")).replace("\r\n", "\n")

        /** The text between the first `{` at or after the end of [open] minus one and its matching `}`. */
        fun block(src: String, open: String): String {
            val s = src.indexOf(open)
            assertTrue("`$open` exists", s >= 0)
            var depth = 0
            var i = src.indexOf('{', s + open.length - 1)
            val start = i
            while (i < src.length) {
                when (src[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return src.substring(start + 1, i) } }
                i++
            }
            throw AssertionError("unbalanced braces after `$open`")
        }

        val body = block(bridge, "internal fun publishPassageConfig(site: String) {")
        val lockOpen = "synchronized(passagePublishLock) {"
        assertEquals("the lock opens the body, once", 1, Regex(Regex.escape(lockOpen)).findAll(body).count())
        val locked = block(body, lockOpen)
        assertEquals("nothing but the lock block is in the body", "synchronized(passagePublishLock) {}", body.replace(locked, "").replace(Regex("\\s+"), " ").trim())
        for (stmt in listOf("getActiveSession()", "PassageEligibility.evaluate(", "catch (t: Throwable)", "session?.passageConfig = PassageConfig.NONE")) {
            assertTrue("`$stmt` is inside the lock", locked.contains(stmt))
        }

        assertEquals("the monitor is declared once", 1, Regex("""\bval passagePublishLock\b""").findAll(bridge).count())
        val decl = Regex("""internal fun <T> underPassagePublishLock\(block: \(\) -> T\): T[^\n]*""").findAll(bridge).toList()
        assertEquals(1, decl.size)
        val helperText = bridge.substring(decl.single().range.first).substringBefore("\n\n")
        assertTrue("the helper takes the same monitor", helperText.contains("synchronized(passagePublishLock"))

        val setter = block(engine, "fun setPassageSliders(transitionSeconds: Int, skipSeconds: Int) {")
        val underLock = block(setter, "underPassagePublishLock {")
        assertEquals("the setter is nothing but the lock block", "queueEventBridge.underPassagePublishLock {}", setter.replace(underLock, "").replace(Regex("\\s+"), " ").trim())
        for (stmt in listOf("transitionSecondsLive =", "skipSecondsLive =", "publishPassageConfig(\"slider\")")) {
            assertEquals("`$stmt` appears once in the setter", 1, Regex(Regex.escape(stmt)).findAll(setter).count())
            assertTrue("`$stmt` is inside the lock", underLock.contains(stmt))
        }
    }

    /**
     * TA1 (what tested): Reads QueueEventBridge.kt, PlaybackEngine.kt and PacedStreamingSession.kt as
     *   text and asserts each publish site exists: publishPassageConfig("boundary"), ("t14"), ("queue")
     *   in the bridge; ("start"), ("transport"), ("slider"), ("policy") in the engine; and that
     *   PacedStreamingSession declares `@Volatile internal var passageConfig: PassageConfig =
     *   PassageConfig.NONE`. LIMITS (declared): a presence tripwire, not an ordering proof.
     *
     * TA2 (user-observable): Guards against a publish site silently dropped in a later edit, which would
     *   leave a stale config armed across a boundary, skip, queue edit or slider move.
     *
     * TA3 (semantics): Preserves CII-0's enumerated publish sites (session start, every boundary, the T14
     *   ack, queue, policy, transport and slider changes) and the @Volatile NONE default.
     */
    @Test
    fun `every publish site and the volatile NONE default are present in source`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player"), File(it, "src/main/java/com/voxmachinaaudio/player")) }
            .first { it.isDirectory }
        fun text(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
        val bridge = text("engine/queue/QueueEventBridge.kt")
        val engine = text("engine/PlaybackEngine.kt")
        val session = text("engine/session/PacedStreamingSession.kt")
        for (s in listOf("boundary", "t14", "queue")) assertTrue("bridge site $s", bridge.contains("publishPassageConfig(\"$s\")"))
        for (s in listOf("start", "transport", "slider", "policy")) assertTrue("engine site $s", engine.contains("publishPassageConfig(\"$s\")"))
        assertTrue(session.contains("@Volatile internal var passageConfig: PassageConfig = PassageConfig.NONE"))
    }
}
