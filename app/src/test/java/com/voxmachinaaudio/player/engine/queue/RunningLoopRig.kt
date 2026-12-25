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

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter


/**
 * A running float-payload session over [RingTransportSinkShadow] with a queue bridge wired to it, shared by the tests
 * that play tracks through the pacing loop. The bridge is an allocated shell with stubbed lambdas and the USB
 * connection is scripted; the session, its host and assembler, the swap sources and the bridge's own methods are real.
 * A test using it instruments `com.voxmachinaaudio.player.audio` and names both shadows in its `@Config`.
 */
internal class RunningLoopRig(private val scopeJob: Job) {
    val rate = 44_100

    fun session(source: PcmFloatSource, targetFrames: Long): PacedStreamingSession {
        val iface: UsbInterface = ReflectionHelpers.callConstructor(
            UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(String::class.java, "AS"),
            ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_CLASS_AUDIO),
            ClassParameter.from(Int::class.javaPrimitiveType, 0x02),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
        )
        val device: UsbDevice = ReflectionHelpers.callConstructor(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(iface))
        val connection: UsbDeviceConnection = ReflectionHelpers.callConstructor(
            UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device),
        )
        val shadow = Shadow.extract<ScriptedUsbDeviceConnectionShadow>(connection)
        shadow.events = CopyOnWriteArrayList()
        shadow.getCurAnswers = listOf(rate)
        val profile = DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, channelCount = 2, subslotSize = 3,
            bitResolution = 24, maxPacketSize = 294, sampleRates = setOf(rate), isUac1 = true,
            endpointSamplingFreqControl = true,
        )
        val spec = StreamSpec(
            sampleRateHz = rate, channelCount = 2, subslotSize = 3, bitResolution = 24,
            payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 294,
        )
        return PacedStreamingSession(
            device = device, connection = connection, profile = profile, spec = spec,
            source = source, sink = NativeUsbByteSink(), targetFrames = targetFrames,
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
        ).also { it.policyClassifiedUnder = FidelityPolicy.WIDE }
    }

    fun track(id: Long, durationMs: Long) =
        OneFilePlaybackRequest(id = id, uriString = "file:///$id.flac", displayName = "$id", durationMs = durationMs)

    class Rig(
        val session: PacedStreamingSession,
        val bridge: QueueEventBridge,
        val publisher: EngineDiagnosticsPublisher,
        val coordinator: PlaybackQueueCoordinator,
        val swappable: SwappablePcmSource,
        val meta: SourceMetadata,
        val a: OneFilePlaybackRequest,
        val b: OneFilePlaybackRequest,
    )

    /** A playing session on track A with B next, the bridge wired to it with the given sliders and beat resolver. */
    fun rig(
        clicksA: PcmFloatSource, targetFrames: Long, durationMs: Long, transitionSeconds: Int, skipSeconds: Int,
        inputRate: Int = 44_100, decoderPath: DecoderPath = DecoderPath.SOFTWARE_FLAC,
        resampler: ((PcmFloatSource, ResamplePlan) -> PcmFloatSource)? = null,
        setup: (PacedStreamingSession) -> Unit = {},
        mimeType: String? = null, codec: String? = null, resolver: suspend (Long) -> TempoGrid?,
    ): Rig {
        RingTransportSinkShadow.Ring.reset()
        val (a, b, c) = (1L..3L).map { track(it, durationMs).copy(mimeType = mimeType) }
        val queue = QueueManager(listOf(a, b, c))
        val coordinator = PlaybackQueueCoordinator(queue)
        val swappable = SwappablePcmSource(clicksA)
        val hot = if (resampler == null) {
            HotSwappableResamplerSource(
                inner = swappable, inputRateHz = inputRate, outputRateHz = rate, filterMode = ResamplerFilterMode.MATHEMATICAL,
            )
        } else {
            HotSwappableResamplerSource(swappable, inputRate, rate, ResamplerFilterMode.MATHEMATICAL, resampler)
        }
        val session = session(hot, targetFrames).also(setup)
        val publisher = EngineDiagnosticsPublisher()
        val bridge = ModulatedBuilderHarness.wideShell()
        val meta = ModulatedBuilderHarness.meta().copy(sampleRateHz = rate, decoderPath = decoderPath)
            .let { if (codec == null) it else it.copy(codec = codec) }

        fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
        fun set(name: String, value: Any?) =
            QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
        for (hook in listOf(
            "onDrainSwapSourceAdvanced", "stageNormalizationAround", "onNormalizationBoundaryPushed", "onTemperedJoin",
            "onNormalizationBoundaryReached", "onTemperedBoundaryReached", "onHardwareRgBoundary",
            "onSwapSourceShapePublished", "onDrainSwapResamplerCommitted",
        )) set(hook, null)
        set("scope", CoroutineScope(Dispatchers.Default + scopeJob))
        set("diagnosticsPublisher", publisher)
        set("stagedDrainExtension", AtomicReference<Any?>(null))
        set("queueSessionGeneration", AtomicLong(-1L))
        set("queueManager", queue)
        set("queueCoordinator", coordinator)
        set("queueLock", Any())
        set("cancellationEpoch", AtomicInteger(0))
        set("pendingTransitionCount", AtomicInteger(0))
        set("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        set("prewarmSourceMetadata", meta)
        val ignore: (Any?) -> Unit = {}
        for (name in listOf(
            "setActiveTrackUriString", "setActiveTrackServerId", "setActiveTrackMimeType",
            "setActiveTrackServerDeclaredTranscode", "setSessionDescription", "setActiveSessionPipeline",
            "setTrackOffsetFrames", "setCurrentTrackDurationFrames", "setScrobbleEndedViaTransition",
            "setActiveScrobbleMetadata",
        )) set(name, ignore)
        set("getTrackOffsetFrames", { 0L })
        set("getScrobbleListener", { null })
        set("getActiveSession", { session })
        set("getActiveSwappableSource", { swappable })
        set("getSessionResampler", { hot })
        set("getActiveSessionPipeline", { null })
        set("getActiveDsdPcmPipeline", { null })
        set("getCurrentRegimeSelection", { null })
        set("getActiveFidelityPolicy", { FidelityPolicy.WIDE })
        set("getReplayGainDbForHvc", { 0f })
        set("getPassageLevelLinear", { 1f })
        set("underPassageNormLock", { body: () -> Unit -> body() })
        set("getLeadingHardwareSnapshot", { null })
        set("getTransitionSecondsLive", { transitionSeconds })
        set("getSkipSecondsLive", { skipSeconds })
        set("resolveTempoGridLive", resolver)
        session.onTransportSettled = { bridge.publishPassageConfig("start") }
        return Rig(session, bridge, publisher, coordinator, swappable, meta, a, b)
    }

    fun method(name: String) =
        QueueEventBridge::class.java.declaredMethods.single { it.name == name }.also { it.isAccessible = true }

    fun pipeline(source: PcmFloatSource, sourceRate: Int = rate) = BufferedSourcePipeline.Pipeline(
        source = source, producerThread = Thread { }, format = SourceFormat(sourceRate, 2, 24),
        readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = source,
        buffer = PcmFloatBuffer(2, 1024),
    )

    /** The two channels of everything the ring holds as heard. */
    fun channels(): Pair<FloatArray, FloatArray> {
        val bytes = RingTransportSinkShadow.Ring.output()
        val total = bytes.size / RingTransportSinkShadow.BYTES_PER_FRAME
        fun channel(c: Int) = FloatArray(total) { f ->
            val o = f * 6 + c * 3
            ((bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or (bytes[o + 2].toInt() shl 16)) /
                8_388_608f
        }
        return channel(0) to channel(1)
    }

    class Skip(
        val cutFrame: Int, val withdrawal: RingTransportSinkShadow.Withdrawal, val left: FloatArray, val right: FloatArray,
    )

    /** A session on its thread, held where the test wants it; [finish] lets it run out and rethrows what it threw. */
    inner class Running(val rig: Rig) {
        private val failure = AtomicReference<Throwable?>(null)
        val worker = Thread({ rig.session.start() }, "skip-loop-session").also {
            it.setUncaughtExceptionHandler { _, t -> failure.set(t) }
        }

        fun finish() {
            RingTransportSinkShadow.Ring.release()
            worker.join(20_000)
            val ran = !worker.isAlive
            rig.session.stop()
            worker.join(5_000)
            assertTrue("the session must run to its end", ran)
            failure.get()?.let { throw it }
            assertNull(rig.session.lastError())
        }

        fun abort() {
            RingTransportSinkShadow.Ring.release()
            rig.session.stop()
            worker.join(5_000)
        }
    }

    /** Starts the session with a ring of [ringMs] and holds the writer [writtenSeconds] of output in. */
    fun startHeld(rig: Rig, writtenSeconds: Double, ringMs: Int): Running {
        val ring = RingTransportSinkShadow.Ring
        ring.capacity = ringMs * rate / 1000 * RingTransportSinkShadow.BYTES_PER_FRAME
        ring.quietNs = 200_000_000L
        ring.quietBeforeCutNs = 5_000_000_000L
        ring.hold((writtenSeconds * rate).toLong() * RingTransportSinkShadow.BYTES_PER_FRAME)
        set(rig.bridge, "tappedSkip", AtomicReference<Any?>(null))
        set(rig.bridge, "commitGuardLock", Any())
        set(rig.bridge, "setActiveSessionPipeline", { _: Any? -> })
        set(rig.bridge, "getPassageNormalizationOnWire", { false })
        set(rig.bridge, "getPassageHeardHardwareSnapshot", { null })
        val running = Running(rig)
        running.worker.start()
        ring.awaitHeld()
        assertTrue("the skip segment is adopted", rig.session.skipFadeReady)
        return running
    }

    /** The cut's frame, from the incoming-from-zero count of the outgoing track, were the writer to be cut now. */
    fun cutIfTappedNow(drainFrames: Int = 0): Long {
        val ring = RingTransportSinkShadow.Ring
        val guard = rate / 5
        return ring.written / RingTransportSinkShadow.BYTES_PER_FRAME - ring.capacity / RingTransportSinkShadow.BYTES_PER_FRAME +
            drainFrames + guard - rate / 10
    }

    /**
     * Next, as the bridge does it: the tap's decision and stamp, the beat read completing when [awaitBeats], and the cut's
     * enqueue with [levelAtMix]. A tap with no decision (a fade already running) still enqueues the cut.
     */
    fun tapNext(
        rig: Rig, to: OneFilePlaybackRequest, incoming: PcmFloatSource, target: Long, awaitBeats: Boolean,
        levelAtMix: Any? = null, incomingRate: Int = rate,
    ) {
        val next: () -> OneFilePlaybackRequest? = { to }
        val decided = method("skipFadeAtTap").invoke(rig.bridge, next)
        if (decided != null) method("stampSkipFade").invoke(rig.bridge, decided)
        if (decided != null && awaitBeats) {
            val stamp = (field(rig.bridge, "tappedSkip") as AtomicReference<*>).get()!!
            val read = stamp.javaClass.getDeclaredField("beats").also { it.isAccessible = true }.get(stamp)!!
            val match = read.javaClass.getDeclaredField("match").also { it.isAccessible = true }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (match.get(read) == null && System.nanoTime() < deadline) Thread.sleep(2)
            assertNotNull("both grids are read", match.get(read))
        }
        val build = PrewarmController.PipelineBuildResult(
            payload = SessionPayload.FloatPayload(pipeline(incoming, incomingRate)), regime = null,
            sourceMetadata = rig.meta, targetFrames = target,
        )
        val ack = method("enqueueImmediateCutUnderGuard")
            .invoke(rig.bridge, rig.session, build, target, to.uriString, null, null, levelAtMix)
        assertNotNull("the cut is enqueued", ack)
    }

    /**
     * A plays, the writer is held [writtenSeconds] of output in, Next is tapped and the cut to B enqueued, and the session
     * plays B to its end.
     */
    fun skip(rig: Rig, clicksB: PcmFloatSource, targetB: Long, writtenSeconds: Double, ringMs: Int = 6_000): Skip {
        val running = startHeld(rig, writtenSeconds, ringMs)
        try {
            tapNext(rig, rig.b, clicksB, targetB, awaitBeats = false)
            running.finish()
        } finally {
            running.abort()
        }
        return heard()
    }

    fun heard(): Skip {
        val withdrawal = RingTransportSinkShadow.Ring.withdrawals.first()
        val (left, right) = channels()
        return Skip((withdrawal.cutByte / RingTransportSinkShadow.BYTES_PER_FRAME).toInt() - rate / 10, withdrawal, left, right)
    }

    fun field(bridge: QueueEventBridge, name: String): Any? =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(bridge)

    fun set(bridge: QueueEventBridge, name: String, value: Any?) =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)

}
