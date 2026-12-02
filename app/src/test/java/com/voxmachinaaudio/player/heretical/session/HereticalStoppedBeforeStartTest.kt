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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder
import com.voxmachinaaudio.player.heretical.dsd.DsdByteReader
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsd.HereticalNativeDsdSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Basshead's Benediction G4, Errant cure pass 2: a session `stop()`ped BEFORE `start()` is unable to open or start its sink.
 *
 * The worker releases a superseded build's built session in place by `stop(); start()` (the AudioTrack and DSD kinds). That is only safe if such a `start()` runs ONLY
 * the `finally` release: the sink is never opened or started (no AudioTrack for a track never heard), the source is closed, and the outcome is CANCELLED. The unreachable
 * state, "a session stopped before start opens its sink", is asserted unreachable; each test has its control (a session NOT stopped DOES open its sink), so the probe can fail.
 *
 * Observation:
 *  - DSD: [RecordingDsdSink] (a subclass of the open DSD sink, as the pacing test's fake) records open / start / close calls directly.
 *  - PCM: [HereticalAudioTrackSink] is final (no seam), so the REAL sink runs under Robolectric. `onRoutingChanged` fires only from a successful `open()` then `start()`
 *    (the initial route query), so an empty record proves `start()` was never reached; `open()` not being reached is pinned by the source order (see
 *    [com.voxmachinaaudio.player.heretical.HereticalQueueWorkerOneBuildTest], the pin on `if (stopRequested) return` before `sink.open()`). The sink's posture reads
 *    Closed after (close ran on a sink never opened).
 *
 * TA1: each test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalStoppedBeforeStartTest {

    private fun diag(dsd: Boolean) = HereticalDiagnosticsSnapshot(
        codec = null,
        sampleRateHz = if (dsd) 352_800 else 48_000,
        bitsPerSample = if (dsd) 1 else 16,
        isCodecWitnessed = false,
        deviceProductName = "FakeDevice",
        profile = null,
        isDsdSource = dsd,
        dsdRateLabel = if (dsd) "DSD64" else null,
        dsdFrequencyHz = if (dsd) 2_822_400L else 0L,
        sourceFormatLabel = if (dsd) "DSD64" else "FLAC",
        sourceBitsPerSample = if (dsd) 1 else 16,
    )

    // ------------------------------------------------------------------------------------------------------------------------------ PCM

    private class PcmRig {
        val routed = CopyOnWriteArrayList<HereticalRoute>()
        val source = PcmFixtureSource()
        val sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(48_000, AudioFormat.ENCODING_PCM_16BIT, 4096),
            preferredDevice = null,
            onRoutingChanged = { route, _ -> routed += route },
        )
    }

    private fun pcmSession(rig: PcmRig) = HereticalStreamingSession(
        sink = rig.sink,
        source = rig.source,
        targetFrames = 48_000L,
        sampleRateHz = 48_000,
        wakeLock = null,
        diagnosticSnapshot = diag(dsd = false),
        dispatchEvent = { },
    )

    /** TA1 (a, PCM): stopped before start, `start()` returns having opened and started nothing; source closed; CANCELLED. */
    @Test
    fun `a PCM session stopped before start never opens or starts its sink`() {
        val rig = PcmRig()
        val session = pcmSession(rig)
        session.stop()
        session.start()
        assertTrue("sink never reached start() (the initial route query never fired)", rig.routed.isEmpty())
        assertEquals("the sink was released (close ran on a never-opened sink)", HereticalPosture.Closed, rig.sink.postureFlow.value)
        assertEquals("the source was closed exactly once", 1, rig.source.closeCount.get())
        assertEquals(SessionOutcome.CANCELLED, session.terminalOutcome())
        assertEquals(SessionState.CANCELLED, session.state.value)
    }

    /** TA1 (a, PCM control): the same session NOT stopped opens and starts its sink (the probe above can fail). */
    @Test
    fun `control a PCM session not stopped opens and starts its sink`() {
        val rig = PcmRig()
        val session = pcmSession(rig)
        session.start()
        assertEquals("the sink was opened and started (the initial route query fired once)", 1, rig.routed.size)
        assertEquals("the source was closed exactly once", 1, rig.source.closeCount.get())
        assertEquals(SessionOutcome.COMPLETED, session.terminalOutcome())
    }

    // ------------------------------------------------------------------------------------------------------------------------------ DSD

    private fun dsdSession(sink: RecordingDsdSink, reader: CountingDsdReader) = HereticalDsdStreamingSession(
        sink = sink,
        source = HereticalNativeDsdSource(reader = reader, bitOrder = DsdBitOrder.MSB_FIRST),
        targetFrames = Long.MAX_VALUE / 2,
        sampleRateHz = 352_800,
        bitClockHz = 2_822_400,
        wakeLock = null,
        diagnosticSnapshot = diag(dsd = true),
        dispatchEvent = { },
    )

    /** TA1 (a, DSD): stopped before start, `start()` returns without opening or starting its sink; sink closed; source closed; CANCELLED. */
    @Test
    fun `a DSD session stopped before start never opens or starts its sink`() {
        val sink = RecordingDsdSink()
        val reader = CountingDsdReader(totalBytesPerChannel = 0)
        val session = dsdSession(sink, reader)
        session.stop()
        session.start()
        assertFalse("open() never called", sink.openCalled)
        assertFalse("start() never called", sink.startCalled)
        assertTrue("close() called (the finally release)", sink.closeCalled)
        assertEquals("the source was closed exactly once", 1, reader.closeCount.get())
        assertEquals(SessionOutcome.CANCELLED, session.terminalOutcome())
    }

    /** TA1 (a, DSD control): the same session NOT stopped opens and starts its sink. */
    @Test
    fun `control a DSD session not stopped opens and starts its sink`() {
        val sink = RecordingDsdSink()
        val reader = CountingDsdReader(totalBytesPerChannel = 0) // exhausted at once: the loop ends, the sink was still opened and started first
        val session = dsdSession(sink, reader)
        session.start()
        assertTrue("open() called", sink.openCalled)
        assertTrue("start() called", sink.startCalled)
        assertTrue(sink.closeCalled)
        assertEquals(1, reader.closeCount.get())
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------- fixtures

/** An exhausted-at-once integer source that counts closes. Shared with the worker's release test. */
internal class PcmFixtureSource : HereticalAudioSource {
    val closeCount = AtomicInteger(0)
    override val isExhausted: Boolean = true
    override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int = 0
    override fun close() { closeCount.incrementAndGet() }
}

/** A DSD reader that is exhausted when [totalBytesPerChannel] is 0 and counts closes. */
internal class CountingDsdReader(private val totalBytesPerChannel: Int) : DsdByteReader {
    val closeCount = AtomicInteger(0)
    override val channelCount: Int = 2
    override val dsdRateHz: Long = 2_822_400L
    override val dsdRate: DsdRate? = DsdRate.DSD64
    override val isSeekable: Boolean = false
    override val isExhausted: Boolean get() = totalBytesPerChannel <= 0
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = 0
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
    override fun close() { closeCount.incrementAndGet() }
}

/** A DSD sink that records its lifecycle calls and touches no AudioTrack (all lifecycle methods overridden, as the pacing test's fake). */
internal class RecordingDsdSink : HereticalDsdAudioTrackSink(
    bitClockHz = 2_822_400,
    channelCount = 2,
    probedMinBytes = 65_536,
    encodingDsd = 0,
    preferredDevice = null,
    onRoutingChanged = null,
) {
    @Volatile var openCalled = false
    @Volatile var startCalled = false
    @Volatile var closeCalled = false
    override val bytesPerFrame: Int get() = 2
    override val preferredDeviceId: Int? get() = null
    override val routedDevice: AudioDeviceInfo? get() = null
    private val posture = MutableStateFlow<HereticalPosture>(HereticalPosture.Resigned(RouteKind.WiredHeadset))
    override val postureFlow: StateFlow<HereticalPosture> = posture
    override fun open(): Result<RealizedFormat> {
        openCalled = true
        return Result.success(RealizedFormat(sampleRateHz = 352_800, encoding = 0, sharingMode = 1, bytesPerFrame = 2))
    }
    override fun start(): Result<Unit> { startCalled = true; return Result.success(Unit) }
    override fun pause(): Result<Unit> = Result.success(Unit)
    override fun resumePlayback(): Result<Unit> = Result.success(Unit)
    override fun stop(): Result<Unit> = Result.success(Unit)
    override fun close() { closeCalled = true; posture.value = HereticalPosture.Closed }
    override fun recreateForRecovery(): Result<Unit> = Result.failure(IllegalStateException("no recovery in tests"))
    override fun write(buffer: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int = sizeInBytes
}
