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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Held Start, the inline path (I1, I3): a launch reached inline from the StartTrack job, inside the bridge's outer
 * catch, whose pre-launch throws after its record exists is ended once, by the dispatcher's entry catch, and the bridge's catch
 * does not also fire.
 *
 * Harness: the [ResumedPrintSongIdBridgeTest] chain. The REAL `QueueEventBridge.executeQueueStartTrack` runs a DoP StartTrack
 * (classify, generation check, sidecar writes) and dispatches StartRequested; its `dispatchCoordinatorEvent` seam runs the REAL
 * `SessionCreationDispatcher.executeCreateSession(1)` inline on the StartTrack job, as `PlaybackEngine.dispatchEvent` runs the
 * coordinator's `CreateSession` there. The pre-launch fault is raised ONCE by the dispatcher's `consumePendingDvSnapshot` seam
 * (one-shot: the entry catch's skip calls it again). The bridge and the dispatcher record into SEPARATE lists, so either catch's
 * firing is seen by name. DECLARED fakes (TA3): the Unsafe bridge and dispatcher shells and their seam lambdas; the bridge's
 * `rejectionLadder` (an Unsafe shell runs no initializer) and `addCoordinatorError`; the dispatcher's recording seams; an Unsafe
 * orchestrator on the dispatcher holding only a request (the track the skip card names).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HeldStartInlineBridgeCatchTest {

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val pcmAlt: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val dopAlt: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
    private val dopCaps = DsdCapabilityScanner.DacDsdProfile(dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dopAlt))
    /** What escaped the StartTrack job (its catch included) into the scope's handler. */
    private val escaped = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, t -> escaped.add(t) })
    private var shell: WideDispatcherShell? = null

    private val bridgeCards = CopyOnWriteArrayList<String>()
    private val bridgeTerminals = CopyOnWriteArrayList<SessionOutcome>()
    private val dispatcherCards = CopyOnWriteArrayList<String>()
    private val dispatcherQueueTerminals = CopyOnWriteArrayList<SessionOutcome>()
    private val fault = AtomicReference<(() -> Exception)?>(null)

    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).also { it.isAccessible = true }

    /**
     * TA1 (what tested): the real bridge StartTrack dispatches StartRequested, which runs the real dispatcher launch inline on the
     *   StartTrack job; its pre-launch throws after the record. Requires: the dispatcher publishes exactly one coordinator
     *   terminal, SKIPPED, and one queue SKIPPED, with the skip card naming the track; the bridge's outer catch does not fire (no
     *   bridge card, no bridge SessionTerminated); nothing escapes the job. On 00c6fcf12 the throw reaches the bridge's catch:
     *   the bridge's card "Track skipped: file missing or deleted. Refresh the Census." and its SessionTerminated, nothing from
     *   the dispatcher.
     * TA2 (user-observable): a track whose start fails before launch on the ordinary path is skipped as before, and its skip card
     *   now names the track (campaign §4 second item).
     * TA3 (semantics): campaign §3.1, §4, invariants I1 (inline) and I3 (the bridge's catch still covers only its own body).
     *   DECLARED fakes: class KDoc.
     */
    @Test
    fun `an inline pre-launch throw is ended once by the dispatcher and the bridge's catch does not fire`() =
        inlineThrow(named = true, card = "Track skipped: A - Artist - file missing or deleted. Refresh the Census.")

    /**
     * TA1 (what tested): the same chain with NO orchestrator on the dispatcher, the realistic cold native/DoP start (the bridge
     *   sets none for a DSD StreamPayload): ended once by the dispatcher with the fallback card; the bridge's catch does not fire.
     *   On 00c6fcf12 the bridge's catch ends it with its own card.
     * TA2 (user-observable): a cold DSD start failing before launch shows "Track skipped - the file is missing or was deleted.
     *   Refresh the Census." (campaign §4, the no-request wording) and the queue moves on.
     * TA3 (semantics): campaign §4 second item; Juris P2 of the Veritas round. DECLARED fakes: class KDoc.
     */
    @Test
    fun `a cold DoP start with no orchestrator shows the fallback card, once, from the dispatcher`() =
        inlineThrow(named = false, card = "Track skipped - the file is missing or was deleted. Refresh the Census.")

    private fun inlineThrow(named: Boolean, card: String) {
        val profiles = listOf(pcmAlt, dopAlt)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline, live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING,
            dsdInfo = dsd64Info, dsdProfile = dopCaps, dvEnabled = false,
        ).also { shell = it }
        fun seam(name: String, value: Any?) = field(SessionCreationDispatcher::class.java, name).set(s.dispatcher, value)
        val holder = (unsafe.allocateInstance(OneFilePlaybackOrchestrator::class.java) as OneFilePlaybackOrchestrator).also {
            field(OneFilePlaybackOrchestrator::class.java, "request")
                .set(it, OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A", artist = "Artist"))
        }
        val orchestrator = if (named) holder else null
        seam("orchestrator", { orchestrator })
        seam("consumePendingDvSnapshot", { fault.getAndSet(null)?.let { throw it() }; null as Boolean? })
        seam("addCoordinatorError", { m: String -> dispatcherCards.add(m); Unit })
        seam("dispatchQueueEvent", { e: QueueEvent -> if (e is QueueEvent.SessionTerminated) dispatcherQueueTerminals.add(e.outcome); Unit })

        val bridge = WideBridgeRig.bridgeOver(s, scope, WideOutputTarget.AUTO, appContext = RuntimeEnvironment.getApplication())
        fun set(name: String, value: Any?) = field(QueueEventBridge::class.java, name).set(bridge, value)
        var orch: OneFilePlaybackOrchestrator? = null
        set("getOrchestrator", { orch })
        set("setOrchestrator", { o: OneFilePlaybackOrchestrator? -> orch = o })
        set("setFileMode", { _: Boolean -> })
        set("queueSessionGeneration", java.util.concurrent.atomic.AtomicLong(0L))
        set("setSessionDescription", { _: String? -> })
        set("setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
        set("setPendingDvSnapshot", { _: Boolean? -> })
        set("publishWorkflowSnapshot", { })
        set("rejectionLadder", RejectionLadder(threshold = 3))
        set("addCoordinatorError", { m: String -> bridgeCards.add(m); Unit })
        set("dispatchCoordinatorEvent", { e: CoordinatorEvent ->
            when (e) {
                // PlaybackEngine.dispatchEvent: the coordinator's CreateSession runs the dispatcher on this thread.
                is CoordinatorEvent.StartRequested -> { fault.set { IllegalStateException("provisional probe fault") }; s.dispatcher.executeCreateSession(1L) }
                is CoordinatorEvent.SessionTerminated -> bridgeTerminals.add(e.outcome)
                else -> Unit
            }
            Unit
        })

        val coordinator = field(QueueEventBridge::class.java, "queueCoordinator").get(bridge) as PlaybackQueueCoordinator
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A", artist = "Artist"),
            payload = SessionPayload.DopPayload(DsdByteSource(java.io.ByteArrayInputStream(ByteArray(0)), dsd64Info), dsd64Info, DsdRate.DSD64),
            generation = coordinator.currentGeneration.get(),
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
        val job = field(QueueEventBridge::class.java, "queueStartTrackJob").get(bridge) as Job
        runBlocking { withTimeout(20_000) { job.join() } }

        assertTrue("the dispatcher's launch ran (the fault was taken)", fault.get() == null)
        assertTrue("the bridge's catch raised no card: $bridgeCards", bridgeCards.isEmpty())
        assertTrue("the bridge's catch published no terminal: $bridgeTerminals", bridgeTerminals.isEmpty())
        assertTrue("nothing escaped the StartTrack job: $escaped", escaped.isEmpty())
        assertEquals("exactly one coordinator terminal, from the dispatcher", listOf("SKIPPED"), s.terminals.toList())
        assertEquals("the dispatcher's queue terminal", listOf(SessionOutcome.SKIPPED), dispatcherQueueTerminals.toList())
        assertEquals("the dispatcher's skip card names the track",
            listOf(card), dispatcherCards.toList())
    }
}
