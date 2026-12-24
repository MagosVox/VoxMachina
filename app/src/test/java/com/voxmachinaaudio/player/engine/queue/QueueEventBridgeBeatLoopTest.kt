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
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageStretchPlan
import com.voxmachinaaudio.player.engine.session.ScriptedUsbDeviceConnectionShadow
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The native sink as a ring: it holds up to six seconds (the crossfade asks for its guard, its prewarm time and its
 * held frames to be buffered), what is written beyond that has been heard, and once
 * nothing has been written for a second the rest has been heard too. It keeps every byte written and the boundary
 * markers; all else on the sink stays closed and inert.
 */
@Implements(className = "com.voxmachinaaudio.player.audio.NativeUsbByteSink", isInAndroidSdk = false)
class RingTransportSinkShadow {
    private val capacity = 6 * 44_100 * BYTES_PER_FRAME
    private var written = 0L
    private var lastWriteNs = System.nanoTime()
    private val markers = ArrayList<Pair<Int, Long>>()

    private fun depth(): Int =
        if (System.nanoTime() - lastWriteNs > 1_000_000_000L) 0 else minOf(written, capacity.toLong()).toInt()

    @Implementation
    fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) = Unit

    @Implementation
    fun notifySetCurResult(succeeded: Boolean) = Unit

    @Implementation
    fun write(buffer: PackedAudioBuffer) {
        bytes.write(buffer.bytes, 0, buffer.frameCount * BYTES_PER_FRAME)
        written += buffer.frameCount * BYTES_PER_FRAME
        lastWriteNs = System.nanoTime()
        // Back-pressure, about ten times faster than real time, so the loop's 100 ms polls see the ring.
        Thread.sleep(1)
    }

    @Implementation
    fun transportStrategy(): Int = 1

    @Implementation
    fun sourceDepthBytes(): Int = depth()

    @Implementation
    fun reservoirFillBytes(): Int = depth()

    @Implementation
    fun pipelineDepthBytes(): Int = depth()

    @Implementation
    fun reservoirCapacityBytes(): Int = capacity

    @Implementation
    fun setBoundaryMarker(epoch: Int) {
        markers.add(epoch to written)
    }

    @Implementation
    fun consumeBoundaryEvents(): IntArray? {
        val heard = written - depth()
        val due = markers.filter { it.second <= heard }
        markers.removeAll(due)
        return due.map { it.first }.toIntArray().takeIf { it.isNotEmpty() }
    }

    @Implementation
    fun workerTid(): Int = -1

    @Implementation
    fun lastHandshakeWaitMs(): Long = 0L

    @Implementation
    fun diagnostics(): TransportDiagnostics = TransportDiagnostics()

    @Implementation
    fun close() = Unit

    companion object {
        const val BYTES_PER_FRAME = 6
        @JvmStatic val bytes = ByteArrayOutputStream()
    }
}

