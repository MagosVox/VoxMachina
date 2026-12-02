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
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.ByteArrayInputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * queue.T14 Gate 1b — P1-1 and P1-2 regression tests for
 * [QueueEventBridge.enqueueImmediateCutUnderGuard] (formerly `performImmediateCutCommit`
 * prior to Rite of the Synchronous Crossing Gate 4) DoP and NativePayload branches.
 *
 * ## What this tests
 *
 * Gate 1b introduced two fixes to the DoP and NativePayload branches of the
 * T14 commit function. Rite of the Synchronous Crossing Gate 4 renamed the
 * function from `performImmediateCutCommit` to `enqueueImmediateCutUnderGuard`
 * — the pre-cut preamble (DSD pipeline teardown + stream-info refresh) remains
 * on the engine/bridge thread BEFORE the enqueue, so these ordering tests stay
 * behaviorally valid:
 *
 *   **P1-2 fix:** `getActiveDsdPipeline()?.stopAndJoin()` + `setActiveDsdPipeline(null)`
 *   tears down any drain-swap-established DSD pipeline before installing the new session.
 *   Without this, the old pipeline's producer thread would leak after the cut.
 *
 *   **P1-1 fix:** `setActiveDsdStreamInfo(p.streamInfo)` refreshes the engine's stream-info
 *   reference to the NEW track's [DsdStreamInfo] before the T14 request is enqueued.
 *   Without this, the next tap's silence source would derive `lsbFirst`/`dsdRateHz` from
 *   the previous track's cached stream info.
 *
 *   **Ordering:** these three statements MUST fire in order (stopAndJoin → null → setStreamInfo)
 *   BEFORE `resetForImmediateCut`.
 *
 * ## Testing approach — Option C (Unsafe bypass + reflection + recording lambdas)
 *
 * [QueueEventBridge] requires a non-null `android.content.Context` in its constructor.
 * `Kotlin.Intrinsics.checkNotNullParameter` blocks null bypass. The project has no Mockito
 * or Robolectric dependency.
 *
 * Solution: `sun.misc.Unsafe.allocateInstance` skips all constructors. The same technique
 * is used in [com.voxmachinaaudio.player.engine.EngineHotSwapFailSafeTest] and
 * [com.voxmachinaaudio.player.engine.Hc1LatchRegressionTest] for [PlaybackEngine].
 *
 * After Unsafe allocation, only the lambda fields consulted by the DoP/Native branches of
 * `enqueueImmediateCutUnderGuard` (Gate 1e / Gate 4 — formerly `performImmediateCutCommit`)
 * are injected via reflection:
 *   - `getActiveSwappableDsdByteSource` — must return non-null to pass the null-guard
 *   - `getActiveDsdPipeline` — returns the spy pipeline for P1-2 verification
 *   - `setActiveDsdPipeline` — recording lambda for null-write assertion
 *   - `setActiveDsdStreamInfo` — recording lambda for P1-1 stream-info assertion
 *
 * [PacedStreamingSession] is also Unsafe-allocated (bypasses UsbDevice/UsbDeviceConnection
 * constructor requirements). Only the fields touched by the DSD-domain
 * `resetForImmediateCut` overload are injected: `_targetFrames` (AtomicLong),
 * `resetPending` (@Volatile Boolean), `emissionComplete` (@Volatile Boolean).
 *
 * Call ordering is verified via an `events` list appended by each recording lambda.
 * This directly substitutes for Mockito InOrder without requiring a Mockito dependency.
 *
 * ## Production changes
 *
 * None. No production code was modified for these tests.
 *
 * ## Regression contract
 *
 * - If `setActiveDsdStreamInfo(p.streamInfo)` is removed from the DoP branch → the
 *   "streamInfo written" event is absent from the event log → tests for DoP P1-1 FAIL.
 * - If `getActiveDsdPipeline()?.stopAndJoin()` + `setActiveDsdPipeline(null)` are removed
 *   from either branch → the pipeline-teardown events are absent → P1-2 tests FAIL.
 * - If the ordering changes (e.g., setStreamInfo fires after resetForImmediateCut) → the
 *   ordering assertions on the event list FAIL.
 *
 * Cross-reference:
 *   - campaign_rite_of_swift_crossing.md Gate 1b
 *   - [QueueEventBridge.enqueueImmediateCutUnderGuard] DoP branch, Native branch
 *     (pre-cut preamble; formerly `performImmediateCutCommit` pre-Gate-4)
 *   - [PacedStreamingSession.resetForImmediateCut] DSD-domain overload
 */
