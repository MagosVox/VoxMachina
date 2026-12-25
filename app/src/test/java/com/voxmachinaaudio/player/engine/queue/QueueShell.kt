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
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.ExtendableDsdReader
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.SessionPayload
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Every draw is 0, so the permutation of a queue can be worked out by hand: 0, 2, 3, ..., n-1, 1 from the first track. */
internal class ZeroRandom : Random() {
    override fun nextBits(bitCount: Int): Int = 0
}

/**
 * The real queue bridge over an Unsafe-allocated shell (field initialisers skipped, so every field a test drives is set
 * by hand), with a real [QueueManager], [PlaybackQueueCoordinator], [EngineDiagnosticsPublisher] and swappable source.
 * DECLARED fakes: the shell; the seam lambdas; the restart seam (recording). The scope drops whatever is launched on it
 * without its own dispatcher (the cold start and the prewarm collector), and runs what names one.
 *
 * [stage] is the state of the continuation ticket the swappable holds: "staged", "primed", "crossed" or "committed"
 * (none held).
 */
internal class QueueShell(
    val manager: QueueManager,
    stage: String = "committed",
    ends: (suspend (List<Long>) -> Any)? = null,
) {
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    var policy = FidelityPolicy.WIDE
    var usbOwns = true
    var transitionSeconds = 0
    var skipSeconds = 2
    /** The Android path as the arrangement sees it; null when it does not own the output. */
    var lane: LaneShuffle? = null
    var session: PacedStreamingSession? = null

    val coordinator = PlaybackQueueCoordinator(manager)
    val publisher = EngineDiagnosticsPublisher()
    val restarts = mutableListOf<String>()
    val stops = AtomicInteger(0)
    val coldStarts = mutableListOf<String>()

    /** What escaped a launched coroutine. */
    val escaped = CopyOnWriteArrayList<Throwable>()

    /** The published queue snapshot as it stood at the instant each cold restart was requested. */
    val publishedAtRestart = mutableListOf<QueueSnapshot?>()

    val swappable = SwappablePcmSource(SilentSource())
    lateinit var reader: ExtendableDsdReader
    lateinit var ticket: DsdContinuationTicket

    val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge

    private class SilentSource : PcmFloatSource {
        override val sampleRateHz = 1_000
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() = Unit
    }

    fun set(name: String, value: Any?) =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)

    fun field(name: String): Any? =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(bridge)

    fun setSessionActive(active: Boolean) =
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }
            .set(coordinator, active)

    fun setCutPending(pending: Boolean) =
        PlaybackQueueCoordinator::class.java.getDeclaredField("_immediateCutPending").also { it.isAccessible = true }
            .set(coordinator, pending)

    /** Stage a continuation in the swappable and move it to [stage]. */
    fun stage(stage: String) {
        reader = ExtendableDsdReader(2, 100)
        ticket = DsdContinuationTicket(
            requireNotNull(com.voxmachinaaudio.player.audio.dsd.primedDsdReader(reader)), DsdJoinKey(5_644_800L, 2),
        ) { true }
        // "committed": the window has closed - the swappable holds no ticket (the commit clears it), so none is staged.
        // Otherwise staged FIRST (the bridge's order), then primed / crossed by hand.
        if (stage != "committed") check(swappable.stageContinuation(ticket, 100L, 0L, { 0L }, onSwapCommitted = { }, onDead = null))
        if (stage == "crossed") check(ticket.cross() != null)
    }

    /** A live Wide session that is not paused, so that a pick cuts over. */
    fun playingSession() {
        val live = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        fun of(name: String, value: Any?) =
            PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(live, value)
        val spec = StreamSpec(
            sampleRateHz = 8_000, channelCount = 2, subslotSize = 2, bitResolution = 16,
            payloadFormat = PayloadFormat.S16_LE, endpointAddress = 7, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
        )
        of("spec", spec)
        of("passageConfig", PassageConfig.NONE)
        of("drainCommits", AtomicLong(0L))
        of("_currentTrackGeneration", AtomicLong(0L))
        of("pauseRequested", AtomicBoolean(false))
        of("_targetFrames", AtomicLong(1_000L))
        of("_drainSwapPending", AtomicBoolean(false))
        of("pipelineDomain", PipelineDomain.DOP)
        session = live
        set("getActiveSessionSpec", { spec })
        setSessionActive(true)
        set("queueMode", true)
    }

    init {
        stage(stage)
        setSessionActive(true)
        set("passagePublishLock", Any())
        set("pendingTransitionCount", AtomicInteger(0))
        set("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        set("cancellationEpoch", AtomicInteger(0))
        set("getActiveSession", { session })
        set("getActiveSwappableSource", { swappable })
        set("getActiveSwappableByteSource", { null })
        set("getActiveSwappableDsdByteSource", { null })
        set("stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))
        set("queueManager", manager)
        set("queueCoordinator", coordinator)
        set("queueLock", Any())
        set("diagnosticsPublisher", publisher)
        set("queueMode", true)
        set("pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        set("prewarmController", PrewarmController(
            pipelineBuilder = { _, _ -> error("no prewarm is built in this rig") },
            currentGeneration = coordinator.currentGeneration,
        ))
        set("requestRestartCurrentCold", { reason: String -> restarts.add(reason); publishedAtRestart.add(publisher.diagnostics.value.queue); Unit })
        // The cold-start door of a current-track removal (StopSession then StartTrack): the stop is counted and the start job is launched on a scope that drops its work.
        set("scope", CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { coldStarts.add("start job dropped") }
        } + CoroutineExceptionHandler { _, t -> escaped.add(t) }))
        set("getActiveSessionSpec", { null as StreamSpec? })
        set("dispatchCoordinatorEvent", { e: CoordinatorEvent -> if (e == CoordinatorEvent.StopRequested) stops.incrementAndGet(); Unit })
        set("setPendingStartSeekFrame", { _: Long? -> })
        set("setPendingStartSeekPositionMs", { _: Long? -> })

        // A queue start, a cut and an audible boundary.
        set("tappedSkip", AtomicReference<Any?>(null))
        set("_isPrewarmActive", MutableStateFlow(false))
        set("activePrewarmedPayload", AtomicReference<SessionPayload?>(null))
        set("queueSessionGeneration", AtomicLong(-1L))
        set("setRecoveryBookmark", { _: Any? -> })
        set("setPendingRecoverySeekMs", { _: Long? -> })
        set("getTrialJob", { Job() })
        set("getWideOutputTargetLive", { com.voxmachinaaudio.player.common.WideOutputTarget.AUTO })
        set("getCurrentSpec", { throw CancellationException("test: the cut's build ends") })
        set("setTrackOffsetFrames", { _: Any? -> })
        set("setCurrentTrackDurationFrames", { _: Any? -> })
        set("getScrobbleListener", { null })
        set("setScrobbleEndedViaTransition", { _: Boolean -> })
        set("setActiveScrobbleMetadata", { _: Any? -> })

        // The arrangement of a shuffle by tempo.
        set("getActiveFidelityPolicy", { policy })
        set("getTransitionSecondsLive", { transitionSeconds })
        set("getSkipSecondsLive", { skipSeconds })
        set("usbOwnsOutputLive", { usbOwns })
        set("resolveTempoEndsLive", ends)
        set("getLaneShuffle", { lane })
    }
}