/**
 * The beat-matched crossfade through the running pacing loop.
 *
 * RIG, real: [PacedStreamingSession.start] on a float payload, its pacing loop, host and assembler; the
 * [SwappablePcmSource] drain swap inside a [HotSwappableResamplerSource] (equal rates, so no kernel); the bridge's
 * publish of the config with its beat fetch, its float-swap staging, its commit and placement, and its audible-boundary
 * application into a real [EngineDiagnosticsPublisher].
 *
 * Declared fakes: the bridge is an allocated shell with stubbed lambdas; the beat resolver is a lambda returning fixed
 * grids (the service's database-backed one is not run); the USB connection is scripted; the sink is
 * [RingTransportSinkShadow]; both tracks are generated clicks, the outgoing on the left channel only and the incoming
 * on the right only, so each can be found in the mixed output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [ScriptedUsbDeviceConnectionShadow::class, RingTransportSinkShadow::class],
    instrumentedPackages = ["com.voxmachinaaudio.player.audio"],
)
class QueueEventBridgeBeatLoopTest {

    private val rate = 44_100
    private val frames = 9 * rate
    private val periodA = 0.5
    private val periodB = 0.525
    private val beatBackA = 0.25
    private val firstBeatB = 0.1
    private val scopeJob = Job()

    @After
    fun tearDown() = runBlocking { scopeJob.cancelAndJoin() }

    /** Clicks on one channel of a stereo track, the first at [first] frames and then every [period] frames. */
    private class Clicks(private val total: Int, private val channel: Int, private val first: Double, private val period: Double) :
        PcmFloatSource {
        override val sampleRateHz = 44_100
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var at = 0
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, total - at).coerceAtLeast(0)
            for (i in 0 until n) {
                val since = (at + i - first) % period
                val on = at + i >= first && since < 64.0
                target[2 * i] = 0f
                target[2 * i + 1] = 0f
                if (on) target[2 * i + channel] = if (since.toInt() % 8 < 4) 0.8f else -0.8f
            }
            at += n
            return n
        }
        override fun close() = Unit
    }

    private fun session(source: PcmFloatSource): PacedStreamingSession {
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
            source = source, sink = NativeUsbByteSink(), targetFrames = frames.toLong(),
            wakeLock = null, postSetCurDelayOverrideMs = 0L,
        ).also { it.policyClassifiedUnder = FidelityPolicy.WIDE }
    }

    private fun track(id: Long) =
        OneFilePlaybackRequest(id = id, uriString = "file:///$id.flac", displayName = "$id", durationMs = 9_000L)

    private class Run(
        val error: String?,
        val written: Long,
        val emitted: Long,
        val target: Long,
        val preRoll: Long,
        val stretch: CrossfadeStretch?,
        val stretchBeforeBoundary: CrossfadeStretch?,
        val boundaries: Int,
        val mixStart: Long,
        val mixEnd: Long,
        val left: FloatArray,
        val right: FloatArray,
    )

    private fun play(withBeats: Boolean): Run {
        RingTransportSinkShadow.bytes.reset()
        val a = track(1L)
        val b = track(2L)
        val queue = QueueManager(listOf(a, b, track(3L)))
        val coordinator = PlaybackQueueCoordinator(queue)
        val clicksA = Clicks(frames, 0, (frames - beatBackA * rate) % (periodA * rate), periodA * rate)
        val swappable = SwappablePcmSource(clicksA)
        val hot = HotSwappableResamplerSource(
            inner = swappable, inputRateHz = rate, outputRateHz = rate, filterMode = ResamplerFilterMode.MATHEMATICAL,
        )
        val session = session(hot)
        val publisher = EngineDiagnosticsPublisher()
        val bridge = ModulatedBuilderHarness.wideShell()
        val meta = ModulatedBuilderHarness.meta().copy(sampleRateHz = rate, decoderPath = DecoderPath.SOFTWARE_FLAC)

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
        set("getTransitionSecondsLive", { 2 })
        set("getSkipSecondsLive", { 0 })
        val resolver: suspend (Long) -> TempoGrid? = { id ->
            if (!withBeats) null else grid(if (id == 1L) BeatGrid(periodA, beatBackA) else BeatGrid(periodB, firstBeatB))
        }
        set("resolveTempoGridLive", resolver)

        val clicksB = Clicks(frames, 1, firstBeatB * rate, periodB * rate)
        val pipelineB = BufferedSourcePipeline.Pipeline(
            source = clicksB, producerThread = Thread { }, format = SourceFormat(rate, 2, 24),
            readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = clicksB,
            buffer = PcmFloatBuffer(2, 1024),
        )
        val payload = SessionPayload.FloatPayload(pipelineB)
        val generation = coordinator.currentGeneration.get()

        fun method(name: String) =
            QueueEventBridge::class.java.declaredMethods.single { it.name == name }.also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val commit = method("buildDrainSwapCommit").invoke(
            bridge, session, 0, false, a, null, b.displayName, b, generation, payload, meta, 9_000L, null, null,
        ) as (Long) -> Unit
        val stageLocked: (() -> Unit) -> Boolean = { stage -> stage(); true }
        method("stageFloatSwap").invoke(
            bridge,
            QueueCommand.SwapSource(fromTrack = a, request = b, payload = payload, generation = generation),
            session, payload, frames.toLong(), generation, b.displayName, { coordinator.currentGeneration.get() },
            false, commit, stageLocked,
        )

        var stretch: CrossfadeStretch? = null
        var before: CrossfadeStretch? = null
        var boundaries = 0
        var mixStart = -1L
        var mixEnd = -1L
        session.onTransportSettled = { bridge.publishPassageConfig("start") }
        session.onBoundaryReached = { epoch ->
            before = publisher.diagnostics.value.passageStretch
            mixStart = session.passageMixStartFrames
            mixEnd = session.passageMixEndFrames
            bridge.handleBoundaryEvent(epoch)
            stretch = publisher.diagnostics.value.passageStretch
            boundaries++
        }

        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread({ session.start() }, "beat-loop-session")
        worker.setUncaughtExceptionHandler { _, t -> failure.set(t) }
        worker.start()
        try {
            worker.join(20_000)
            assertTrue("the session must run to its end", !worker.isAlive)
        } finally {
            session.stop()
            worker.join(5_000)
        }
        failure.get()?.let { throw it }

        val bytes = RingTransportSinkShadow.bytes.toByteArray()
        val total = bytes.size / RingTransportSinkShadow.BYTES_PER_FRAME
        fun channel(c: Int) = FloatArray(total) { f ->
            val o = f * 6 + c * 3
            ((bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or (bytes[o + 2].toInt() shl 16)) /
                8_388_608f
        }
        val emitted = session.framesEmitted
        return Run(
            error = session.lastError(),
            written = total.toLong(),
            emitted = emitted,
            target = (PacedStreamingSession::class.java.getDeclaredField("_targetFrames")
                .also { it.isAccessible = true }.get(session) as AtomicLong).get(),
            preRoll = total - emitted,
            stretch = stretch,
            stretchBeforeBoundary = before,
            boundaries = boundaries,
            mixStart = mixStart,
            mixEnd = mixEnd,
            left = channel(0),
            right = channel(1),
        )
    }

    private fun grid(beat: BeatGrid) =
        TempoGrid(head = beat, tail = beat, firstBlockEndSec = 0.0, blockStepSec = 0.0, blocks = emptyList())

    /** The frames at which a click starts in [signal] between [from] and [to]. */
    private fun onsets(signal: FloatArray, from: Int, to: Int): List<Int> {
        val found = ArrayList<Int>()
        var f = from
        while (f < to) {
            if (kotlin.math.abs(signal[f]) > 0.03f) {
                found += f
                f += rate / 5
            } else {
                f++
            }
        }
        return found
    }

    /** For each incoming click in the middle of the overlap, the distance to the nearest outgoing one, in ms. */
    private fun gapsMs(run: Run, start: Long, span: Long): List<Double> {
        val from = (run.preRoll + start + span / 10).toInt()
        val to = (run.preRoll + start + span * 8 / 10).toInt()
        val outgoing = onsets(run.left, from - rate / 4, to + rate / 4)
        return onsets(run.right, from, to).map { b -> outgoing.minOf { kotlin.math.abs(it - b) } * 1000.0 / rate }
    }

    /**
     * TA1: two 9 s click tracks at 120 and 114.3 BPM, a 2 s fade, played by the running loop with the bridge's beat
     *   fetch, staging, commit, placement and boundary; asserts the arm happens once at A - h, the target ends at
     *   A - h + B and every frame of it is written, the marker covers round(h * 1.05), each incoming click in the middle
     *   of the overlap has an outgoing click within 10 ms, and the stretch appears in the diagnostics at the audible
     *   boundary and not before.
     * TA2: two tracks of different tempo crossfade with their beats together, and the screens say the outgoing one was
     *   stretched when the listener hears the change.
     * TA3: regression guard on every link between the fetched beats and the heard mix; fakes as the class states.
     */
    @Test
    fun `the running loop matches the beats of two tracks`() {
        val run = play(withBeats = true)
        assertNull(run.error)
        assertEquals("one audible boundary", 1, run.boundaries)
        assertNull("not shown before the boundary", run.stretchBeforeBoundary)
        val stretch = run.stretch
        assertNotNull("a plan was latched and reached the diagnostics", stretch)
        assertEquals(periodB / periodA, stretch!!.stretch, 1e-9)
        val h = stretch.heldFrames.toLong()
        val span = PassageStretchPlan.spanFor(h, stretch.stretch)
        assertEquals(frames - h + frames, run.target)
        assertEquals(run.target, run.emitted)
        assertEquals(frames - h, run.mixStart)
        assertEquals(frames - h + span, run.mixEnd)
        val gaps = gapsMs(run, run.mixStart, span)
        assertTrue("at least two beats overlap: $gaps", gaps.size >= 2)
        assertTrue("every beat coincides: $gaps ms", gaps.all { it <= 10.0 })
    }

    /**
     * TA1: the same run with a resolver that knows no beats; asserts the fade still happens (the target loses its 2 s of
     *   frames and the marker covers the same), no stretch reaches the diagnostics, and the clicks of the two tracks do
     *   not all coincide.
     * TA2: a pair without beats crossfades as it always has.
     * TA3: the control for the test above: its coincidence check fails on an unmatched fade.
     */
    @Test
    fun `without beats the same run is the plain fade`() {
        val run = play(withBeats = false)
        assertNull(run.error)
        assertEquals(1, run.boundaries)
        assertNull(run.stretch)
        val fade = 2L * rate
        assertEquals(frames - fade + frames, run.target)
        assertEquals(run.target, run.emitted)
        assertEquals(frames - fade, run.mixStart)
        assertEquals(frames.toLong(), run.mixEnd)
        val gaps = gapsMs(run, run.mixStart, fade)
        assertTrue("an unmatched pair drifts apart: $gaps ms", gaps.any { it > 10.0 })
    }
}