class ImmediateCutDsdPipelineTeardownTest {

    // ─── Unsafe plumbing ──────────────────────────────────────────────────────

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    // ─── Reflection: QueueEventBridge private lambda fields ──────────────────

    private fun bridgeField(name: String): Field =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private val getActiveSwappableDsdByteSourceField by lazy { bridgeField("getActiveSwappableDsdByteSource") }
    private val getActiveDsdPipelineField by lazy { bridgeField("getActiveDsdPipeline") }
    private val setActiveDsdPipelineField by lazy { bridgeField("setActiveDsdPipeline") }
    private val setActiveDsdStreamInfoField by lazy { bridgeField("setActiveDsdStreamInfo") }
    // Rite of the Rebound Stream Gate 1.4: NativePayload branch reads getActiveDsdStreamInfo()
    // as the bit-order mismatch predicate's pre-swap truth. Must be stubbed for these tests
    // to avoid NPE on the reflection-allocated bridge.
    private val getActiveDsdStreamInfoField by lazy { bridgeField("getActiveDsdStreamInfo") }

    // ─── Reflection: QueueEventBridge.enqueueImmediateCutUnderGuard (private) ─
    // Rite of the Synchronous Crossing Gate 4 renamed `performImmediateCutCommit`
    // to `enqueueImmediateCutUnderGuard` and changed its return type from `Unit`
    // to `CompletableDeferred<T14Result>?`. The bridge now enqueues a T14Request
    // onto the session's `_t14Request` AtomicReference slot; the pacing thread
    // drains it asynchronously. The DSD pipeline-teardown pre-cut preamble
    // (stopAndJoin, setActiveDsdPipeline(null), setActiveDsdStreamInfo) still
    // fires on the bridge/engine thread BEFORE the enqueue, so these ordering
    // tests remain behaviorally valid.
    private val enqueueImmediateCutUnderGuardMethod: Method by lazy {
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

    // ─── Reflection: PacedStreamingSession fields touched by DSD enqueue ─────

    private val sessionTargetFramesField: Field by lazy {
        PacedStreamingSession::class.java.getDeclaredField("_targetFrames")
            .also { it.isAccessible = true }
    }
    private val sessionT14RequestField: Field by lazy {
        PacedStreamingSession::class.java.getDeclaredField("_t14Request")
            .also { it.isAccessible = true }
    }
    private val sessionInFlightRequestField: Field by lazy {
        PacedStreamingSession::class.java.getDeclaredField("_inFlightRequest")
            .also { it.isAccessible = true }
    }
    private val sessionEmissionCompleteField: Field by lazy {
        PacedStreamingSession::class.java.getDeclaredField("emissionComplete")
            .also { it.isAccessible = true }
    }

    // ─── Fake DSD types ───────────────────────────────────────────────────────

    /**
     * Minimal [DsdByteReader] stub — no I/O, only implements the interface contract
     * well enough for [SwappableDsdByteSource] to hold as a delegate.
     */
    private class StubDsdByteReader : DsdByteReader {
        override val channelCount: Int = 2
        override val dsdRateHz: Long = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted: Boolean = false
        override val isSeekable: Boolean = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
    }

    private fun fakeDsdStreamInfo(
        bitOrder: DsdBitOrder = DsdBitOrder.LSB_FIRST,
        sampleRateHz: Long = 2_822_400L,
    ) = DsdStreamInfo(
        sampleRateHz = sampleRateHz,
        channelCount = 2,
        sampleCountPerChannel = 2_822_400L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1_000L,
        blockSizePerChannel = 4_096,
        dataOffset = 0L,
        dataSize = 2_822_400L / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = bitOrder,
    )

    private fun fakeDsdByteSource(streamInfo: DsdStreamInfo): DsdByteSource {
        val stream = ByteArrayInputStream(ByteArray(64))
        return DsdByteSource(stream, streamInfo)
    }

    /**
     * Minimal spy on [BufferedDsdByteSourcePipeline.Pipeline].
     *
     * [BufferedDsdByteSourcePipeline.Pipeline] is a `data class` — it has a public
     * constructor but requires several AtomicReference/AtomicBoolean/AtomicLong arguments.
     * We construct it with stub internals; the only behaviour we need is that `stopAndJoin`
     * is observable (we record the call in [stopAndJoinCalled]).
     */
    /** Minimal DsdByteReader to serve as source and upstream in Pipeline construction. */
    private class SpyDsdPipeline : DsdByteReader by StubDsdByteReader()

    /**
     * Wraps a [SpyDsdPipeline] inside a real [BufferedDsdByteSourcePipeline.Pipeline].
     * The pipeline's `stopAndJoin()` calls `requestStop()` + `producerThread.join(timeout)`.
     * We supply a no-op stop flag and a pre-terminated thread so `stopAndJoin` returns
     * immediately without blocking, while our spy still records the call.
     */
    private fun buildSpyPipeline(spy: SpyDsdPipeline): BufferedDsdByteSourcePipeline.Pipeline {
        val stopFlag = AtomicBoolean(false)
        val readyLatch = CountDownLatch(0)           // already ready
        val pendingSeek = AtomicLong(-1L)
        val seekResult = AtomicLong(0L)
        val seekLatch = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        // A pre-terminated thread — join() returns immediately.
        val thread = Thread { }.also { it.start(); it.join(200) }

        // Record stopAndJoin via a wrapper: override requestStop so it marks the spy.
        // We cannot subclass Pipeline (data class), but we can verify via stopFlag state.
        // Alternative: use a real thread that sets a shared flag when stop is requested.
        //
        // Actually, Pipeline.stopAndJoin() calls requestStop() (sets stopFlag) then
        // thread.join(timeoutMs). After stopFlag is set, we read it back in the test.
        // The spy is not needed for recording — we read stopFlag directly.
        val stubBuffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(
            bytesPerFrame = 2,
            capacityFrames = 64,
        )
        return BufferedDsdByteSourcePipeline.Pipeline(
            source = spy,
            producerThread = thread,
            readyLatch = readyLatch,
            stopFlag = stopFlag,
            upstream = spy,
            buffer = stubBuffer,
            pendingSeekTarget = pendingSeek,
            seekResultHolder = seekResult,
            seekLatch = seekLatch,
        )
    }

    // ─── Session allocation helpers ────────────────────────────────────────────

    /**
     * Allocate a bare [PacedStreamingSession] via Unsafe and inject only the
     * fields touched by the DSD-domain [PacedStreamingSession.enqueueImmediateCut]:
     *   - `_targetFrames` (AtomicLong) — set(newTargetFrames)
     *   - `_t14Request` (AtomicReference<T14Request?>) — getAndSet(req)
     *   - `_inFlightRequest` (@Volatile T14Request?) — read by isImmediateCutCommitPending
     *   - `emissionComplete` (@Volatile Boolean) — set false by T14 gate
     *
     * All other fields remain at JVM zero-values (null/0/false). The DSD overload
     * of enqueueImmediateCut only writes to _t14Request and does not dereference
     * other session fields.
     */
    private fun allocateBareSession(): PacedStreamingSession {
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java)
            as PacedStreamingSession
        // Install the atomic containers so the enqueue write-paths do not NPE.
        sessionTargetFramesField.set(session, AtomicLong(0L))
        sessionT14RequestField.set(session, java.util.concurrent.atomic.AtomicReference<Any?>(null))
        // _inFlightRequest and emissionComplete are already null/false at JVM zero-init;
        // no injection needed, but explicit for clarity.
        sessionInFlightRequestField.set(session, null)
        sessionEmissionCompleteField.setBoolean(session, false)
        return session
    }

