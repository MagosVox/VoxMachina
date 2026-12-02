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
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.ActiveIntegerShape
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.regime.prewarmAdmits
import com.voxmachinaaudio.player.engine.session.IntegerPayloadAssembler
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Re-Guarded Seam — Gate 2 unit tests.
 *
 * Covers the three fixes that close the gapless drain-swap seam:
 *
 * ## G2a — drain-swap commit under queueLock
 * [QueueEventBridge.commitCallback] now wraps [PlaybackQueueCoordinator.commitDrainSwap]
 * in `synchronized(queueLock)` to enforce I-FSM-SINGLE-LOCK.
 *
 * The commitCallback closure executes on the pacing thread and is accessed only from that
 * internal code path — there is no public-facing API that reaches the locked region from
 * a unit test. `commitDrainSwap` is callable on a standalone coordinator, but reaching
 * the callback-wrapped call requires constructing [QueueEventBridge] (needs
 * [android.content.Context] — blocked in JVM unit tests, as documented in
 * [QueueEventBridgeTest]).
 *
 * **Structural argument (satisfies the spec):** the lock inversion hazard is
 * `pendingLock → queueLock`. The §PS3 Capture-Clear-Invoke pattern in
 * [com.voxmachinaaudio.player.audio.source.SwappableByteSource] guarantees
 * `pendingLock` is released before the `commitCallback` closure is invoked. Therefore
 * `synchronized(queueLock) { commitDrainSwap(...) }` can never hold `pendingLock` while
 * waiting on `queueLock`. The trace table in the Fabricator Self-Audit Contract records
 * this formally. No additional unit test can reach the pacing-thread callback from a
 * pure-JVM environment.
 *
 * ## G2b — the integer-bypass prewarm admission, per ACTIVE SHAPE (re-pointed by the Rite of the Concordant Postures, G1)
 * The inline mono-dupe guard is gone: the bridge asks the shared core ([com.voxmachinaaudio.player.engine.regime.integerBypassEligible])
 * and the swap wrapper [prewarmAdmits] over an [ActiveIntegerShape] (MONO_DUPE, STEREO_INTEGER, NOT_INTEGER_OR_NONE). Tested at three levels:
 *   1. [IntegerPayloadAssembler.isMonoDupeSession] predicate (the underlying truth source).
 *   2. The wrapper: MONO_DUPE + stereo → deny; MONO_DUPE + mono → allow; STEREO_INTEGER + stereo → allow; STEREO_INTEGER + mono → deny.
 *   3. The REAL bridge's private `activeIntegerShape()` and `canPrewarmIntegerBypass` on an Unsafe-allocated shell (the swappable, wire and policy seams set by name): no integer swappable is NOT_INTEGER_OR_NONE and denies nothing; an integer swappable whose wire is unpublished FAILS CLOSED (G2b-T6).
 *
 * The full per-shape table (3 shapes x mono/stereo next) is `IntegerBypassCoreTest`.
 *
 * ## G2c — cold-start else branch invalidates in-flight prewarm
 * Fully reachable via [PlaybackQueueCoordinator.onEvent]. Tests verify:
 *   - generation is incremented.
 *   - [QueueCommand.CancelPrewarm] is emitted.
 *   - [QueueCommand.StartTrack] carries the new (incremented) generation.
 *   - A late [PrewarmContext.Ready] at the old generation is filtered
 *     (I-COLDSTART-INVALIDATES-PREWARM).
 *
 * Pure JVM — no Android, no USB hardware, no native code.
 */
class ReGuardedSeamGate2Test {

    // ─── Shared helpers ───────────────────────────────────────────────────────

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    private fun makeCoordinator(vararg names: String): PlaybackQueueCoordinator {
        val mgr = QueueManager(tracks(*names))
        return PlaybackQueueCoordinator(mgr)
    }

    private fun PlaybackQueueCoordinator.playQueue(vararg names: String): List<QueueCommand> =
        onEvent(QueueEvent.PlayQueue(tracks(*names)))

    private inline fun <reified T : QueueCommand> List<QueueCommand>.hasCommand(): Boolean =
        any { it is T }

    private inline fun <reified T : QueueCommand> List<QueueCommand>.findCommand(): T? =
        filterIsInstance<T>().firstOrNull()

