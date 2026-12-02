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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Unfolded Descent, G2-B (and its coda): the plain-JVM SCENE the join tests share ([DsdJoinPipelineTest], [DsdReservoirHoldTest], [DsdJoinCodaTest]): track A in the REAL join-capable producer
 * ([BufferedDsdPcmPipeline] with its [DsdJoinHost]), a consumer-side [SwappablePcmSource] over its ring, and a ticket factory for track B. Small scale (a 1 kHz "output rate", chunks of 100 frames, L_min 250
 * frames) so a scene runs in well under a second; time is the real clock, bounded by deadlines. Fakes: [ExtendableDsdReader] (bytes) and [JoinDecimator] (the byte- and history-dependent decimator fake), both in
 * `JoinFakes.kt`.
 *
 * The host is a QUEUE session's host (it awaits its verdict) unless [declaredNoSuccessor] (a non-queue session's host, built already declared). A ticket is built the way the join prewarm builds one: the incoming
 * reader's first chunk is PRE-READ on the calling (test) thread by [primedDsdReader], so the staged ticket is always primed and A's producer never reads B before the cross.
 */
internal object JoinScale {
    const val CH = 2
    const val BPF = 2
    const val TRIM = 10
    const val RATE = 1_000
    const val L_MIN_FRAMES = 250
    const val LEN_A = 1_200          // bytes per channel: 600 core frames, 590 delivered before the crossing, N_A = 600
    const val LEN_B = 1_000          // 500 more frames
    const val GENERATION = 7L
    val FORMAT = SourceFormat(sampleRateHz = RATE, channelCount = CH, sourceBitDepth = 32)
}

/**
 * Track A's byte reader with a gate on its SEEK: while [armSeekGate] is armed, the next [seekTo] announces itself ([seekEntered]) and blocks until [releaseSeek] (the producer is then inside the application of a
 * seek, BEFORE it calls the host's `reopen()`). Everything else forwards to [inner].
 */
internal class SeekGatedDsdReader(private val inner: DsdByteReader) : DsdByteReader {
    @Volatile private var gate: CountDownLatch? = null
    @Volatile private var armed = false
    @Volatile var seekEntered: CountDownLatch = CountDownLatch(1)
        private set

    /** The next seekTo blocks until [releaseSeek]. */
    fun armSeekGate() { seekEntered = CountDownLatch(1); gate = CountDownLatch(1); armed = true }
    fun releaseSeek() { gate?.countDown() }

    override val channelCount: Int get() = inner.channelCount
    override val dsdRateHz: Long get() = inner.dsdRateHz
    override val dsdRate: DsdRate? get() = inner.dsdRate
    override val isExhausted: Boolean get() = inner.isExhausted
    override val isSeekable: Boolean get() = inner.isSeekable
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = inner.readBytes(output, bytesPerChannel)
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        val g = gate
        if (g != null && armed) {
            armed = false
            seekEntered.countDown()
            if (!g.await(15, TimeUnit.SECONDS)) throw AssertionError("SeekGatedDsdReader: the seek gate was never released")
        }
        return inner.seekTo(dsdByteOffsetPerChannel)
    }
    override fun close() = inner.close()
    override fun cancel() = inner.cancel()
}