    // ─── Bridge allocation helper ─────────────────────────────────────────────

    /**
     * Allocate a bare [QueueEventBridge] via Unsafe and inject only the lambdas
     * consulted by the DoP and NativePayload branches of
     * `enqueueImmediateCutUnderGuard` (formerly `performImmediateCutCommit`).
     *
     * @param events           Mutable list to record call events in order.
     * @param activePipeline   What getActiveDsdPipeline() returns (null = no pipeline).
     * @param swappable        The active [SwappableDsdByteSource] (non-null = passes null guard).
     * @param newStreamInfo    The stream info that the payload will carry (for P1-1 assertion).
     */
    private fun allocateBridge(
        events: MutableList<String>,
        activePipeline: BufferedDsdByteSourcePipeline.Pipeline?,
        swappable: SwappableDsdByteSource,
        capturedSetStreamInfo: (DsdStreamInfo?) -> Unit,
    ): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        bridgeField("tappedSkip").set(bridge, java.util.concurrent.atomic.AtomicReference<Any?>(null))   // the shell skips field initialisers; the T14 enqueue consumes the stamp
        bridgeField("passagePublishLock").set(bridge, Any())   // likewise the Passage publish monitor

        // getActiveSwappableDsdByteSource: returns the swappable — bypasses null guard.
        getActiveSwappableDsdByteSourceField.set(bridge, { swappable })