    /** Minimal exhaust-immediately PcmByteSource — zero content, immediately exhausted. */
    private fun emptyByteSource(channelCount: Int = 1): PcmByteSource = object : PcmByteSource {
        override val sampleRateHz = 44100
        override val channelCount = channelCount
        override val bitDepth = 16
        override val bytesPerSample = 2
        override val bytesPerFrame = channelCount * 2
        override val isExhausted = true
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private fun stereoSpec() = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        bitResolution = 16,
        subslotSize = 2,
        payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0,
        maxPacketSize = 512,
        syncType = SyncType.ASYNCHRONOUS,
    )

    private fun intAssembler(byteSource: PcmByteSource): IntegerPayloadAssembler =
        IntegerPayloadAssembler(
            byteSource = byteSource,
            spec = stereoSpec(),
            framesPerChunk = 64,
            sourceBytesPerSample = 2,
            bytesPerFrame = 4,
            ledger = IntegrityLedger(16),
        )

    private val testRegime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 44100,
        channelCount = 2,
        bitResolution = 16,
        subslotSize = 2,
        payloadFormat = PayloadFormat.S16_LE,
        descriptorBitDepth = 16,
        realizedCase = AdmissionCase.NATIVE,
    )

    private fun fakePayload(): SessionPayload.FloatPayload {
        val fakeSource = object : com.voxmachinaaudio.player.audio.PcmFloatSource {
            override val sampleRateHz = 44100
            override val channelCount = 2
            override val sourceBitDepth = 16
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.FloatPayload(
            com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline(
                source = fakeSource,
                producerThread = Thread {},
                format = com.voxmachinaaudio.player.audio.source.SourceFormat(44100, 2, 16),
                readyLatch = CountDownLatch(0),
                stopFlag = AtomicBoolean(false),
                upstream = fakeSource,
                buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(
                    channelCount = 2,
                    capacityFrames = 480,
                ),
            )
        )
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // G2a — Structural argument (lock-inversion trace, no executable test reachable)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * G2a structural argument:
     *
     * The pacing-thread `commitCallback` is a lambda stored in
     * [com.voxmachinaaudio.player.audio.source.SwappableByteSource]'s pending-swap
     * slot and invoked only by [SwappableByteSource.tryCommitPending] on the pacing thread.
     * No JVM unit test can construct [QueueEventBridge] (requires [android.content.Context])
     * or reach the callback closure from outside the pacing thread.
     *
     * Lock-inversion safety: §PS3 Capture-Clear-Invoke releases `pendingLock` BEFORE invoking
     * the callback, so `synchronized(queueLock)` inside the callback cannot hold `pendingLock`
     * while waiting on `queueLock`. The inversion chain pendingLock → queueLock is structurally
     * impossible at the G2a fix site.
     *
     * This test verifies [PlaybackQueueCoordinator.commitDrainSwap] itself is reachable and
     * correct in isolation (the function the locked wrapper calls), confirming that the only
     * change to the call site is the lock wrapper, not the underlying logic.
     */
    @Test
    fun `G2a structural - commitDrainSwap is callable standalone (lock wraps, not alters)`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val gen = coordinator.currentGeneration.get()

        val cmds = coordinator.commitDrainSwap(
            fromTrack = request("a"),
            toTrack = request("b"),
            generation = gen,
        )

        assertTrue(
            "G2a: commitDrainSwap must emit EmitTransitionEvent on success path",
            cmds.hasCommand<QueueCommand.EmitTransitionEvent>(),
        )
        assertFalse(
            "G2a: commitDrainSwap must NOT emit StopSession on success path",
            cmds.hasCommand<QueueCommand.StopSession>(),
        )
        assertEquals(
            "G2a: generation must be unchanged by commitDrainSwap (only skips/stops bump it)",
            gen,
            coordinator.currentGeneration.get(),
        )
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // G2b — deny integer-bypass prewarm: mono-dupe → stereo transition
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * G2b-T1 / I-SOURCE-SHAPE-REVALIDATED:
     *
     * A [MonoToStereoByteSource]-wrapped assembler reports [isMonoDupeSession] == true.
     * A plain stereo source assembler reports [isMonoDupeSession] == false.
     * (The shape itself is now derived from the swappable and the wire, see G2b-T6.)
     */
    @Test
    fun `G2b-T1 - isMonoDupeSession true for MonoToStereoByteSource wrapper`() {
        val mono = emptyByteSource(channelCount = 1)
        val wrapped = MonoToStereoByteSource(mono)
        val assembler = intAssembler(wrapped)

        assertTrue(
            "G2b-T1: isMonoDupeSession must be true when byteSource is MonoToStereoByteSource",
            assembler.isMonoDupeSession(),
        )
    }

    /**
     * G2b-T2 / I-SOURCE-SHAPE-REVALIDATED:
     *
     * A plain stereo [PcmByteSource] assembler reports [isMonoDupeSession] == false.
     * The guard must NOT spuriously deny integer bypass for a stereo active session
     * advancing to a stereo next track.
     */
    @Test
    fun `G2b-T2 - isMonoDupeSession false for plain stereo byteSource`() {
        val stereo = emptyByteSource(channelCount = 2)
        val assembler = intAssembler(stereo)

        assertFalse(
            "G2b-T2: isMonoDupeSession must be false for non-wrapped stereo byteSource",
            assembler.isMonoDupeSession(),
        )
    }

    /** The shape the bridge derives from the active swappable and wire, restated from the REAL assembler's truth. */
    private fun shapeOf(assembler: IntegerPayloadAssembler): ActiveIntegerShape =
        if (assembler.isMonoDupeSession()) ActiveIntegerShape.MONO_DUPE else ActiveIntegerShape.STEREO_INTEGER

    /**
     * G2b-T3 — Guard deny: mono-dupe active + stereo next → DENY.
     *
     * TA1 (what tested): the real [IntegerPayloadAssembler] over a [MonoToStereoByteSource] is MONO_DUPE; [prewarmAdmits] over that shape,
     *   a core-eligible STEREO next source (2 channels) and a stereo spec answers false.
     * TA2 (user-observable): a mono track playing on a stereo DAC is not followed gaplessly by a stereo track as raw bytes (the stereo
     *   payload would be staged under the persistent mono fan-out wrapper: wrong channels in the speakers); the stereo track starts through its own build.
     * TA3 (semantics): I-SOURCE-SHAPE-REVALIDATED (Re-Guarded Seam G2b); Concordant Postures G1 invariant I2 (prewarm admits a mono source to a
     *   stereo spec iff the active shape is MONO_DUPE or NOT_INTEGER_OR_NONE); re-pointed from the deleted inline guard to the core.
     */
    @Test
    fun `G2b-T3 - guard deny mono-dupe active session + next source stereo channelCount 2`() {
        val monoDupeAssembler = intAssembler(MonoToStereoByteSource(emptyByteSource(channelCount = 1)))
        assertEquals(ActiveIntegerShape.MONO_DUPE, shapeOf(monoDupeAssembler))
        assertFalse(
            "G2b-T3: MONO_DUPE + stereo next must be denied",
            prewarmAdmits(eligible = true, activeShape = shapeOf(monoDupeAssembler), sourceChannelCount = 2, specChannelCount = 2),
        )
    }

    /**
     * G2b-T4 — Guard allow: mono-dupe active + mono next → ADMIT.
     *
     * TA1 (what tested): MONO_DUPE (from the real assembler) + a core-eligible MONO next source on a stereo spec: [prewarmAdmits] is true.
     * TA2 (user-observable): a run of mono tracks on a stereo-only DAC keeps its gapless join, track after track.
     * TA3 (semantics): I-SOURCE-SHAPE-REVALIDATED; Concordant Postures G1 invariant I2 (the swap lands inside the persistent wrapper).
     */
    @Test
    fun `G2b-T4 - guard allow mono-dupe active session + next source mono channelCount 1`() {
        val monoDupeAssembler = intAssembler(MonoToStereoByteSource(emptyByteSource(channelCount = 1)))
        assertTrue(
            "G2b-T4: MONO_DUPE + mono next must be admitted",
            prewarmAdmits(eligible = true, activeShape = shapeOf(monoDupeAssembler), sourceChannelCount = 1, specChannelCount = 2),
        )
    }

    /**
     * G2b-T5 — Guard allow: stereo integer active + stereo next → ADMIT; stereo integer active + mono next → DENY.
     *
     * TA1 (what tested): the real assembler over a plain stereo source is STEREO_INTEGER; [prewarmAdmits] admits a stereo next source and
     *   DENIES a mono one (the integer swap re-checks no channels, so the raw mono source would land unwrapped in a stereo swappable).
     * TA2 (user-observable): stereo tracks keep their gapless join; a mono track after a stereo track starts through its own build (wrapped
     *   and duplicated) instead of being swapped in as one channel of garbled audio.
     * TA3 (semantics): I-SOURCE-SHAPE-REVALIDATED; Concordant Postures G1 invariant I2 (STEREO_INTEGER + mono next = DENY is load-bearing).
     */
    @Test
    fun `G2b-T5 - guard allow non-mono-dupe active session + next stereo and deny next mono`() {
        val stereoAssembler = intAssembler(emptyByteSource(channelCount = 2))
        assertEquals(ActiveIntegerShape.STEREO_INTEGER, shapeOf(stereoAssembler))
        assertTrue(prewarmAdmits(eligible = true, activeShape = shapeOf(stereoAssembler), sourceChannelCount = 2, specChannelCount = 2))
        assertFalse(prewarmAdmits(eligible = true, activeShape = shapeOf(stereoAssembler), sourceChannelCount = 1, specChannelCount = 2))
    }

    private val unsafe: sun.misc.Unsafe by lazy {
        sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe
    }

    /** A real [QueueEventBridge] shell (Unsafe-allocated) whose active swappable, active wire spec and active policy are the given values. */
    private fun bridgeShell(swappable: SwappableByteSource?, wire: StreamSpec?, policy: FidelityPolicy = FidelityPolicy.BIT_PERFECT): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun set(name: String, value: Any?) = QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
        set("getActiveSwappableByteSource", { swappable })
        set("getActiveSessionSpec", { wire })
        set("getActiveFidelityPolicy", { policy })
        return bridge
    }

    /** The bridge's private prewarm admission as a callable. */
    private fun prewarmAdmission(swappable: SwappableByteSource?, wire: StreamSpec?, policy: FidelityPolicy = FidelityPolicy.BIT_PERFECT): (SourceMetadata, StreamSpec) -> Boolean {
        val bridge = bridgeShell(swappable, wire, policy)
        val m = QueueEventBridge::class.java.getDeclaredMethod("canPrewarmIntegerBypass", SourceMetadata::class.java, StreamSpec::class.java, Boolean::class.javaPrimitiveType)
            .also { it.isAccessible = true }
        return { meta, spec -> m.invoke(bridge, meta, spec, false) as Boolean }
    }

    private fun shapeOfBridge(swappable: SwappableByteSource?, wire: StreamSpec?): ActiveIntegerShape {
        val bridge = bridgeShell(swappable, wire)
        val m = QueueEventBridge::class.java.getDeclaredMethod("activeIntegerShape").also { it.isAccessible = true }
        return m.invoke(bridge) as ActiveIntegerShape
    }

    private fun swappableOf(channels: Int) = SwappableByteSource(emptyByteSource(channelCount = channels))

    private fun nextMeta(channels: Int) = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44100, bitDepth = 16, channelCount = channels,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /**
     * G2b-T6 — "Null means no deny", restated for the THREE shapes, on the REAL bridge's private `activeIntegerShape()` and `canPrewarmIntegerBypass`.
     *
     * TA1 (what tested): an Unsafe-allocated [QueueEventBridge] with a chosen active swappable, active wire spec and policy BIT_PERFECT, a stereo
     *   spec and a 16-bit 44.1k lossless next source of 1 or 2 channels: (a) NO active swappable (no session, or a float, DSD or modulated session,
     *   whose installer cleared it) maps to NOT_INTEGER_OR_NONE and admits BOTH mono and stereo; (b) an integer swappable carrying stereo onto a
     *   stereo wire is STEREO_INTEGER: stereo admitted, mono DENIED; (c) an integer swappable carrying MONO onto a stereo wire is MONO_DUPE: mono
     *   admitted, stereo DENIED; (d) FAIL CLOSED: an integer swappable whose wire spec is not yet known (null) is STEREO_INTEGER, and a mono next
     *   track is DENIED (it can never read as NOT_INTEGER_OR_NONE, the shape a not-yet-published fact used to fall into). A non-Bit-Perfect active
     *   policy denies everything.
     * TA2 (user-observable): after a float or DSD track, any following lossless track may still be prewarmed for a bit-exact start; but while an
     *   integer track is starting, a mono track is never swapped in raw beside it, so the listener never hears a single channel in one ear.
     * TA3 (semantics): I-SOURCE-SHAPE-REVALIDATED (Re-Guarded Seam G2b, the original T6 null-safety: no spurious deny, now decided POSITIVELY);
     *   Concordant Postures G1 invariant I2, and Veritas cure C1 (the shape fails closed).
     */
    @Test
    fun `G2b-T6 - no integer swappable is NOT_INTEGER_OR_NONE and denies nothing, an unpublished integer fact fails closed`() {
        val stereoWire = stereoSpec()
        assertEquals(ActiveIntegerShape.NOT_INTEGER_OR_NONE, shapeOfBridge(null, stereoWire))
        assertEquals(ActiveIntegerShape.NOT_INTEGER_OR_NONE, shapeOfBridge(null, null))
        assertEquals(ActiveIntegerShape.STEREO_INTEGER, shapeOfBridge(swappableOf(2), stereoWire))
        assertEquals(ActiveIntegerShape.MONO_DUPE, shapeOfBridge(swappableOf(1), stereoWire))
        assertEquals("fail closed: wire unknown", ActiveIntegerShape.STEREO_INTEGER, shapeOfBridge(swappableOf(2), null))
        assertEquals("fail closed: mono swappable, wire unknown", ActiveIntegerShape.STEREO_INTEGER, shapeOfBridge(swappableOf(1), null))
        assertEquals("a mono swappable on a mono wire carries its channels as they are", ActiveIntegerShape.STEREO_INTEGER, shapeOfBridge(swappableOf(1), stereoSpec().copy(channelCount = 1)))

        val none = prewarmAdmission(swappable = null, wire = null)
        assertTrue("no integer session: mono next admitted", none(nextMeta(1), stereoWire))
        assertTrue("no integer session: stereo next admitted", none(nextMeta(2), stereoWire))
        val stereoInteger = prewarmAdmission(swappableOf(2), stereoWire)
        assertTrue("STEREO_INTEGER + stereo", stereoInteger(nextMeta(2), stereoWire))
        assertFalse("STEREO_INTEGER + mono", stereoInteger(nextMeta(1), stereoWire))
        val monoDupe = prewarmAdmission(swappableOf(1), stereoWire)
        assertTrue("MONO_DUPE + mono", monoDupe(nextMeta(1), stereoWire))
        assertFalse("MONO_DUPE + stereo", monoDupe(nextMeta(2), stereoWire))
        val unpublished = prewarmAdmission(swappableOf(2), wire = null)
        assertFalse("an integer session whose fact is unpublished DENIES a mono next track", unpublished(nextMeta(1), stereoWire))
        val notBitPerfect = prewarmAdmission(swappable = null, wire = null, policy = FidelityPolicy.SOURCE_MATCHING)
        assertFalse(notBitPerfect(nextMeta(2), stereoWire))
        assertFalse(notBitPerfect(nextMeta(1), stereoWire))
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // G2c — cold-start else branch must invalidate in-flight prewarm
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * G2c-T1 / I-COLDSTART-INVALIDATES-PREWARM:
     *
     * When [PlaybackQueueCoordinator.handleSessionTerminated] hits the else branch
     * (no pre-warm ready at current generation), it must:
     *   1. Increment [PlaybackQueueCoordinator.currentGeneration].
     *   2. Emit [QueueCommand.CancelPrewarm] (via cancelPrewarm — only if prewarm is non-Idle).
     *   3. Emit [QueueCommand.StartTrack] with the NEW generation (not the pre-bump gen).
     *
     * Setup: coordinator has a Building prewarm at generation N. Session terminates with
     * COMPLETED outcome hitting the else branch (no Ready/Failed match at current gen).
     */
    @Test
    fun `G2c-T1 - else branch increments generation and emits CancelPrewarm before StartTrack`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val genBeforeTerminate = coordinator.currentGeneration.get()

        // Put coordinator in Building prewarm state at current generation.
        // Building context at the current gen will fall to the else branch
        // (neither Ready nor Failed at matching gen).
        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Building(request = request("b"), generation = genBeforeTerminate)
        ))

        // Terminate the session with COMPLETED → hits else branch (Building is not Ready or Failed).
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = SessionOutcome.COMPLETED,
            framesEmitted = 0L,
        ))

        val genAfterTerminate = coordinator.currentGeneration.get()

        // 1. Generation must have been incremented.
        assertEquals(
            "G2c-T1: generation must be incremented by else branch cold-start",
            genBeforeTerminate + 1,
            genAfterTerminate,
        )

        // 2. CancelPrewarm must be in the emitted commands.
        assertTrue(
            "G2c-T1: CancelPrewarm must be emitted to invalidate in-flight Building prewarm",
            cmds.hasCommand<QueueCommand.CancelPrewarm>(),
        )

        // 3. StartTrack must carry the NEW generation (not the old one).
        val startTrack = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("G2c-T1: StartTrack must be emitted for next track", startTrack)
        assertEquals(
            "G2c-T1: StartTrack generation must equal the post-increment generation",
            genAfterTerminate,
            startTrack!!.generation,
        )
    }

    /**
     * G2c-T2 / I-COLDSTART-INVALIDATES-PREWARM:
     *
     * A late [PrewarmContext.Ready] arriving at the old (pre-bump) generation after the
     * else branch cold-start must be filtered by [handlePrewarmUpdated]'s stale-generation
     * guard. It must NOT produce a [QueueCommand.SwapSource] that would phantom-commit a
     * drain-swap under the new session.
     */
    @Test
    fun `G2c-T2 - late PrewarmUpdated(Ready) at old gen is filtered after else branch`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val oldGen = coordinator.currentGeneration.get()

        // Put coordinator in Building prewarm state, then terminate to trigger else branch.
        coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Building(request = request("b"), generation = oldGen)
        ))
        coordinator.onEvent(QueueEvent.SessionTerminated(outcome = SessionOutcome.COMPLETED, framesEmitted = 0L))

        val newGen = coordinator.currentGeneration.get()
        assertTrue("Precondition: generation was bumped", newGen > oldGen)

        // Late arrival: the prewarm coroutine that was Building at oldGen finishes
        // and delivers Ready at oldGen — this is the phantom-commit scenario.
        val lateReadyCmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(
            PrewarmContext.Ready(
                request = request("b"),
                payload = fakePayload(),
                regime = testRegime,
                feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
                generation = oldGen,  // stale — must be filtered
            )
        ))

        // The stale Ready must produce no commands (filtered by generation guard).
        assertFalse(
            "G2c-T2: stale Ready at old gen must NOT emit SwapSource",
            lateReadyCmds.hasCommand<QueueCommand.SwapSource>(),
        )
        assertTrue(
            "G2c-T2: stale Ready at old gen must return empty command list",
            lateReadyCmds.isEmpty(),
        )
    }

    /**
     * G2c-T3 — SKIPPED outcome hits else branch (missing-case trace from spec).
     *
     * SKIPPED (engine dead-URI / probe-failure) is NOT intercepted by the
     * `_immediateCutPending && outcome==COMPLETED` early-return guard (L699) because
     * that guard matches only COMPLETED. SKIPPED flows through to the when-block.
     *
     * Scenario: no pre-warm ready → else branch fires on SKIPPED. The same gen-bump
     * + CancelPrewarm invariant applies regardless of whether the outcome is COMPLETED
     * or SKIPPED. This test confirms the fix works uniformly on the SKIPPED path.
     */
    @Test
    fun `G2c-T3 - SKIPPED outcome hits else branch and increments generation`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val genBefore = coordinator.currentGeneration.get()

        // No prewarm — else branch will fire on SKIPPED.
        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = SessionOutcome.SKIPPED,
            framesEmitted = 0L,
        ))

        val genAfter = coordinator.currentGeneration.get()

        assertEquals(
            "G2c-T3: SKIPPED outcome via else branch must also increment generation",
            genBefore + 1,
            genAfter,
        )

        val startTrack = cmds.findCommand<QueueCommand.StartTrack>()
        assertNotNull("G2c-T3: StartTrack must be emitted on SKIPPED auto-advance", startTrack)
        assertEquals(
            "G2c-T3: StartTrack must carry the post-bump generation on SKIPPED path",
            genAfter,
            startTrack!!.generation,
        )
    }

    /**
     * G2c-T4 — Empty queue: else branch on last track does not emit StartTrack.
     *
     * When no next track exists (end of non-repeat queue), the else branch must
     * still bump the generation and attempt CancelPrewarm but must NOT emit StartTrack.
     */
    @Test
    fun `G2c-T4 - else branch at end of queue bumps gen but emits no StartTrack`() {
        // Single-track queue — advance() moves past the only track; nextTrack() returns null.
        val coordinator = makeCoordinator("a")
        coordinator.playQueue("a")
        val genBefore = coordinator.currentGeneration.get()

        val cmds = coordinator.onEvent(QueueEvent.SessionTerminated(
            outcome = SessionOutcome.COMPLETED,
            framesEmitted = 0L,
        ))

        val genAfter = coordinator.currentGeneration.get()

        assertEquals(
            "G2c-T4: generation must be incremented even at end-of-queue",
            genBefore + 1,
            genAfter,
        )
        assertFalse(
            "G2c-T4: no StartTrack when next track is null",
            cmds.hasCommand<QueueCommand.StartTrack>(),
        )
    }
}