internal class JoinScene(
    private val lenA: Int = JoinScale.LEN_A,
    capacity: Int = 2_000,
    declaredNoSuccessor: Boolean = false,
    trim: Int = JoinScale.TRIM,
    gatedSeek: Boolean = false,
) {
    val aReader = ExtendableDsdReader(JoinScale.CH, lenA)
    val aGate: SeekGatedDsdReader? = if (gatedSeek) SeekGatedDsdReader(aReader) else null
    val crossing = SwappableDsdByteSource(aGate ?: aReader)
    val dec = JoinDecimator(JoinScale.CH, JoinScale.BPF, trim)
    val factoryCalls = intArrayOf(0)
    val source = DsdToPcmSource(crossing, DsdBitOrder.MSB_FIRST, 352_800, true) { _, _, _ -> factoryCalls[0]++; dec }
    val key = DsdJoinKey(crossing.dsdRateHz, JoinScale.CH)
    val host = DsdJoinHost(key, source, crossing, declaredNoSuccessor)
    val pipeline = BufferedDsdPcmPipeline.wrap(
        upstream = source, format = JoinScale.FORMAT, bufferCapacityFrames = capacity, minReadyFrames = 50, join = host,
    )
    val sw = SwappablePcmSource(pipeline.source)
    val generation = AtomicLong(JoinScale.GENERATION)

    /** Track B's reader: its bytes continue A's global indices (A+B is one stream). */
    fun bReader(
        failFromLocalPos: Int = Int.MAX_VALUE,
        failImmediately: Boolean = false,
        lenB: Int = JoinScale.LEN_B,
    ) = ExtendableDsdReader(
        JoinScale.CH, lenB, failFromIndex = if (failImmediately) 0 else failFromLocalPos, failWithoutExtension = true,
        indexBase = lenA,
    )

    /**
     * A ticket for [reader] as the join prewarm makes it: the first chunk is pre-read HERE (on the caller's thread, as the prewarm thread does) by [primedDsdReader], and the ticket rides the primed reader. Fails
     * the test when the pre-read fails (a failed pre-read stages nothing: use [primedDsdReader] directly). Guarded by the consumer-side swappable exactly as the bridge wires it.
     */
    fun ticket(reader: DsdByteReader) = DsdContinuationTicket(
        requireNotNull(primedDsdReader(reader)) { "the pre-read of the incoming reader failed" }, key,
    ) { sw.isStagedGenerationCurrent() }

    /**
     * The bridge's staging order: the consumer-side swappable FIRST (the ticket guard reads the fields that call sets), the producer host second; a host refusal withdraws the swappable's request WITHOUT closing the
     * reader (the producer never saw it; the legacy fallback still needs it). True when both took it.
     */
    fun stage(
        ticket: DsdContinuationTicket,
        onCommitted: (Long) -> Unit = {},
        onDead: (() -> Unit)? = null,
        durationFrames: Long = 500L,
    ): Boolean {
        if (!sw.stageContinuation(ticket, durationFrames, JoinScale.GENERATION, { generation.get() }, onCommitted, onDead)) return false
        if (!host.stage(ticket)) {
            sw.cancelContinuation(closeReader = false)
            return false
        }
        return true
    }

    /**
     * The engine's seek, in the order `PlaybackEngine.seekTo` runs it: the seek veto on the live host first (it returns the veto's STAMP, which travels with the seek target), then the consumer-side cancel of the
     * continuation. The request to the producer is [requestSeek], a separate step so a test can place a stage, or a second seek, in the gap between them (the CC2 window).
     */
    fun seekVetoAndCancel(): Long {
        val stamp = host.vetoForSeek()
        sw.cancelContinuation()
        return stamp
    }

    /**
     * The last step of a seek, as the pacing loop makes it (`PacedStreamingSession.invokeSeekRequested`): the claimed seek's [stamp] is armed on the host, the pipeline is asked to seek (the host posts it under its gate
     * and covers the stamp), and the stamp is disarmed. A seek that raised no veto carries stamp 0. The producer applies the request on its own thread.
     */
    fun requestSeek(frame: Long, stamp: Long = 0L) {
        if (stamp > 0L) host.armSeekStamp(stamp)
        try {
            pipeline.requestSeek(frame)
        } finally {
            if (stamp > 0L) host.armSeekStamp(0L)
        }
    }

    /**
     * Starts the producer. For a QUEUE host (it awaits its verdict) this also waits until A's HOLD has begun and the ring has settled: before the coda a staged ticket was primed by the producer, whose pre-read only began
     * inside the HOLD, so every test implicitly waited for it; a ticket is now staged primed, and a test that stages at once must not race the producer's last writes into the ring. A declared (non-queue) host ends its
     * HOLD at once, so there is nothing to wait for.
     */
    fun start() {
        pipeline.producerThread.start()
        assertTrue("the pipeline became ready", pipeline.readyLatch.await(5, TimeUnit.SECONDS))
        if (!host.acceptsContinuation) return
        awaitCondition("the HOLD began") { source.isHolding }
        var last = -1L
        var stable = 0
        awaitCondition("the ring settled") {
            val w = pipeline.buffer.writtenFrames
            if (w == last) stable++ else { stable = 0; last = w }
            stable >= 10
        }
    }

    fun close() {
        aGate?.releaseSeek()
        pipeline.stopAndJoin(2_000)
        sw.close()
    }
}