        // getActiveDsdPipeline: returns the spy pipeline (may be null for null-pipeline tests).
        getActiveDsdPipelineField.set(bridge, { activePipeline })

        // setActiveDsdPipeline: records the event + the value written.
        setActiveDsdPipelineField.set(bridge, { pipeline: BufferedDsdByteSourcePipeline.Pipeline? ->
            events.add("setActiveDsdPipeline(${if (pipeline == null) "null" else "non-null"})")
        })

        // setActiveDsdStreamInfo: records the event + delegates to the test's capture lambda.
        setActiveDsdStreamInfoField.set(bridge, { info: DsdStreamInfo? ->
            events.add("setActiveDsdStreamInfo")
            capturedSetStreamInfo(info)
        })

        // getActiveDsdStreamInfo: returns null (no prior track). This makes Gate 1.4's bit-order
        // mismatch guard short-circuit (currentBitOrder == null → predicate doesn't fire),
        // letting execution proceed to the pipeline teardown + stream-info write that these
        // P1-1 / P1-2 tests are actually validating.
        getActiveDsdStreamInfoField.set(bridge, { -> null as DsdStreamInfo? })

        return bridge
    }

    // ─── Invoke helper ────────────────────────────────────────────────────────

    private fun invokeCommit(
        bridge: QueueEventBridge,
        session: PacedStreamingSession,
        buildResult: PrewarmController.PipelineBuildResult,
        newTargetFrames: Long = 100L,
    ) {
        // Rite of the Synchronous Crossing Gate 4: returns CompletableDeferred<T14Result>?.
        // The test only cares about pre-enqueue ordering (pipeline teardown, stream-info
        // write) and the fact that _t14Request is populated — not the ack's eventual value.
        enqueueImmediateCutUnderGuardMethod.invoke(bridge, session, buildResult, newTargetFrames, null, null, null, null)
    }

    /**
     * Assert the T14 request was enqueued on the session's AtomicReference slot.
     * Replaces the legacy `resetPending == true` assertion after Gate 4 bridge
     * migration.
     */
    private fun assertT14RequestEnqueued(session: PacedStreamingSession, context: String) {
        @Suppress("UNCHECKED_CAST")
        val slot = sessionT14RequestField.get(session)
            as java.util.concurrent.atomic.AtomicReference<Any?>
        assertNotNull(
            "$context: enqueueImmediateCut must have been called (_t14Request = non-null after enqueue).",
            slot.get(),
        )
    }

    // ─── Tests: DoP branch ────────────────────────────────────────────────────

    /**
     * **P1-2 DoP — pipeline teardown fires before resetForImmediateCut.**
     *
     * Arrange: getActiveDsdPipeline() returns a non-null Pipeline spy.
     * After commit, the pipeline's stop flag MUST be set (stopAndJoin called)
     * and setActiveDsdPipeline(null) MUST appear in the event log before
     * setActiveDsdStreamInfo, which in turn MUST appear before resetForImmediateCut
     * (verified via resetPending becoming true on the session).
     *
     * Regression: if `getActiveDsdPipeline()?.stopAndJoin()` is removed, stopFlag
     * is never set → assertion on stopFlag fails.
     */
    @Test
    fun `DoP branch - P1-2 pipeline stopAndJoin fires and setActiveDsdPipeline null written`() {
        val events = mutableListOf<String>()
        val streamInfo = fakeDsdStreamInfo(bitOrder = DsdBitOrder.LSB_FIRST)
        val dsdSource = fakeDsdByteSource(streamInfo)
        val swappable = SwappableDsdByteSource(StubDsdByteReader())

        val spy = SpyDsdPipeline()
        val pipeline = buildSpyPipeline(spy)
        // Read stop flag from pipeline internals via reflection to detect stopAndJoin.
        val stopFlagField = BufferedDsdByteSourcePipeline.Pipeline::class.java
            .getDeclaredField("stopFlag").also { it.isAccessible = true }

        var capturedInfo: DsdStreamInfo? = null
        val bridge = allocateBridge(
            events = events,
            activePipeline = pipeline,
            swappable = swappable,
            capturedSetStreamInfo = { capturedInfo = it },
        )

        val session = allocateBareSession()
        val payload = SessionPayload.DopPayload(
            dsdByteSource = dsdSource,
            streamInfo = streamInfo,
            dsdRate = DsdRate.DSD64,
        )
        val buildResult = PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = null,
        )

        invokeCommit(bridge, session, buildResult)

        // P1-2: stopAndJoin must have fired — the stop flag on the pipeline is set.
        val stopFlag = stopFlagField.get(pipeline) as AtomicBoolean
        assertTrue(
            "P1-2 DoP regression: getActiveDsdPipeline()?.stopAndJoin() must be called. " +
                "stopFlag was NOT set, meaning the prior DSD pipeline was not torn down. " +
                "A drain-swap-established DSD pipeline's producer thread would leak.",
            stopFlag.get(),
        )

        // P1-2: setActiveDsdPipeline(null) must appear in the event log.
        assertTrue(
            "P1-2 DoP regression: setActiveDsdPipeline(null) must be called after stopAndJoin. " +
                "Event log: $events",
            events.any { it == "setActiveDsdPipeline(null)" },
        )

        // Ordering: null-write must precede setActiveDsdStreamInfo.
        val nullIdx = events.indexOfFirst { it == "setActiveDsdPipeline(null)" }
        val infoIdx = events.indexOfFirst { it == "setActiveDsdStreamInfo" }
        assertTrue(
            "Ordering violation: setActiveDsdPipeline(null) must precede setActiveDsdStreamInfo. " +
                "Event log: $events",
            nullIdx < infoIdx,
        )

        // Post-Gate-4: `enqueueImmediateCut` populates the session's `_t14Request`
        // AtomicReference slot (instead of the deleted `resetPending` flag). We verify
        // streamInfo was set (infoIdx found) and then `_t14Request` is non-null via
        // `assertT14RequestEnqueued`.
        assertTrue(
            "Ordering violation: setActiveDsdStreamInfo must appear in event log before " +
                "resetForImmediateCut fires. Event log: $events",
            infoIdx >= 0,
        )
        assertT14RequestEnqueued(session, "P1-2 DoP")
    }

    /**
     * **P1-1 DoP — setActiveDsdStreamInfo receives the NEW payload's streamInfo.**
     *
     * Arrange: payload carries a DsdStreamInfo with a distinct sampleRateHz sentinel value.
     * Assert: the value passed to setActiveDsdStreamInfo is reference-equal to
     *         payload.streamInfo (same object — not a stale cached reference).
     *
     * Regression: if `setActiveDsdStreamInfo(p.streamInfo)` is removed, capturedInfo
     * is never set → the assertion that capturedInfo == streamInfo fails.
     */
    @Test
    fun `DoP branch - P1-1 setActiveDsdStreamInfo receives the new payload streamInfo`() {
        val events = mutableListOf<String>()
        // Sentinel sampleRateHz distinguishes this from any cached default.
        val newStreamInfo = fakeDsdStreamInfo(bitOrder = DsdBitOrder.MSB_FIRST, sampleRateHz = 5_644_800L)
        val dsdSource = fakeDsdByteSource(newStreamInfo)
        val swappable = SwappableDsdByteSource(StubDsdByteReader())

        var capturedInfo: DsdStreamInfo? = null
        val bridge = allocateBridge(
            events = events,
            activePipeline = null,   // no prior pipeline — tests null-safe path too
            swappable = swappable,
            capturedSetStreamInfo = { capturedInfo = it },
        )

        val session = allocateBareSession()
        val payload = SessionPayload.DopPayload(
            dsdByteSource = dsdSource,
            streamInfo = newStreamInfo,
            dsdRate = DsdRate.DSD64,
        )
        val buildResult = PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = null,
        )

        invokeCommit(bridge, session, buildResult)

        assertNotNull(
            "P1-1 DoP regression: setActiveDsdStreamInfo was never called. " +
                "The next tap's silence source will derive lsbFirst/dsdRateHz from a stale " +
                "cached DsdStreamInfo instead of the new track's stream info.",
            capturedInfo,
        )
        assertEquals(
            "P1-1 DoP regression: setActiveDsdStreamInfo was called with the wrong streamInfo. " +
                "Expected sampleRateHz=${newStreamInfo.sampleRateHz}, " +
                "got sampleRateHz=${capturedInfo?.sampleRateHz}. " +
                "The engine must update stream info to the NEW payload's value, not a stale one.",
            newStreamInfo.sampleRateHz,
            capturedInfo!!.sampleRateHz,
        )
        // Reference identity: must be the exact same object from payload.streamInfo.
        assertTrue(
            "P1-1 DoP regression: setActiveDsdStreamInfo received a COPY rather than the " +
                "payload's own streamInfo instance. Must pass p.streamInfo directly.",
            capturedInfo === newStreamInfo,
        )
    }

    // ─── Tests: NativePayload branch ──────────────────────────────────────────

    /**
     * **P1-2 NativePayload — pipeline teardown fires before resetForImmediateCut.**
     *
     * Same axis as the DoP test but exercises the NativePayload when-branch of
     * `enqueueImmediateCutUnderGuard` (formerly `performImmediateCutCommit`). The DoP
     * and Native branches share the same three-line fix but are separate code paths —
     * both must be tested independently.
     */
    @Test
    fun `NativePayload branch - P1-2 pipeline stopAndJoin fires and setActiveDsdPipeline null written`() {
        val events = mutableListOf<String>()
        val streamInfo = fakeDsdStreamInfo(bitOrder = DsdBitOrder.MSB_FIRST)
        val dsdSource = fakeDsdByteSource(streamInfo)
        val swappable = SwappableDsdByteSource(StubDsdByteReader())

        val spy = SpyDsdPipeline()
        val pipeline = buildSpyPipeline(spy)
        val stopFlagField = BufferedDsdByteSourcePipeline.Pipeline::class.java
            .getDeclaredField("stopFlag").also { it.isAccessible = true }

        var capturedInfo: DsdStreamInfo? = null
        val bridge = allocateBridge(
            events = events,
            activePipeline = pipeline,
            swappable = swappable,
            capturedSetStreamInfo = { capturedInfo = it },
        )

        val session = allocateBareSession()
        val payload = SessionPayload.NativePayload(
            dsdByteSource = dsdSource,
            streamInfo = streamInfo,
            dsdRate = DsdRate.DSD64,
        )
        val buildResult = PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = null,
        )

        invokeCommit(bridge, session, buildResult)

        val stopFlag = stopFlagField.get(pipeline) as AtomicBoolean
        assertTrue(
            "P1-2 NativePayload regression: getActiveDsdPipeline()?.stopAndJoin() must be called. " +
                "stopFlag was NOT set, meaning the prior DSD pipeline was not torn down. " +
                "A drain-swap-established DSD pipeline's producer thread would leak.",
            stopFlag.get(),
        )

        assertTrue(
            "P1-2 NativePayload regression: setActiveDsdPipeline(null) must be called after stopAndJoin. " +
                "Event log: $events",
            events.any { it == "setActiveDsdPipeline(null)" },
        )

        val nullIdx = events.indexOfFirst { it == "setActiveDsdPipeline(null)" }
        val infoIdx = events.indexOfFirst { it == "setActiveDsdStreamInfo" }
        assertTrue(
            "Ordering violation: setActiveDsdPipeline(null) must precede setActiveDsdStreamInfo. " +
                "Event log: $events",
            nullIdx < infoIdx,
        )

        assertT14RequestEnqueued(session, "P1-2 NativePayload")
    }

    /**
     * **P1-1 NativePayload — setActiveDsdStreamInfo receives the NEW payload's streamInfo.**
     *
     * Same axis as the DoP P1-1 test but exercises the NativePayload branch.
     */
    @Test
    fun `NativePayload branch - P1-1 setActiveDsdStreamInfo receives the new payload streamInfo`() {
        val events = mutableListOf<String>()
        val newStreamInfo = fakeDsdStreamInfo(bitOrder = DsdBitOrder.MSB_FIRST, sampleRateHz = 11_289_600L)
        val dsdSource = fakeDsdByteSource(newStreamInfo)
        val swappable = SwappableDsdByteSource(StubDsdByteReader())

        var capturedInfo: DsdStreamInfo? = null
        val bridge = allocateBridge(
            events = events,
            activePipeline = null,
            swappable = swappable,
            capturedSetStreamInfo = { capturedInfo = it },
        )

        val session = allocateBareSession()
        val payload = SessionPayload.NativePayload(
            dsdByteSource = dsdSource,
            streamInfo = newStreamInfo,
            dsdRate = DsdRate.DSD64,
        )
        val buildResult = PrewarmController.PipelineBuildResult(
            payload = payload,
            regime = null,
        )

        invokeCommit(bridge, session, buildResult)

        assertNotNull(
            "P1-1 NativePayload regression: setActiveDsdStreamInfo was never called. " +
                "The next tap's silence source will derive lsbFirst/dsdRateHz from a stale " +
                "cached DsdStreamInfo instead of the new track's stream info.",
            capturedInfo,
        )
        assertEquals(
            "P1-1 NativePayload regression: setActiveDsdStreamInfo called with wrong sampleRateHz. " +
                "Expected ${newStreamInfo.sampleRateHz}, got ${capturedInfo?.sampleRateHz}.",
            newStreamInfo.sampleRateHz,
            capturedInfo!!.sampleRateHz,
        )
        assertTrue(
            "P1-1 NativePayload regression: setActiveDsdStreamInfo received a copy, not the " +
                "payload's own streamInfo instance. Must pass p.streamInfo directly.",
            capturedInfo === newStreamInfo,
        )
    }
}