/** Waits (bounded) until [cond] holds; fails with [what] on the deadline. */
internal fun awaitCondition(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for: $what")
        Thread.sleep(1)
    }
}

/** Reads [source] until it is exhausted (bounded in time); returns the interleaved samples. [onFrames] sees the running frame count after each read. */
internal fun consumeToEnd(source: PcmFloatSource, request: Int = 64, onFrames: (Long) -> Unit = {}): FloatArray {
    val out = ArrayList<Float>()
    val buf = FloatArray(request * JoinScale.CH)
    var frames = 0L
    val deadline = System.nanoTime() + 10_000L * 1_000_000
    while (!source.isExhausted) {
        if (System.nanoTime() > deadline) throw AssertionError("the stream never ended (consumed $frames frames)")
        val n = source.readInterleaved(buf, request)
        if (n == 0) { Thread.sleep(1); continue }
        for (i in 0 until n * JoinScale.CH) out.add(buf[i])
        frames += n
        onFrames(frames)
    }
    return out.toFloatArray()
}

/** The reference: the byte concatenation of [totalBytes] per channel through ONE decimator and a plain (never held) source. */
internal fun wholeStreamOf(totalBytes: Int): FloatArray {
    val reader = ExtendableDsdReader(JoinScale.CH, totalBytes)
    val dec = JoinDecimator(JoinScale.CH, JoinScale.BPF, JoinScale.TRIM)
    val src = DsdToPcmSource(reader, DsdBitOrder.MSB_FIRST, 352_800, false) { _, _, _ -> dec }
    val out = ArrayList<Float>()
    val buf = FloatArray(64 * JoinScale.CH)
    while (!src.isExhausted) {
        val n = src.readInterleaved(buf, 64)
        for (i in 0 until n * JoinScale.CH) out.add(buf[i])
    }
    return out.toFloatArray()
}

/** The reference after a seek: track A's [totalBytes] per channel, seeked to PCM frame [frame] (decimator reset, trim re-armed), read through a plain (never held) source to its end. */
internal fun streamFromFrame(totalBytes: Int, frame: Long): FloatArray {
    val reader = ExtendableDsdReader(JoinScale.CH, totalBytes)
    val dec = JoinDecimator(JoinScale.CH, JoinScale.BPF, JoinScale.TRIM)
    val src = DsdToPcmSource(reader, DsdBitOrder.MSB_FIRST, 352_800, false) { _, _, _ -> dec }
    src.seekTo(frame)
    val out = ArrayList<Float>()
    val buf = FloatArray(64 * JoinScale.CH)
    while (!src.isExhausted) {
        val n = src.readInterleaved(buf, 64)
        for (i in 0 until n * JoinScale.CH) out.add(buf[i])
    }
    return out.toFloatArray()
}

/** Reads the ring down to exactly L_min frames (the producer's crossing threshold) through the swappable; returns the frames read (no marker exists yet). */
internal fun drainRingToLMin(s: JoinScene, floatsOut: MutableList<Float>? = null): Int {
    val surplus = s.pipeline.buffer.availableFrames - JoinScale.L_MIN_FRAMES
    assertTrue("the ring held more than L_min when the HOLD began", surplus > 0)
    val buf = FloatArray(surplus * JoinScale.CH)
    org.junit.Assert.assertEquals(surplus, s.sw.readInterleaved(buf, surplus))
    floatsOut?.let { out -> for (v in buf) out.add(v) }
    return surplus
}
